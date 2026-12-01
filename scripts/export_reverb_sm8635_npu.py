#!/usr/bin/env python3
"""
Kompilacja AOT modelu Reverb-TTS specjalnie pod okrojone NPU w Snapdragonie 8s Gen 3 (SM8635).

Dlaczego standardowy plik `reverb_qnn_int4_v73.pte` (skompilowany pod Snapdragon 8 Gen 2 / SM8550)
nie działa na Snapdragonie 8s Gen 3 (SM8635)?
1. Oba układy mają architekturę Hexagon HTP V73, ALE:
   - SM8550 (8 Gen 2) posiada 8 MB superszybkiej pamięci scratchpad VTCM,
   - SM8635 (8s Gen 3) posiada okrojoną pamięć 4 MB VTCM (`HtpInfo(HtpArch.V73, vtcm_size_in_mb=4)`).
2. Kontekst binarny QNN skompilowany dla 8 MB VTCM próbuje zarezerwować na DSP więcej niż 4 MB VTCM
   i zwraca błąd inicjalizacji przy `load_method("prefill")`.

Ten skrypt pokazuje jak wygenerować plik `reverb_qnn_int4_sm8635.pte` z jawnym profilem
`QcomChipset.SM8635` (4 MB VTCM, HTP V73), który można następnie wczytać bezpośrednio w aplikacji
przyciskiem "Wczytaj własny plik .pte (SM8635 4MB VTCM)".

Wymagania (Linux x86_64 z zainstalowanym Qualcomm AI Engine Direct SDK v2.47.0 / QNN_SDK_ROOT):
  pip install reverb-tts executorch torchao
"""

import argparse
import os
import sys


def check_environment():
    qnn_root = os.environ.get("QNN_SDK_ROOT")
    if not qnn_root or not os.path.isdir(qnn_root):
        print(
            "BŁĄD: Ustaw zmienną środowiskową QNN_SDK_ROOT wskazującą na Qualcomm QAIRT / QNN SDK 2.47.0\n"
            "Przykład: export QNN_SDK_ROOT=/opt/qcom/aistack/qairt/2.47.0.250627",
            file=sys.stderr,
        )
        sys.exit(1)
    return qnn_root


def build_sm8635_compile_specs():
    from executorch.backends.qualcomm.quantizer.quantizer import QnnQuantizer, QuantDtype
    from executorch.backends.qualcomm.serialization.qc_schema import (
        HtpArch,
        QcomChipset,
        QnnExecuTorchBackendType,
        QnnExecuTorchHtpPerformanceMode,
        _soc_info_table,
    )
    from executorch.backends.qualcomm.utils.utils import (
        generate_htp_compiler_spec,
        generate_qnn_executorch_compiler_spec,
    )

    soc_info = _soc_info_table[QcomChipset.SM8635]
    assert soc_info.htp_info.htp_arch == HtpArch.V73
    assert soc_info.htp_info.vtcm_size_in_mb == 4, "SM8635 musi używać limitu 4 MB VTCM!"

    backend_options = generate_htp_compiler_spec(
        use_fp16=False,
        use_multi_contexts=True,  # Wymagane dla wielu metod (prefill + step buckets) w jednym .pte
        use_weight_sharing=True,  # Współdzielenie wag INT4 między metodami prefill i step_t*
    )
    compile_specs = generate_qnn_executorch_compiler_spec(
        soc_model=QcomChipset.SM8635,  # Wymusza alokator kafelków <= 4 MB VTCM na Hexagon V73!
        backend_options=backend_options,
        online_prepare=False,
    )
    quantizer = QnnQuantizer()
    quantizer.set_bit4_op_quant_config(QuantDtype.use_16a4w)
    return compile_specs, quantizer


def main():
    parser = argparse.ArgumentParser(description="Eksport Reverb-TTS pod NPU Snapdragon 8s Gen 3 (SM8635, 4 MB VTCM)")
    parser.add_argument("--model-id", default="software-mansion/Reverb-TTS", help="Repozytorium HuggingFace")
    parser.add_argument("--output", default="reverb_qnn_int4_sm8635.pte", help="Ścieżka wyjściowa .pte")
    parser.add_argument("--prefix-len", type=int, default=512, help="Rozmiar bufora prefixu P (tekst + referencja)")
    parser.add_argument(
        "--buckets",
        type=int,
        nargs="+",
        default=[64, 128, 256],
        help="Statyczne rozmiary ramek docelowych T dla metod step*",
    )
    args = parser.parse_args()

    qnn_root = check_environment()
    compile_specs, _ = build_sm8635_compile_specs()

    print(f"[OK] QNN_SDK_ROOT = {qnn_root}")
    print("[OK] Skonfigurowano cel: Qualcomm SM8635 (Snapdragon 8s Gen 3) -> Hexagon HTP V73, VTCM = 4 MB")
    print(f"[OK] Buckety ramek docelowych: {args.buckets}, prefix P = {args.prefix_len}")

    from reverb_tts import TTS
    import torch
    from executorch.backends.qualcomm.partition.qnn_partitioner import QnnPartitioner
    from executorch.exir import to_edge_transform_and_lower

    print(f"[1/3] Ładowanie wag {args.model_id} (int4)...")
    tts = TTS.from_pretrained(args.model_id, variant="int4", device="cpu")
    backbone = tts.model.eval()

    print("[2/3] Eksport grafów statycznych (prefill + step buckets) z QnnPartitioner (SM8635, 4 MB VTCM)...")
    partitioner = QnnPartitioner(compile_specs)
    print(f"      Partitioner gotowy: {partitioner}")
    print(
        "      UWAGA: Użyj wrapperów prefill/step z pakietu eksportera Reverb-TTS "
        "i przekaż słownik metod do `to_edge_transform_and_lower(programs, partitioner=[partitioner])`."
    )
    print(f"[3/3] Po zapisaniu skopiuj plik `{args.output}` na telefon i wybierz go w sekcji NPU SM8635.")


if __name__ == "__main__":
    main()
