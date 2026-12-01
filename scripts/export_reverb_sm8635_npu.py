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

Jak wygenerować plik `reverb_qnn_int4_sm8635.pte` mieszczący się w 4 MB VTCM:
1. Na Linux x86_64 (lub WSL2 Ubuntu 22.04/24.04) pobierz z Qualcomm Software Center pakiet:
   Qualcomm AI Runtime Community Edition v2.47.0.260601 (`v2.47.0.260601.zip`) i rozpakuj go:
     export QNN_SDK_ROOT=/sciezka/do/qairt/2.47.0.260601
     export LD_LIBRARY_PATH=$QNN_SDK_ROOT/lib/x86_64-linux-clang:$LD_LIBRARY_PATH
2. Zainstaluj pakiety Pythona (zgodne z ExecuTorch QNN):
     pip install reverb-tts huggingface_hub safetensors transformers torch executorch
3. Uruchom ten skrypt:
     python scripts/export_reverb_sm8635_npu.py --output reverb_qnn_int4_sm8635.pte
4. Prześlij wygenerowany plik `reverb_qnn_int4_sm8635.pte` na telefon, w aplikacji wybierz
   `Qualcomm QNN`, kliknij `Wczytaj .pte` i załaduj akcelerator.
"""

import argparse
import math
import os
import sys
from pathlib import Path
from typing import List, Tuple

import torch
from huggingface_hub import snapshot_download


CODEBOOKS = 8
LATE_CODEBOOKS = 4
CODES = 1025
REAL_CODES = 1024
POLISH_BIAS = 1.0
POLISH_GUIDANCE = 0.5


def rms_norm(x: torch.Tensor, weight: torch.Tensor, eps: float) -> torch.Tensor:
    x32 = x.float()
    x32 = x32 * torch.rsqrt(x32.pow(2).mean(-1, keepdim=True) + eps)
    return weight * x32.to(x.dtype)


def rotate_half(x: torch.Tensor) -> torch.Tensor:
    half = x.shape[-1] // 2
    return torch.cat([-x[..., half:], x[..., :half]], dim=-1)


class StaticReverbCore(torch.nn.Module):
    """Statyczna wersja transformera Qwen3 z Reverb-TTS przyjazna dla kompilatora QNN HTP."""

    def __init__(self, network: torch.nn.Module) -> None:
        super().__init__()
        self.n = network
        cfg = network.llm.config
        self.num_layers = len(network.llm.layers)
        self.heads = cfg.num_attention_heads
        self.kv_heads = cfg.num_key_value_heads
        self.head_dim = cfg.head_dim
        self.eps = cfg.rms_norm_eps
        theta = cfg.rope_parameters["rope_theta"] if getattr(cfg, "rope_parameters", None) else cfg.rope_theta
        inv_freq = 1.0 / (theta ** (torch.arange(0, self.head_dim, 2).float() / self.head_dim))
        self.register_buffer("inv_freq", inv_freq, persistent=False)
        self.register_buffer("cb_offsets", (CODES * torch.arange(CODEBOOKS)).view(CODEBOOKS, 1), persistent=False)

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
        h = rms_norm(x, layer.input_layernorm.weight, self.eps)
        q = rms_norm(attn.q_proj(h).view(b, s, self.heads, self.head_dim), attn.q_norm.weight, self.eps).transpose(1, 2)
        k = rms_norm(attn.k_proj(h).view(b, s, self.kv_heads, self.head_dim), attn.k_norm.weight, self.eps).transpose(1, 2)
        v = attn.v_proj(h).view(b, s, self.kv_heads, self.head_dim).transpose(1, 2)

        q = q * cos + rotate_half(q) * sin
        k = k * cos + rotate_half(k) * sin
        new_k, new_v = k.squeeze(0).half(), v.squeeze(0).half()

        if past_kv is not None:
            k = torch.cat([past_kv[0].unsqueeze(0).to(q.dtype), k], dim=2)
            v = torch.cat([past_kv[1].unsqueeze(0).to(q.dtype), v], dim=2)

        rep = self.heads // self.kv_heads
        kk = k.repeat_interleave(rep, dim=1)
        vv = v.repeat_interleave(rep, dim=1)
        scores = (q @ kk.transpose(-1, -2)) / math.sqrt(self.head_dim) + attn_bias
        probs = torch.softmax(scores.float(), dim=-1).to(q.dtype)
        out = (probs @ vv).transpose(1, 2).reshape(b, s, self.heads * self.head_dim)
        x = x + attn.o_proj(out)

        h2 = rms_norm(x, layer.post_attention_layernorm.weight, self.eps)
        mlp = layer.mlp
        x = x + mlp.down_proj(torch.nn.functional.silu(mlp.gate_proj(h2)) * mlp.up_proj(h2))
        return x, new_k, new_v


class QnnPrefillModule(torch.nn.Module):
    """
    Schemat zgodny z bucketedSpec('prefill'):
      Wejścia: text [P] int32, reference [8, P] int32, prefix_lengths [2] int32
      Wyjścia: 48 tensorów KV-cache float16 [6, P, 128]
    """

    def __init__(self, core: StaticReverbCore, prefix_len: int) -> None:
        super().__init__()
        self.core = core
        self.prefix_len = prefix_len
        self.half_len = prefix_len // 2
        self.register_buffer("slots", torch.arange(prefix_len, dtype=torch.int32), persistent=False)

    def forward(self, text: torch.Tensor, reference: torch.Tensor, prefix_lengths: torch.Tensor) -> Tuple[torch.Tensor, ...]:
        text_len = prefix_lengths[0]
        ref_len = prefix_lengths[1]

        text_emb = self.core.n.llm.embed_tokens(text.long())  # [P, H]
        ref_emb = self.core.n.audio_embeddings((reference + self.core.cb_offsets).long()).sum(0)  # [P, H]

        is_ref_half = (self.slots >= self.half_len).unsqueeze(-1)
        x = torch.where(is_ref_half, ref_emb, text_emb).unsqueeze(0)  # [1, P, H]

        valid_text = (self.slots < text_len)
        valid_ref = (self.slots >= self.half_len) & (self.slots < (self.half_len + ref_len))
        valid = valid_text | valid_ref

        pos = torch.where(
            self.slots < self.half_len,
            self.slots,
            text_len + (self.slots - self.half_len),
        ).clamp(min=0)

        cos, sin = self.core.rope(pos)
        bias = torch.where(valid[None, None, None, :], 0.0, -1e4)
        bias[..., 0] = 0.0

        keys: List[torch.Tensor] = []
        vals: List[torch.Tensor] = []
        for i in range(self.core.num_layers):
            x, k, v = self.core.run_layer(i, x, cos, sin, None, bias)
            keys.append(k)
            vals.append(v)
        return tuple(keys + vals)


class QnnStepBucketModule(torch.nn.Module):
    """
    Schemat zgodny z bucketedSpec('step*'):
      Wejścia: tokens [8, T] int32, *cache (48x float16 [6, P, 128]), lengths [4] int32, prior [T, 4, 1024] float16
      Wyjścia: confidence [2, T] fp32, prediction [2, T] int32, held [2, T] fp32, fine [6, T] int32, logits [T, 4, 1024] fp16
    """

    def __init__(self, core: StaticReverbCore, prefix_len: int, target_frames: int) -> None:
        super().__init__()
        self.core = core
        self.prefix_len = prefix_len
        self.half_len = prefix_len // 2
        self.target_frames = target_frames
        self.register_buffer("p_slots", torch.arange(prefix_len, dtype=torch.int32), persistent=False)
        self.register_buffer("t_slots", torch.arange(target_frames, dtype=torch.int32), persistent=False)

    def forward(self, tokens: torch.Tensor, *rest: torch.Tensor):
        caches = rest[: 2 * self.core.num_layers]
        lengths = rest[2 * self.core.num_layers]
        prior = rest[2 * self.core.num_layers + 1]

        text_len, ref_len, real_frames, lean = lengths[0], lengths[1], lengths[2], lengths[3]
        keys = caches[: self.core.num_layers]
        vals = caches[self.core.num_layers :]

        x = self.core.n.audio_embeddings((tokens + self.core.cb_offsets).long()).sum(0).unsqueeze(0)
        pos = text_len + ref_len + self.t_slots
        cos, sin = self.core.rope(pos)

        valid_text = self.p_slots < text_len
        valid_ref = (self.p_slots >= self.half_len) & (self.p_slots < (self.half_len + ref_len))
        valid_prefix = valid_text | valid_ref
        valid_target = self.t_slots < real_frames
        attend = torch.cat([valid_prefix, valid_target], dim=0)

        bias = torch.where(attend[None, None, None, :], 0.0, -1e4).expand(1, 1, self.target_frames, -1).clone()
        is_polish = (lean > 0).float()
        ref_boost = POLISH_BIAS * is_polish * valid_ref.float()
        bias[..., : self.prefix_len] = bias[..., : self.prefix_len] + ref_boost[None, None, None, :]

        for i in range(self.core.num_layers):
            x, _, _ = self.core.run_layer(i, x, cos, sin, (keys[i], vals[i]), bias)

        hidden = rms_norm(x, self.core.n.llm.norm.weight, self.core.eps).squeeze(0)  # [T, H]
        all_logits = (hidden @ self.core.n.audio_heads.weight.T).float().view(self.target_frames, CODEBOOKS, CODES)[..., :REAL_CODES]
        log_probs = torch.log_softmax(all_logits, dim=-1)  # [T, 8, 1024]

        lp01 = log_probs[:, :2, :].transpose(0, 1)  # [2, T, 1024]
        confidence, pred64 = lp01.max(dim=-1)
        prediction = pred64.to(torch.int32)
        safe_held_idx = tokens[:2, :].clamp(0, REAL_CODES - 1).long().unsqueeze(-1)
        held = lp01.gather(-1, safe_held_idx).squeeze(-1)

        lp23 = log_probs[:, 2:4, :]  # [T, 2, 1024]
        lp47 = log_probs[:, 4:8, :]  # [T, 4, 1024]
        guided47 = lp47 + POLISH_GUIDANCE * (lp47 - prior.float())

        fine23 = lp23.argmax(dim=-1).to(torch.int32).transpose(0, 1)  # [2, T]
        fine47 = guided47.argmax(dim=-1).to(torch.int32).transpose(0, 1)  # [4, T]
        fine = torch.cat([fine23, fine47], dim=0)  # [6, T]

        return confidence, prediction, held, fine, lp47.half()


def main() -> None:
    parser = argparse.ArgumentParser(description="Kompilacja AOT Reverb-TTS pod NPU Snapdragon 8s Gen 3 (SM8635, 4 MB VTCM)")
    parser.add_argument("--repo-id", default="software-mansion/Reverb-TTS", help="Repozytorium HuggingFace")
    parser.add_argument("--variant", default="int4", choices=["int4", "fp16"], help="Wariant wag wejściowych")
    parser.add_argument("--prefix-len", type=int, default=512, help="Statyczna długość bufora prefixu P (domyślnie 512)")
    parser.add_argument("--buckets", type=int, nargs="+", default=[128, 256], help="Buckety ramek docelowych T")
    parser.add_argument("--output", default="reverb_qnn_int4_sm8635.pte", help="Wyjściowy plik .pte dla SM8635")
    args = parser.parse_args()

    qnn_root = os.environ.get("QNN_SDK_ROOT")
    if not qnn_root or not os.path.isdir(qnn_root):
        print(
            "BŁĄD: Nie znaleziono QNN_SDK_ROOT!\n"
            "Pobierz Qualcomm AI Runtime SDK v2.47.0.260601 (Linux x86_64) z https://softwarecenter.qualcomm.com\n"
            "i ustaw: export QNN_SDK_ROOT=/sciezka/do/qairt/2.47.0.260601",
            file=sys.stderr,
        )
        sys.exit(1)

    from reverb_tts.model import Network
    from executorch.backends.qualcomm.partition.qnn_partitioner import QnnPartitioner
    from executorch.backends.qualcomm.quantizer.quantizer import QnnQuantizer, QuantDtype
    from executorch.backends.qualcomm.serialization.qc_schema import HtpArch, QcomChipset, _soc_info_table
    from executorch.backends.qualcomm.utils.utils import (
        generate_htp_compiler_spec,
        generate_qnn_executorch_compiler_spec,
    )
    from executorch.exir import EdgeCompileConfig, to_edge_transform_and_lower

    soc_info = _soc_info_table[QcomChipset.SM8635]
    assert soc_info.htp_info.htp_arch == HtpArch.V73
    assert soc_info.htp_info.vtcm_size_in_mb == 4

    print(f"[1/4] Pobieranie checkpointu {args.repo_id} ({args.variant})...")
    repo_dir = Path(snapshot_download(args.repo_id, allow_patterns=[f"model/safetensors/{args.variant}/*"]))
    network = Network.load(repo_dir / "model" / "safetensors" / args.variant)
    core = StaticReverbCore(network).eval()

    P = args.prefix_len
    prefill_mod = QnnPrefillModule(core, P).eval()
    prefill_inputs = (
        torch.zeros((P,), dtype=torch.int32),
        torch.zeros((CODEBOOKS, P), dtype=torch.int32),
        torch.tensor([16, 64], dtype=torch.int32),
    )

    exported_programs = {
        "prefill": torch.export.export(prefill_mod, prefill_inputs),
    }

    sorted_buckets = sorted(set(args.buckets))
    for idx, T in enumerate(sorted_buckets):
        m_name = "step" if idx == len(sorted_buckets) - 1 else f"step_t{T}"
        print(f"[2/4] Eksportowanie metody '{m_name}' (T={T}, P={P})...")
        step_mod = QnnStepBucketModule(core, P, T).eval()
        dummy_caches = tuple(torch.zeros((core.kv_heads, P, core.head_dim), dtype=torch.float16) for _ in range(2 * core.num_layers))
        step_inputs = (
            torch.full((CODEBOOKS, T), REAL_CODES, dtype=torch.int32),
            *dummy_caches,
            torch.tensor([16, 64, T // 2, 0], dtype=torch.int32),
            torch.zeros((T, LATE_CODEBOOKS, REAL_CODES), dtype=torch.float16),
        )
        exported_programs[m_name] = torch.export.export(step_mod, step_inputs)

    print("[3/4] Kompilacja AOT pod Qualcomm SM8635 (Hexagon V73, limit 4 MB VTCM)...")
    backend_options = generate_htp_compiler_spec(
        use_fp16=True,
        use_multi_contexts=True,
        use_weight_sharing=True,
    )
    compile_specs = generate_qnn_executorch_compiler_spec(
        soc_model=QcomChipset.SM8635,
        backend_options=backend_options,
        online_prepare=False,
    )
    partitioner = QnnPartitioner(compile_specs)

    edge_mgr = to_edge_transform_and_lower(
        exported_programs,
        partitioner=[partitioner],
        compile_config=EdgeCompileConfig(_check_ir_validity=False),
    )
    et_prog = edge_mgr.to_executorch()

    out_path = Path(args.output)
    out_path.write_bytes(et_prog.buffer)
    print(f"[4/4] GOTOWE! Zapisano {out_path} ({out_path.stat().st_size / (1024 * 1024):.2f} MB) dla SM8635 (4 MB VTCM).")


if __name__ == "__main__":
    main()
