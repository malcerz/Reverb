#!/usr/bin/env python3
"""
Kompletny skrypt kompilacji AOT modelu Reverb-TTS dla okrojonego NPU w Snapdragonie 8s Gen 3 (SM8635).

Dlaczego oficjalny plik `reverb_qnn_int4_v73.pte` od Software Mansion nie ładuje się na
Motorola Edge 50 Ultra / Snapdragon 8s Gen 3 (SM8635)?
- W nagłówku binarnym `reverb_qnn_int4_v73.pte` (skompilowanym QAIRT v2.47.0.260601) zapisane są:
    soc_model = 43 (SM8550 / Snapdragon 8 Gen 2)
    htp_arch  = 73 (Hexagon V73)
    vtcm_size = 8 MB
- Układ SM8635 (Snapdragon 8s Gen 3) ma wprawdzie to samo ISA Hexagon V73, ale fizycznie
  posiada na krzemie tylko 4 MB pamięci podręcznej VTCM SRAM (połowę z 8 MB w SM8550).
- Sterownik `libQnnHtp.so` przy `QnnContext_createFromBinary` odrzuca kontekst 8 MB VTCM
  błędem `Violated VTCM constraint / VTCM size 8 not supported`.

Ten skrypt:
1. Pobiera skwantyzowany checkpoint QAT INT4 (`model/safetensors/int4`) z `software-mansion/Reverb-TTS`.
2. Ustawia w profilu HTP V73 twardy limit `vtcm_size_in_mb = 4` (oraz `use_mha2sha = True`,
   `use_fp16 = True`, `use_weight_sharing = True`), aby kafelki uwagi i MLP mieściły się w 4 MB VTCM.
3. Automatycznie sonduje kompilator `libQnnHtp.so` v2.47.0 dla 4-bitowej kwantyzacji wag
   (blokowej `group_size=32` LPBQ lub kanałowej 4-bit `BW_AXIS_SCALE_OFFSET`) przy aktywacjach FP16.
4. Eksportuje metody `prefill`, `step_t128`, `step_t256` (+ `step`) z pełnym współdzieleniem wag INT4
   i weryfikuje w wygenerowanym pliku `.pte` brak operatorów CPU (`operators == 0`, `delegates == 1`),
   obecność sygnatury QAIRT `v2.47.0` oraz `vtcm_size_in_mb == 4`.
"""

import argparse
import gc
import json
import math
import os
import sys
from pathlib import Path
from typing import Dict, List, Tuple

import torch
import torch.nn.functional as F
from huggingface_hub import snapshot_download
from safetensors.torch import load_file


CODEBOOKS = 8
LATE_CODEBOOKS = 4
CODES = 1025
REAL_CODES = 1024
POLISH_BIAS = 1.0
POLISH_GUIDANCE = 0.5


class BlockInt4Linear(torch.nn.Module):
    """Warstwa liniowa z wagami QAT INT4 (group_size=32, LPBQ BLOCKWISE_EXPANSION) i aktywacjami FP16."""

    def __init__(
        self,
        qweight_i8: torch.Tensor,
        scales_f32: torch.Tensor,
        group_size: int,
        quant_min: int = -8,
        quant_max: int = 7,
    ) -> None:
        super().__init__()
        out_f, in_f = qweight_i8.shape
        self.group_size = group_size
        self.quant_min = quant_min
        self.quant_max = quant_max
        self.register_buffer("qweight", qweight_i8.contiguous().to(torch.int8))
        self.register_buffer("scales", scales_f32.contiguous().reshape(out_f, in_f // group_size).to(torch.float32))
        self.register_buffer("zero_points", torch.zeros((out_f, in_f // group_size), dtype=torch.int32))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        w = torch.ops.torchao.dequantize_affine.default(
            self.qweight,
            [1, self.group_size],
            self.scales,
            self.zero_points,
            torch.int8,
            self.quant_min,
            self.quant_max,
        )
        return F.linear(x, w, None)


class ChannelInt4Linear(torch.nn.Module):
    """Warstwa liniowa z wagami INT4 per-channel (BW_AXIS_SCALE_OFFSET, bitwidth=4) i aktywacjami FP16."""

    def __init__(self, fp32_weight: torch.Tensor) -> None:
        super().__init__()
        out_f, _ = fp32_weight.shape
        max_abs = fp32_weight.abs().amax(dim=1).clamp(min=1e-6)
        scales = (max_abs / 7.0).to(torch.float32)
        qweight = torch.clamp(torch.round(fp32_weight / scales[:, None]), -7, 7).to(torch.int8)
        self.register_buffer("qweight", qweight.contiguous())
        self.register_buffer("scales", scales.contiguous())
        self.register_buffer("zero_points", torch.zeros((out_f,), dtype=torch.int32))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        w = torch.ops.quantized_decomposed.dequantize_per_channel.default(
            self.qweight,
            self.scales,
            self.zero_points,
            0,
            -7,
            7,
            torch.int8,
        )
        return F.linear(x, w, None)


class ChannelInt8Linear(torch.nn.Module):
    """Warstwa liniowa z wagami INT8 per-channel (fp16a8w) jako opcja zapasowa."""

    def __init__(self, fp32_weight: torch.Tensor) -> None:
        super().__init__()
        out_f, _ = fp32_weight.shape
        max_abs = fp32_weight.abs().amax(dim=1).clamp(min=1e-6)
        scales = (max_abs / 127.0).to(torch.float32)
        qweight = torch.clamp(torch.round(fp32_weight / scales[:, None]), -127, 127).to(torch.int8)
        self.register_buffer("qweight", qweight.contiguous())
        self.register_buffer("scales", scales.contiguous())
        self.register_buffer("zero_points", torch.zeros((out_f,), dtype=torch.int32))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        w = torch.ops.quantized_decomposed.dequantize_per_channel.default(
            self.qweight,
            self.scales,
            self.zero_points,
            0,
            -127,
            127,
            torch.int8,
        )
        return F.linear(x, w, None)


def unpack_int4_safetensors_layer(
    raw_tensors: Dict[str, torch.Tensor],
    weight_key: str,
) -> Tuple[torch.Tensor, torch.Tensor]:
    """Rozpakowuje kody uint8 (low nibble first, code + 8) oraz skale grup z model.safetensors."""
    packed = raw_tensors[weight_key]
    scales = raw_tensors[f"{weight_key}_scale"].float()
    codes_i8 = (torch.stack([packed & 0xF, packed >> 4], dim=-1).flatten(-2).to(torch.int16) - 8).to(torch.int8)
    return codes_i8, scales


def apply_weight_quantization(
    network: torch.nn.Module,
    raw_int4_tensors: Dict[str, torch.Tensor],
    group_size: int,
    mode: str,
) -> None:
    """Podmienia projekcje liniowe w 24 warstwach Qwen3 (oraz audio_heads) na wybrany wariant wag INT4/INT8."""
    proj_names = [
        ("self_attn", "q_proj"),
        ("self_attn", "k_proj"),
        ("self_attn", "v_proj"),
        ("self_attn", "o_proj"),
        ("mlp", "gate_proj"),
        ("mlp", "up_proj"),
        ("mlp", "down_proj"),
    ]
    for layer_idx, layer in enumerate(network.llm.layers):
        for sub_name, proj_name in proj_names:
            parent = getattr(layer, sub_name)
            orig_linear: torch.nn.Linear = getattr(parent, proj_name)
            w_key = f"llm.layers.{layer_idx}.{sub_name}.{proj_name}.weight"
            if mode in ("block_int4_m8", "block_int4_m7") and w_key in raw_int4_tensors:
                codes_i8, scales = unpack_int4_safetensors_layer(raw_int4_tensors, w_key)
                qmin = -8 if mode == "block_int4_m8" else -7
                if qmin == -7:
                    codes_i8 = codes_i8.clamp(-7, 7)
                new_mod = BlockInt4Linear(codes_i8, scales, group_size=group_size, quant_min=qmin, quant_max=7)
            elif mode == "channel_int4":
                new_mod = ChannelInt4Linear(orig_linear.weight.data.float())
            elif mode == "channel_int8":
                new_mod = ChannelInt8Linear(orig_linear.weight.data.float())
            else:
                continue
            setattr(parent, proj_name, new_mod)

    # Kwantyzacja dużej głowicy wyjściowej audio_heads [8200, 1024] zmniejsza rozmiar o ~16 MB
    if mode in ("block_int4_m8", "block_int4_m7"):
        w_head = network.audio_heads.weight.data.float()
        out_f, in_f = w_head.shape
        grouped = w_head.view(out_f, in_f // group_size, group_size)
        scales = (grouped.abs().amax(dim=-1).clamp(min=1e-6) / 7.0).to(torch.float32)
        qmin = -8 if mode == "block_int4_m8" else -7
        qcodes = torch.clamp(torch.round(grouped / scales.unsqueeze(-1)), qmin, 7).to(torch.int8).reshape(out_f, in_f)
        network.audio_heads = BlockInt4Linear(qcodes, scales, group_size=group_size, quant_min=qmin, quant_max=7)
    elif mode == "channel_int4":
        network.audio_heads = ChannelInt4Linear(network.audio_heads.weight.data.float())
    elif mode == "channel_int8":
        network.audio_heads = ChannelInt8Linear(network.audio_heads.weight.data.float())


def rotate_half(x: torch.Tensor) -> torch.Tensor:
    half = x.shape[-1] // 2
    return torch.cat([-x[..., half:], x[..., :half]], dim=-1)


class StaticReverbCore(torch.nn.Module):
    """Statyczna wersja transformera Qwen3 z Reverb-TTS przyjazna dla kompilatora QNN HTP (MHA->SHA + RmsNorm)."""

    def __init__(self, network: torch.nn.Module) -> None:
        super().__init__()
        self.n = network
        cfg = network.llm.config
        self.num_layers = len(network.llm.layers)
        self.heads = cfg.num_attention_heads
        self.kv_heads = cfg.num_key_value_heads
        self.head_dim = cfg.head_dim
        self.eps = cfg.rms_norm_eps
        self.scale = 1.0 / math.sqrt(self.head_dim)
        theta = cfg.rope_parameters["rope_theta"] if getattr(cfg, "rope_parameters", None) else cfg.rope_theta
        inv_freq = 1.0 / (theta ** (torch.arange(0, self.head_dim, 2).float() / self.head_dim))
        self.register_buffer("inv_freq", inv_freq, persistent=False)
        self.register_buffer(
            "cb_offsets",
            (CODES * torch.arange(CODEBOOKS, dtype=torch.int32)).view(CODEBOOKS, 1),
            persistent=False,
        )

    def rope(self, positions: torch.Tensor) -> Tuple[torch.Tensor, torch.Tensor]:
        freqs = positions.float()[:, None] * self.inv_freq[None, :]
        emb = torch.cat([freqs, freqs], dim=-1)
        return emb.cos()[None, None, :, :], emb.sin()[None, None, :, :]

    def run_layer(
        self,
        idx: int,
        x: torch.Tensor,
        cos: torch.Tensor,
        sin: torch.Tensor,
        past_kv: Tuple[torch.Tensor, torch.Tensor] | None,
        attn_bias: torch.Tensor,
    ) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor]:
        layer = self.n.llm.layers[idx]
        attn = layer.self_attn
        b, s, _ = x.shape
        hidden_dim = self.heads * self.head_dim

        h = F.rms_norm(x, (hidden_dim,), layer.input_layernorm.weight, self.eps)
        q = F.rms_norm(attn.q_proj(h).view(b, s, self.heads, self.head_dim), (self.head_dim,), attn.q_norm.weight, self.eps).transpose(1, 2)
        k = F.rms_norm(attn.k_proj(h).view(b, s, self.kv_heads, self.head_dim), (self.head_dim,), attn.k_norm.weight, self.eps).transpose(1, 2)
        v = attn.v_proj(h).view(b, s, self.kv_heads, self.head_dim).transpose(1, 2)

        q = q * cos + rotate_half(q) * sin
        k = k * cos + rotate_half(k) * sin
        new_k = k.squeeze(0).to(torch.float16)
        new_v = v.squeeze(0).to(torch.float16)

        if past_kv is not None:
            k = torch.cat([past_kv[0].unsqueeze(0).to(torch.float32), k], dim=2)
            v = torch.cat([past_kv[1].unsqueeze(0).to(torch.float32), v], dim=2)

        s_kv = k.shape[2]
        rep = self.heads // self.kv_heads
        kk = k.unsqueeze(2).expand(b, self.kv_heads, rep, s_kv, self.head_dim).reshape(b, self.heads, s_kv, self.head_dim)
        vv = v.unsqueeze(2).expand(b, self.kv_heads, rep, s_kv, self.head_dim).reshape(b, self.heads, s_kv, self.head_dim)

        scores = torch.matmul(q * self.scale, kk.transpose(-1, -2)) + attn_bias
        probs = torch.softmax(scores, dim=-1)
        out = torch.matmul(probs, vv).transpose(1, 2).reshape(b, s, hidden_dim)
        x = x + attn.o_proj(out)

        h2 = F.rms_norm(x, (hidden_dim,), layer.post_attention_layernorm.weight, self.eps)
        mlp = layer.mlp
        x = x + mlp.down_proj(F.silu(mlp.gate_proj(h2)) * mlp.up_proj(h2))
        return x, new_k, new_v


class QnnPrefillModule(torch.nn.Module):
    """
    Schemat zgodny z reverb_jni.cpp (isQnnBucketed -> prefill):
      Wejścia: text [P] int32, reference [8, P] int32, prefix_lengths [2] int32
      Wyjścia: 48 tensorów KV-cache float16 [6, P, 128]
    """

    def __init__(self, core: StaticReverbCore, prefix_len: int) -> None:
        super().__init__()
        self.core = core
        self.prefix_len = prefix_len
        self.half_len = prefix_len // 2
        self.register_buffer("slots", torch.arange(prefix_len, dtype=torch.int32), persistent=False)

    def forward(
        self,
        text: torch.Tensor,
        reference: torch.Tensor,
        prefix_lengths: torch.Tensor,
    ) -> Tuple[torch.Tensor, ...]:
        text_len = prefix_lengths[0:1]
        ref_len = prefix_lengths[1:2]

        text_emb = self.core.n.llm.embed_tokens(text.long())  # [P, H]
        ref_emb = self.core.n.audio_embeddings((reference + self.core.cb_offsets).long()).sum(0)  # [P, H]

        is_ref_half = (self.slots >= self.half_len).unsqueeze(-1)
        x = torch.where(is_ref_half, ref_emb, text_emb).unsqueeze(0)  # [1, P, H]

        valid_text = self.slots < text_len
        valid_ref = (self.slots >= self.half_len) & (self.slots < (self.half_len + ref_len))
        valid_safe = valid_text | valid_ref | (self.slots == 0)

        pos = torch.where(
            self.slots < self.half_len,
            self.slots,
            text_len + (self.slots - self.half_len),
        ).clamp(min=0)

        cos, sin = self.core.rope(pos)
        bias = torch.where(valid_safe.view(1, 1, 1, self.prefix_len), 0.0, -1e4)

        keys: List[torch.Tensor] = []
        vals: List[torch.Tensor] = []
        for i in range(self.core.num_layers):
            x, k, v = self.core.run_layer(i, x, cos, sin, None, bias)
            keys.append(k)
            vals.append(v)
        return tuple(keys + vals)


class QnnStepBucketModule(torch.nn.Module):
    """
    Schemat zgodny z reverb_jni.cpp (isQnnBucketed -> step*):
      Wejścia (51 tensorów):
        tokens: int32 [8, T]
        cache:  list[48 x float16 [6, P, 128]]
        lengths: int32 [4]
        prior:  float16 [T, 4, 1024]
      Wyjścia (5 tensorów):
        confidence: float32 [2, T]
        prediction: int32 [2, T]
        held:       float32 [2, T]
        fine:       int32 [6, T]
        logits:     float16 [T, 4, 1024]
    """

    def __init__(self, core: StaticReverbCore, prefix_len: int, target_frames: int) -> None:
        super().__init__()
        self.core = core
        self.prefix_len = prefix_len
        self.half_len = prefix_len // 2
        self.target_frames = target_frames
        self.register_buffer("p_slots", torch.arange(prefix_len, dtype=torch.int32), persistent=False)
        self.register_buffer("t_slots", torch.arange(target_frames, dtype=torch.int32), persistent=False)

    def forward(
        self,
        tokens: torch.Tensor,
        caches: List[torch.Tensor],
        lengths: torch.Tensor,
        prior: torch.Tensor,
    ) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor]:
        text_len = lengths[0:1]
        ref_len = lengths[1:2]
        real_frames = lengths[2:3]
        lean = lengths[3:4]

        keys = caches[: self.core.num_layers]
        vals = caches[self.core.num_layers :]

        x = self.core.n.audio_embeddings((tokens + self.core.cb_offsets).long()).sum(0).unsqueeze(0)
        pos = text_len + ref_len + self.t_slots
        cos, sin = self.core.rope(pos)

        valid_text = self.p_slots < text_len
        valid_ref = (self.p_slots >= self.half_len) & (self.p_slots < (self.half_len + ref_len))
        valid_prefix = valid_text | valid_ref | (self.p_slots == 0)
        valid_target = self.t_slots < real_frames

        is_polish = (lean > 0).to(torch.float32)
        ref_boost = POLISH_BIAS * is_polish * valid_ref.to(torch.float32)
        prefix_bias = torch.where(valid_prefix, 0.0, -1e4) + ref_boost
        target_bias = torch.where(valid_target, 0.0, -1e4)
        bias = torch.cat([prefix_bias, target_bias], dim=0).view(1, 1, 1, self.prefix_len + self.target_frames)

        for i in range(self.core.num_layers):
            x, _, _ = self.core.run_layer(i, x, cos, sin, (keys[i], vals[i]), bias)

        hidden_dim = self.core.heads * self.core.head_dim
        hidden = F.rms_norm(x, (hidden_dim,), self.core.n.llm.norm.weight, self.core.eps).squeeze(0)  # [T, H]
        all_logits = self.core.n.audio_heads(hidden).view(self.target_frames, CODEBOOKS, CODES)[..., :REAL_CODES]
        log_probs = F.log_softmax(all_logits, dim=-1)  # [T, 8, 1024]

        lp01 = log_probs[:, :2, :].transpose(0, 1)  # [2, T, 1024]
        top_vals, top_idx = torch.topk(lp01, k=1, dim=-1)
        confidence = top_vals.squeeze(-1).to(torch.float32)
        prediction = top_idx.squeeze(-1).to(torch.int32)

        safe_held_idx = tokens[:2, :].clamp(0, REAL_CODES - 1).long().unsqueeze(-1)
        held = torch.gather(lp01, -1, safe_held_idx).squeeze(-1).to(torch.float32)

        lp23 = log_probs[:, 2:4, :]  # [T, 2, 1024]
        lp47 = log_probs[:, 4:8, :]  # [T, 4, 1024]
        guided47 = lp47 + POLISH_GUIDANCE * (lp47 - prior.to(torch.float32))

        fine23 = torch.topk(lp23, k=1, dim=-1)[1].squeeze(-1).to(torch.int32).transpose(0, 1)  # [2, T]
        fine47 = torch.topk(guided47, k=1, dim=-1)[1].squeeze(-1).to(torch.int32).transpose(0, 1)  # [4, T]
        fine = torch.cat([fine23, fine47], dim=0)  # [6, T]

        return confidence, prediction, held, fine, lp47.to(torch.float16)


def probe_best_quant_mode(compiler_specs) -> str:
    """Sonduje w <1 s na małej warstwie 64x64, który format 4-bit wag kompiluje się bez fallbacku CPU w QNN HTP."""
    from executorch.backends.qualcomm.utils.utils import to_edge_transform_and_lower_to_qnn
    from executorch.exir._serialize._program import deserialize_pte_binary

    class TinyProbe(torch.nn.Module):
        def __init__(self, lin: torch.nn.Module) -> None:
            super().__init__()
            self.lin = lin

        def forward(self, x: torch.Tensor) -> torch.Tensor:
            return self.lin(x)

    w_fp32 = torch.randn(64, 64, dtype=torch.float32)
    scales_blk = (w_fp32.view(64, 2, 32).abs().amax(dim=-1).clamp(min=1e-5) / 7.0).to(torch.float32)
    sample = (torch.randn(1, 16, 64, dtype=torch.float32),)

    candidates = [
        (
            "block_int4_m8",
            BlockInt4Linear(
                torch.randint(-8, 8, (64, 64), dtype=torch.int8),
                scales_blk,
                group_size=32,
                quant_min=-8,
                quant_max=7,
            ),
        ),
        (
            "block_int4_m7",
            BlockInt4Linear(
                torch.randint(-7, 8, (64, 64), dtype=torch.int8),
                scales_blk,
                group_size=32,
                quant_min=-7,
                quant_max=7,
            ),
        ),
        ("channel_int4", ChannelInt4Linear(w_fp32)),
        ("channel_int8", ChannelInt8Linear(w_fp32)),
    ]

    for mode_name, lin_mod in candidates:
        try:
            mod = TinyProbe(lin_mod).eval()
            mgr = to_edge_transform_and_lower_to_qnn(mod, sample, compiler_specs)
            pte_bytes = mgr.to_executorch().buffer
            prog = deserialize_pte_binary(pte_bytes).program
            plan = prog.execution_plan[0]
            n_del = len(plan.delegates)
            n_ops = len(plan.operators)
            print(f"[Probe] {mode_name}: delegates={n_del}, cpu_operators={n_ops}, pte={len(pte_bytes)} B", flush=True)
            if n_del == 1 and n_ops == 0:
                print(f"[Probe] Wybrano natywny tryb kwantyzacji QNN HTP: {mode_name}", flush=True)
                return mode_name
        except Exception as exc:
            print(f"[Probe] {mode_name} odrzucony przez kompilator QNN: {exc}", flush=True)

    raise RuntimeError("Żaden tryb kwantyzacji INT4/INT8 nie przeszedł sondy QNN HTP bez operatorów CPU!")


def verify_generated_pte(pte_path: Path) -> None:
    """Weryfikuje nagłówek wygenerowanego pliku .pte pod kątem SM8635 (4 MB VTCM, 0% CPU, QAIRT 2.47.0)."""
    from executorch.backends.qualcomm.serialization.qc_schema_serialize import flatbuffer_to_option
    from executorch.exir._serialize._program import deserialize_pte_binary

    raw = pte_path.read_bytes()
    assert raw[4:8] == b"ET12", f"Nieprawidłowy magic .pte: {raw[:8]}"
    assert b"v2.47." in raw, "Brak sygnatury QAIRT v2.47.x w binarnym kontekście QNN!"

    prog = deserialize_pte_binary(raw).program
    print(f"[Verify] Liczba metod w pliku {pte_path.name}: {len(prog.execution_plan)}", flush=True)
    for plan in prog.execution_plan:
        n_del = len(plan.delegates)
        n_ops = len(plan.operators)
        delegate_ids = [d.id for d in plan.delegates]
        print(
            f"  - metoda '{plan.name}': inputs={len(plan.inputs)}, outputs={len(plan.outputs)}, "
            f"delegates={delegate_ids}, cpu_operators={n_ops}",
            flush=True,
        )
        if n_del == 0 or "QnnBackend" not in delegate_ids:
            raise RuntimeError(f"Metoda '{plan.name}' nie została zdelegowana do QnnBackend!")
        if n_ops > 0:
            op_names = [f"{op.name}.{op.overload}" for op in plan.operators]
            raise RuntimeError(
                f"Metoda '{plan.name}' zawiera niedozwolone operatory poza NPU ({n_ops}): {op_names}"
            )
        opt = flatbuffer_to_option(plan.delegates[0].compile_specs[0].value)
        htp_arch = int(opt.soc_info.htp_info.htp_arch)
        vtcm_mb = int(opt.soc_info.htp_info.vtcm_size_in_mb)
        print(f"    htp_arch={htp_arch}, vtcm_size_in_mb={vtcm_mb}, weight_sharing={opt.backend_options.htp_options.use_weight_sharing}", flush=True)
        assert htp_arch == 73, f"Oczekiwano Hexagon V73 (73), otrzymano {htp_arch}"
        assert vtcm_mb == 4, f"Oczekiwano limitu 4 MB VTCM dla SM8635, otrzymano {vtcm_mb} MB!"


def compile_for_config(
    repo_dir: Path,
    variant: str,
    prefix_len: int,
    buckets: List[int],
    output_path: Path,
) -> None:
    from reverb_tts.model import Network
    from executorch.backends.qualcomm.serialization.qc_schema import (
        HtpArch,
        HtpInfo,
        QcomChipset,
        SocInfo,
        _soc_info_table,
    )
    from executorch.backends.qualcomm.utils.check_qnn_version import get_sdk_build_id
    from executorch.backends.qualcomm.utils.utils import (
        generate_htp_compiler_spec,
        generate_qnn_executorch_compiler_spec,
        to_edge_transform_and_lower_to_qnn,
    )

    print(f"[QNN] Wykryty QAIRT SDK Build ID: {get_sdk_build_id()}", flush=True)

    # Nadpisujemy profil V73 twardym limitem 4 MB VTCM dla Snapdragon 8s Gen 3 (SM8635) / 7+ Gen 3 (SM7675).
    # Na urządzeniu docelowym Android (`target/HtpDeviceCustomConfig.cpp`) sterownik odpytuje fizyczne DSP
    # przez FastRPC i weryfikuje w binarnym kontekście (vtcmSize <= 4 MB, arch == V73).
    _soc_info_table[QcomChipset.SM8550] = SocInfo(
        QcomChipset.SM8550,
        HtpInfo(HtpArch.V73, 4),
    )

    backend_options = generate_htp_compiler_spec(
        use_fp16=True,
        use_multi_contexts=False,
        use_weight_sharing=True,
    )
    compiler_specs = generate_qnn_executorch_compiler_spec(
        soc_model=QcomChipset.SM8550,
        backend_options=backend_options,
        online_prepare=False,
        shared_buffer=False,
        use_mha2sha=True,
    )

    quant_mode = probe_best_quant_mode(compiler_specs)

    ckpt_dir = repo_dir / "model" / "safetensors" / variant
    cfg_json = json.loads((ckpt_dir / "config.json").read_text(encoding="utf-8"))
    group_size = int(cfg_json.get("quantization", {}).get("group_size", 32))

    print(f"[1/4] Ładowanie wag Reverb-TTS ({variant}, group_size={group_size})...", flush=True)
    network = Network.load(ckpt_dir)
    raw_tensors = load_file(ckpt_dir / "model.safetensors") if variant == "int4" else {}
    apply_weight_quantization(network, raw_tensors, group_size=group_size, mode=quant_mode)
    del raw_tensors
    gc.collect()

    core = StaticReverbCore(network).eval()

    P = prefix_len
    modules_dict: Dict[str, torch.nn.Module] = {}
    inputs_dict: Dict[str, Tuple] = {}

    prefill_mod = QnnPrefillModule(core, P).eval()
    modules_dict["prefill"] = prefill_mod
    inputs_dict["prefill"] = (
        torch.zeros((P,), dtype=torch.int32),
        torch.zeros((CODEBOOKS, P), dtype=torch.int32),
        torch.tensor([16, 64], dtype=torch.int32),
    )

    sorted_buckets = sorted(set(buckets))
    for idx, T in enumerate(sorted_buckets):
        m_name = "step" if idx == len(sorted_buckets) - 1 else f"step_t{T}"
        print(f"[2/4] Przygotowanie grafu '{m_name}' (T={T}, P={P})...", flush=True)
        step_mod = QnnStepBucketModule(core, P, T).eval()
        dummy_caches = [
            torch.zeros((core.kv_heads, P, core.head_dim), dtype=torch.float16)
            for _ in range(2 * core.num_layers)
        ]
        modules_dict[m_name] = step_mod
        inputs_dict[m_name] = (
            torch.full((CODEBOOKS, T), REAL_CODES, dtype=torch.int32),
            dummy_caches,
            torch.tensor([16, 64, T // 2, 0], dtype=torch.int32),
            torch.zeros((T, LATE_CODEBOOKS, REAL_CODES), dtype=torch.float16),
        )

    print(
        f"[3/4] Kompilacja AOT QNN HTP V73 z limitem 4 MB VTCM (metody: {list(modules_dict.keys())})...",
        flush=True,
    )
    edge_mgr = to_edge_transform_and_lower_to_qnn(
        module=modules_dict,
        inputs=inputs_dict,
        compiler_specs=compiler_specs,
    )
    et_prog = edge_mgr.to_executorch()
    output_path.write_bytes(et_prog.buffer)
    del et_prog, edge_mgr, modules_dict, inputs_dict, core, network
    gc.collect()

    size_mb = output_path.stat().st_size / (1024 * 1024)
    print(f"[4/4] Zapisano {output_path} ({size_mb:.2f} MB). Weryfikacja struktury .pte...", flush=True)
    verify_generated_pte(output_path)
    print(f"[SUKCES] Plik {output_path} ({size_mb:.2f} MB) gotowy dla Snapdragon 8s Gen 3 (SM8635, 4 MB VTCM)!", flush=True)


def main() -> None:
    parser = argparse.ArgumentParser(description="Kompilacja AOT Reverb-TTS pod NPU Snapdragon 8s Gen 3 (SM8635, 4 MB VTCM)")
    parser.add_argument("--repo-id", default="software-mansion/Reverb-TTS", help="Repozytorium HuggingFace")
    parser.add_argument("--variant", default="int4", choices=["int4", "fp16"], help="Wariant wag wejściowych")
    parser.add_argument("--prefix-len", type=int, default=1024, help="Statyczna długość bufora prefixu P (domyślnie 1024)")
    parser.add_argument("--buckets", type=int, nargs="+", default=[128, 256, 512], help="Buckety ramek docelowych T")
    parser.add_argument("--output", default="reverb_qnn_int4_sm8635.pte", help="Wyjściowy plik .pte dla SM8635")
    args = parser.parse_args()

    qnn_root = os.environ.get("QNN_SDK_ROOT")
    if not qnn_root or not os.path.isdir(qnn_root):
        print(
            "BŁĄD: Nie znaleziono QNN_SDK_ROOT!\n"
            "Pobierz Qualcomm AI Runtime SDK v2.47.0.260601 (Linux x86_64) i ustaw QNN_SDK_ROOT.",
            file=sys.stderr,
        )
        sys.exit(1)

    print(f"[0/4] Pobieranie checkpointu z HuggingFace: {args.repo_id} ({args.variant})...", flush=True)
    repo_dir = Path(snapshot_download(args.repo_id, allow_patterns=[f"model/safetensors/{args.variant}/*"]))
    out_path = Path(args.output)

    # Próbujemy najpierw pełnej konfiguracji P=1024, T=[128, 256, 512]; w razie przekroczenia 4 MB VTCM przy dużym T=512
    # automatycznie schodzimy do bardziej zwartego profilu P=512, T=[128, 256] (mieszczącego lektora PL 217 ramek + 256 tokenów).
    configs_to_try = [
        (args.prefix_len, args.buckets),
    ]
    if (args.prefix_len, sorted(args.buckets)) != (512, [128, 256]):
        configs_to_try.append((512, [128, 256]))

    last_err: Exception | None = None
    for idx, (p_len, b_list) in enumerate(configs_to_try):
        try:
            if idx > 0:
                print(
                    f"\n[Fallback] Powtarzam kompilację ze zwartym profilem P={p_len}, buckets={b_list} pod 4 MB VTCM...",
                    flush=True,
                )
            compile_for_config(repo_dir, args.variant, p_len, b_list, out_path)
            return
        except Exception as exc:
            last_err = exc
            print(f"[Ostrzeżenie] Konfiguracja P={p_len}, buckets={b_list} nie powiodła się: {exc}", flush=True)
            gc.collect()

    assert last_err is not None
    raise last_err


if __name__ == "__main__":
    main()
