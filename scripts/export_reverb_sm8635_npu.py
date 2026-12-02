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
"""

import argparse
import gc
import json
import math
import os
import re
import sys
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import torch
import torch.nn.functional as F
from huggingface_hub import snapshot_download
from safetensors.torch import load_file
from transformers import Qwen3Config, Qwen3Model


CODEBOOKS = 8
LATE_CODEBOOKS = 4
CODES = 1025
REAL_CODES = 1024
QUANTIZED_PREFIX = "llm.layers."
SCALE_SUFFIX = "_scale"
POLISH_BIAS = 1.0
POLISH_GUIDANCE = 0.5


class FactorizedEmbedding(torch.nn.Module):
    def __init__(self, vocab: int, hidden: int, rank: int) -> None:
        super().__init__()
        self.table = torch.nn.Embedding(vocab, rank)
        self.project = torch.nn.Linear(rank, hidden, bias=False)

    def forward(self, ids: torch.Tensor) -> torch.Tensor:
        return self.project(self.table(ids))


def dequantize_checkpoint(weights: Dict[str, torch.Tensor], quantization: Dict) -> Dict[str, torch.Tensor]:
    bits, group = quantization["bits"], quantization.get("group_size")
    for key in [k for k in weights if k.endswith(SCALE_SUFFIX)]:
        name, scale = key[: -len(SCALE_SUFFIX)], weights.pop(key).float()
        codes = weights[name]
        projection = name.startswith(QUANTIZED_PREFIX)
        if projection and bits == 4:
            codes = torch.stack([codes & 0xF, codes >> 4], dim=-1).flatten(-2).to(torch.int16) - 8
        codes = codes.float()
        if projection and group:
            weights[name] = (codes.unflatten(-1, (-1, group)) * scale[..., None]).flatten(-2)
        else:
            weights[name] = codes * scale
    return weights


class ReverbNetwork(torch.nn.Module):
    """Samodzielny loader wag Reverb-TTS (bez zależności od torchaudio / verbalis w czasie eksportu AOT)."""

    def __init__(self, llm_config: Dict, rank: Optional[int] = None) -> None:
        super().__init__()
        self.llm = Qwen3Model(Qwen3Config.from_dict({**llm_config, "attn_implementation": "sdpa"}))
        hidden = self.llm.config.hidden_size
        if rank is not None:
            self.llm.embed_tokens = FactorizedEmbedding(self.llm.config.vocab_size, hidden, rank)
        self.audio_embeddings = torch.nn.Embedding(CODEBOOKS * CODES, hidden)
        self.audio_heads = torch.nn.Linear(hidden, CODEBOOKS * CODES, bias=False)

    @classmethod
    def load(cls, folder: Path) -> "ReverbNetwork":
        config = json.loads((folder / "config.json").read_text(encoding="utf-8"))
        weights = load_file(folder / "model.safetensors")
        quantization = config.get("quantization")
        if quantization:
            weights = dequantize_checkpoint(weights, quantization)
        weights = {k: v.float() if v.is_floating_point() else v for k, v in weights.items()}
        weights.pop("codebook_layer_offsets", None)

        table = weights.get("llm.embed_tokens.table.weight")
        network = cls(config["llm_config"], None if table is None else table.size(1))
        heads = weights["audio_heads.weight"].view(CODEBOOKS, CODES, -1)
        weights["audio_heads.weight"] = (heads - heads.mean(1, keepdim=True)).flatten(0, 1)
        network.load_state_dict(weights)
        return network.eval()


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

        text_emb = self.core.n.llm.embed_tokens(text.long())
        ref_emb = self.core.n.audio_embeddings((reference + self.core.cb_offsets).long()).sum(0)

        is_ref_half = (self.slots >= self.half_len).unsqueeze(-1)
        x = torch.where(is_ref_half, ref_emb, text_emb).unsqueeze(0)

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
        hidden = F.rms_norm(x, (hidden_dim,), self.core.n.llm.norm.weight, self.core.eps).squeeze(0)
        all_logits = self.core.n.audio_heads(hidden).view(self.target_frames, CODEBOOKS, CODES)[..., :REAL_CODES]
        log_probs = F.log_softmax(all_logits, dim=-1)

        lp01 = log_probs[:, :2, :].transpose(0, 1)
        top_vals, top_idx = torch.topk(lp01, k=1, dim=-1)
        confidence = top_vals.squeeze(-1).to(torch.float32)
        prediction = top_idx.squeeze(-1).to(torch.int32)

        safe_held_idx = tokens[:2, :].clamp(0, REAL_CODES - 1).long().unsqueeze(-1)
        held = torch.gather(lp01, -1, safe_held_idx).squeeze(-1).to(torch.float32)

        lp23 = log_probs[:, 2:4, :]
        lp47 = log_probs[:, 4:8, :]
        guided47 = lp47 + POLISH_GUIDANCE * (lp47 - prior.to(torch.float32))

        fine23 = torch.topk(lp23, k=1, dim=-1)[1].squeeze(-1).to(torch.int32).transpose(0, 1)
        fine47 = torch.topk(guided47, k=1, dim=-1)[1].squeeze(-1).to(torch.int32).transpose(0, 1)
        fine = torch.cat([fine23, fine47], dim=0)

        return confidence, prediction, held, fine, lp47.to(torch.float16)


def check_ctx_bin_vtcm_4mb(pte_bytes: bytes) -> bool:
    """Sprawdza bezpośrednio w binarnym kontekście QNN (obok sygnatury v2.47.), czy vtcmSize == 4 MB i arch == 73 (V73)."""
    pos = pte_bytes.find(b"v2.47.")
    if pos < 0:
        return False
    window = pte_bytes[pos : pos + 256]
    # W QNN Context Binary FlatBuffer: [vtcmSize: u32=4][numCores: u32=1][arch: u32=73 (0x49)]
    has_4mb = b"\x04\x00\x00\x00\x01\x00\x00\x00\x49\x00\x00\x00" in window
    has_8mb = b"\x08\x00\x00\x00\x01\x00\x00\x00\x49\x00\x00\x00" in window
    print(f"[VTCM Binary Check] 4MB_V73_sig={has_4mb}, 8MB_V73_sig={has_8mb}", flush=True)
    return has_4mb and not has_8mb


def select_soc_and_quant_mode(backend_options):
    """Wybiera docelowy enum SoC (SM8635 lub SM8550 z 4 MB VTCM) oraz najlepszą kwantyzację INT4 na żywym QNN HTP."""
    from executorch.backends.qualcomm.serialization.qc_schema import (
        HtpArch,
        HtpInfo,
        QcomChipset,
        SocInfo,
        _soc_info_table,
    )
    from executorch.backends.qualcomm.utils.utils import (
        generate_qnn_executorch_compiler_spec,
        to_edge_transform_and_lower_to_qnn,
    )
    from executorch.exir._serialize._program import deserialize_pte_binary

    soc_candidates = []
    if hasattr(QcomChipset, "SM8635"):
        _soc_info_table[QcomChipset.SM8635] = SocInfo(QcomChipset.SM8635, HtpInfo(HtpArch.V73, 4))
        soc_candidates.append(("SM8635", QcomChipset.SM8635))
    _soc_info_table[QcomChipset.SM8550] = SocInfo(QcomChipset.SM8550, HtpInfo(HtpArch.V73, 4))
    soc_candidates.append(("SM8550_4MB", QcomChipset.SM8550))

    class TinyProbe(torch.nn.Module):
        def __init__(self, lin: torch.nn.Module) -> None:
            super().__init__()
            self.lin = lin

        def forward(self, x: torch.Tensor) -> torch.Tensor:
            return self.lin(x)

    w_fp32 = torch.randn(64, 64, dtype=torch.float32)
    scales_blk = (w_fp32.view(64, 2, 32).abs().amax(dim=-1).clamp(min=1e-5) / 7.0).to(torch.float32)
    sample = (torch.randn(1, 16, 64, dtype=torch.float32),)

    chosen_specs = None
    for soc_label, soc_enum in soc_candidates:
        specs = generate_qnn_executorch_compiler_spec(
            soc_model=soc_enum,
            backend_options=backend_options,
            online_prepare=False,
            shared_buffer=False,
            use_mha2sha=True,
        )
        try:
            probe_mod = TinyProbe(ChannelInt8Linear(w_fp32)).eval()
            mgr = to_edge_transform_and_lower_to_qnn(probe_mod, sample, specs)
            pte_b = mgr.to_executorch().buffer
            is_4mb = check_ctx_bin_vtcm_4mb(pte_b)
            print(f"[SoC Probe] {soc_label} (id={int(soc_enum)}): skompilowano pomyślnie, strict_4mb_ctx={is_4mb}", flush=True)
            chosen_specs = specs
            if is_4mb:
                break
        except Exception as exc:
            print(f"[SoC Probe] {soc_label} odrzucony: {exc}", flush=True)

    if chosen_specs is None:
        raise RuntimeError("Nie udało się zainicjalizować QNN HTP dla żadnego kandydata SoC V73 (4 MB VTCM)!")

    quant_candidates = [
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

    for mode_name, lin_mod in quant_candidates:
        try:
            mod = TinyProbe(lin_mod).eval()
            mgr = to_edge_transform_and_lower_to_qnn(mod, sample, chosen_specs)
            pte_bytes = mgr.to_executorch().buffer
            prog = deserialize_pte_binary(pte_bytes).program
            plan = prog.execution_plan[0]
            n_del = len(plan.delegates)
            n_ops = len(plan.operators)
            print(f"[Quant Probe] {mode_name}: delegates={n_del}, cpu_operators={n_ops}, pte={len(pte_bytes)} B", flush=True)
            if n_del == 1 and n_ops == 0:
                print(f"[Quant Probe] Wybrano natywny tryb kwantyzacji QNN HTP: {mode_name}", flush=True)
                return chosen_specs, mode_name
        except Exception as exc:
            print(f"[Quant Probe] {mode_name} odrzucony przez kompilator QNN: {exc}", flush=True)

    raise RuntimeError("Żaden tryb kwantyzacji INT4/INT8 nie przeszedł sondy QNN HTP bez operatorów CPU!")


def verify_generated_pte(pte_path: Path) -> None:
    from executorch.backends.qualcomm.serialization.qc_schema_serialize import flatbuffer_to_option
    from executorch.exir._serialize._program import deserialize_pte_binary

    raw = pte_path.read_bytes()
    assert raw[4:8] == b"ET12", f"Nieprawidłowy magic .pte: {raw[:8]}"
    assert b"v2.47." in raw, "Brak sygnatury QAIRT v2.47.x w binarnym kontekście QNN!"
    check_ctx_bin_vtcm_4mb(raw)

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
        soc_id = int(opt.soc_info.soc_model)
        print(
            f"    soc_id={soc_id}, htp_arch={htp_arch}, vtcm_size_in_mb={vtcm_mb}, "
            f"weight_sharing={opt.backend_options.htp_options.use_weight_sharing}",
            flush=True,
        )
        assert htp_arch == 73, f"Oczekiwano Hexagon V73 (73), otrzymano {htp_arch}"
        assert vtcm_mb == 4, f"Oczekiwano limitu 4 MB VTCM dla SM8635, otrzymano {vtcm_mb} MB!"


def compile_for_config(
    repo_dir: Path,
    variant: str,
    prefix_len: int,
    buckets: List[int],
    output_path: Path,
) -> None:
    from executorch.backends.qualcomm.utils.check_qnn_version import get_sdk_build_id
    from executorch.backends.qualcomm.utils.utils import (
        generate_htp_compiler_spec,
        to_edge_transform_and_lower_to_qnn,
    )

    print(f"[QNN] Wykryty QAIRT SDK Build ID: {get_sdk_build_id()}", flush=True)

    backend_options = generate_htp_compiler_spec(
        use_fp16=True,
        use_multi_contexts=False,
        use_weight_sharing=True,
    )
    compiler_specs, quant_mode = select_soc_and_quant_mode(backend_options)

    ckpt_dir = repo_dir / "model" / "safetensors" / variant
    cfg_json = json.loads((ckpt_dir / "config.json").read_text(encoding="utf-8"))
    group_size = int(cfg_json.get("quantization", {}).get("group_size", 32))

    print(f"[1/4] Ładowanie wag Reverb-TTS ({variant}, group_size={group_size}, mode={quant_mode})...", flush=True)
    network = ReverbNetwork.load(ckpt_dir)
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
