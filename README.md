# Reverb-TTS Android (Vulkan Compute & Qualcomm QNN NPU)

Natywna aplikacja na Androida (**Kotlin + Jetpack Compose + C++20 JNI ExecuTorch + Verbalis**) uruchamiająca lokalnie model **[Software Mansion Reverb-TTS](https://huggingface.co/software-mansion/Reverb-TTS)** (297M parametrów INT4 + kodek Higgs Audio v2) z pełną akceleracją sprzętową **GPU Vulkan Compute** oraz **Qualcomm QNN Hexagon NPU** — **w 100% bez udziału procesora CPU (`libxnnpack_executorch_backend.so` całkowicie wykluczony z pakietu APK)**.

Aplikacja pozwala odtwarzać zdania w języku **polskim** oraz przeprowadzać lokalne **klonowanie głosu Zero-Shot** z krótkiego nagrania mikrofonowego (3–15 sekund) lub pliku WAV/M4A/MP3 bezpośrednio w telefonie.

---

## Pobieranie gotowego pliku APK

Gotowy, podpisany pakiet instalacyjny (`Reverb-v1.0.0.apk` / `app-release.apk`, `arm64-v8a`, Android 9.0+) jest dostępny w zakładce **[Releases](https://github.com/malcerz/Reverb/releases)**.

---

## Najważniejsze funkcje

- **Synteza mowy po polsku (offline na urządzeniu):**
  - Wbudowany natywny normalizator tekstu **[Verbalis C++20](https://github.com/software-mansion-labs/Verbalis)** dla języka polskiego (`pl`), automatycznie zamieniający liczby, daty, skróty i symbole na formę mówioną przed tokenizacją.
  - Wbudowany w `assets/` oficjalny tokenizer BPE (62k tokenów) oraz polski głos referencyjny `pl_male_standard`.
  - Pobieranie wag akceleratora `.pte` bezpośrednio z Hugging Face z obsługą wznawiania (`HTTP Range`).
- **Lokalne klonowanie głosu Zero-Shot (3–15 s):**
  - Nagrywanie próbki 24 kHz mono z mikrofonu (z miernikiem poziomu dBFS na żywo) lub import plików audio (`WAV`, `M4A`, `MP3`, `OGG`, `FLAC`) z automatycznym resamplingiem do 24 kHz.
  - Kodowanie głosu do 8-warstwowych tokenów RVQ przy użyciu akcelerowanego modelu `codec_encoder_vulkan_int8.pte` na **Vulkan Compute**.
  - Trwały zapis sklonowanych profili głosowych w pamięci aplikacji.
- **Telemetria sprzętowa na żywo:**
  - Automatyczna detekcja układu SoC (Snapdragon / MediaTek), fizycznej karty GPU Vulkan (`vkEnumeratePhysicalDevices`), zarejestrowanych backendów ExecuTorch oraz pomiar czasów `prefill`, `dyfuzji`, `dekodera` i współczynnika `RTFx`.

---

## Obsługiwane układy i techniki akceleracji (0% CPU)

| Tryb akceleracji | Jednostka obliczeniowa | Obsługiwane procesory | Modele `.pte` |
| :--- | :--- | :--- | :--- |
| **Vulkan Compute** *(domyślny na 8s Gen 3 i MediaTek)* | **GPU** (shadery obliczeniowe Vulkan 1.1+) | **Qualcomm Snapdragon** (Adreno, m.in. **Snapdragon 8s Gen 3 `SM8635` Adreno 735**) oraz **MediaTek Dimensity** (ARM Mali / Immortalis) | `reverb_vulkan_int4.pte` + `codec_decoder_vulkan_fp16.pte` + `codec_encoder_vulkan_int8.pte` |
| **Qualcomm QNN (HTP)** | **NPU** (Hexagon Tensor Processor) + **GPU Vulkan** dla kodeka | **Snapdragon 8 Gen 1 (`SM8450` v69)**, **8+ Gen 1 (`SM8475` v69)**, **8 Gen 2 (`SM8550` v73)**, **8 Gen 3 (`SM8650` v75)**, **8 Elite (`SM8750` v79)**, **8 Elite Gen 5 (`SM8850` v81)** + wsparcie własnego pliku 4 MB VTCM dla **8s Gen 3 (`SM8635` v73)** | `reverb_qnn_int4_v69..v81.pte` + kodek Vulkan |

### Uwaga techniczna: Snapdragon 8s Gen 3 (`SM8635`) i pamięć 4 MB VTCM
Układ **Snapdragon 8s Gen 3 (`SM8635`)** posiada architekturę NPU **Hexagon HTP V73** (taką jak Snapdragon 8 Gen 2 `SM8550`, a nie V75 ze Snapdragona 8 Gen 3 `SM8650`), jednak z **okrojoną o połowę pamięcią podręczną scratchpad VTCM: 4 MB zamiast 8 MB** (`SocInfo(QcomChipset.SM8635, HtpInfo(HtpArch.V73, 4))`).

- Standardowy plik `reverb_qnn_int4_v73.pte` z repozytorium Hugging Face jest skompilowany z budżetem 8 MB VTCM dla `SM8550`, dlatego na `SM8635` aplikacja domyślnie wybiera stabilny i szybki **Vulkan Compute (Adreno 735)**.
- Jednocześnie w warstwie natywnej (`reverb_jni.cpp`, `ReverbNative.kt`, `AndroidManifest.xml`) odblokowaliśmy pełną obsługę `SM8635 -> Hexagon V73`, `libcdsprpc.so` oraz `ADSP_LIBRARY_PATH`. W katalogu [`scripts/export_reverb_sm8635_npu.py`](scripts/export_reverb_sm8635_npu.py) znajduje się skrypt kompilacji AOT z celem `QcomChipset.SM8635` (`vtcm_size_in_mb=4`), a wygenerowany plik `.pte` można wczytać bezpośrednio w interfejsie aplikacji.

### Uwaga techniczna: MediaTek Dimensity
Natywny kompilator AOT dla układów APU MediaTeka (**MediaTek NeuroPilot Express SDK**) nie jest publicznie dostępny poza NDA producenta i Software Mansion nie publikuje plików `.pte` dla NeuroPilot. Na procesorach **MediaTek Dimensity** aplikacja wykonuje 100% obliczeń sprzętowo na układzie graficznym **ARM Mali / Immortalis** poprzez **Vulkan Compute (`VulkanBackend` INT4/FP16)** bez użycia CPU.

---

## Architektura projektu

```text
app/src/main/
├── assets/
│   ├── tokenizer.json               # Oficjalny tokenizer BPE (62 035 tokenów)
│   └── voices/pl_male_standard.json # Wbudowany polski głos referencyjny
├── cpp/
│   ├── CMakeLists.txt               # CMake C++20 (ExecuTorch + Vulkan + QNN + Verbalis, bez XNNPACK)
│   ├── reverb_jni.cpp               # Natywny mostek JNI: sesje Vulkan/QNN, sampler Gumbel, HFTokenizer, Verbalis
│   └── third_party/                 # Nagłówki ExecuTorch oraz źródła C++20 Verbalis
├── jniLibs/arm64-v8a/
│   ├── libexecutorch.so
│   ├── libvulkan_executorch_backend.so
│   └── libqnn_executorch_backend.so
└── java/pl/reverb/npu/
    ├── engine/                      # Pobieranie modeli, dzielenie tekstu, AudioRecord/AudioTrack 24 kHz, WAV I/O
    ├── nativebridge/                # Konfiguracja ADSP_LIBRARY_PATH i wiązania JNI
    └── ui/                          # Interfejs Material 3 w Jetpack Compose
```

---

## Budowanie ze źródeł

Wymagania: **JDK 17/21**, **Android SDK (API 36)**, **NDK 28+** oraz **CMake 3.22.1** (pobierane automatycznie przez Gradle).

### Wersja Debug
```powershell
.\gradlew.bat assembleDebug
```

### Wersja Release (podpisywana kluczem PKCS12)
```powershell
.\Zbuduj_Release.bat
```

---

## Licencja i podziękowania

- Kod aplikacji: **Apache License 2.0**.
- Model **[software-mansion/Reverb-TTS](https://huggingface.co/software-mansion/Reverb-TTS)** (Software Mansion AI Labs): kod na licencji Apache 2.0, **wagi modelu na licencji [CC BY-NC 4.0](https://creativecommons.org/licenses/by-nc/4.0/)** (do użytku niekomercyjnego z podaniem autorstwa).
- Kodek audio: **[Higgs Audio v2 Tokenizer](https://huggingface.co/software-mansion/higgs-audio-v2-tokenizer-ExecuTorch)**.
- Normalizacja tekstu: **[Verbalis](https://github.com/software-mansion-labs/Verbalis)** (Software Mansion AI Labs).
