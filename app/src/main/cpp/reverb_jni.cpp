#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <sys/system_properties.h>
#include <vulkan/vulkan.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <memory>
#include <mutex>
#include <numeric>
#include <sstream>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <vector>

#include <executorch/extension/module/module.h>
#include <executorch/extension/tensor/tensor.h>
#include <executorch/runtime/backend/interface.h>
#include <executorch/runtime/core/error.h>
#include <pytorch/tokenizers/hf_tokenizer.h>
#include <verbalis/verbalizer.h>

#define LOG_TAG "ReverbJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

using executorch::aten::ScalarType;
using executorch::aten::SizesType;
using executorch::aten::TensorShapeDynamism;
using executorch::extension::Module;
using executorch::extension::TensorPtr;
using executorch::extension::from_blob;
using executorch::runtime::EValue;

constexpr int kCodebooks = 8;
constexpr int kLateCodebooks = 4; // codebooks 4-7
constexpr int kCodes = 1024;
constexpr int64_t kMaskCode = 1024;
constexpr int kCacheLayers = 24;
constexpr int kCacheHeads = 6;
constexpr int kCacheHeadDim = 128;
constexpr int kSampleRate = 24000;
constexpr int kFrameSamples = 960; // 24000 / 25 Hz

// Sampler constants matching Software Mansion's Reverb-TTS pipeline
constexpr double kTShift = 0.1;
constexpr double kCodebookPenalty = 5.0;
constexpr double kPositionTemperature = 5.0;

std::string readSystemProp(const char* key) {
    const prop_info* pi = __system_property_find(key);
    if (pi == nullptr) return "";
    std::string result;
    __system_property_read_callback(
        pi,
        [](void* cookie, const char*, const char* value, uint32_t) {
            *static_cast<std::string*>(cookie) = value ? value : "";
        },
        &result);
    return result;
}

std::string jsonEscape(const std::string& s) {
    std::ostringstream oss;
    for (unsigned char c : s) {
        switch (c) {
            case '"': oss << "\\\""; break;
            case '\\': oss << "\\\\"; break;
            case '\n': oss << "\\n"; break;
            case '\r': oss << "\\r"; break;
            case '\t': oss << "\\t"; break;
            default:
                if (c < 0x20) oss << " ";
                else oss << c;
        }
    }
    return oss.str();
}

struct VulkanGpuInfo {
    bool available = false;
    std::string deviceName;
    std::string apiVersion;
    uint32_t vendorId = 0;
};

VulkanGpuInfo queryVulkanGpu() {
    VulkanGpuInfo info;
    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "ReverbTTS";
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo createInfo{};
    createInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    createInfo.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    if (vkCreateInstance(&createInfo, nullptr, &instance) != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        return info;
    }

    uint32_t deviceCount = 0;
    if (vkEnumeratePhysicalDevices(instance, &deviceCount, nullptr) == VK_SUCCESS && deviceCount > 0) {
        std::vector<VkPhysicalDevice> devices(deviceCount);
        if (vkEnumeratePhysicalDevices(instance, &deviceCount, devices.data()) == VK_SUCCESS) {
            VkPhysicalDeviceProperties props{};
            vkGetPhysicalDeviceProperties(devices[0], &props);
            info.available = true;
            info.deviceName = props.deviceName;
            info.vendorId = props.vendorID;
            std::ostringstream ver;
            ver << VK_VERSION_MAJOR(props.apiVersion) << "."
                << VK_VERSION_MINOR(props.apiVersion) << "."
                << VK_VERSION_PATCH(props.apiVersion);
            info.apiVersion = ver.str();
        }
    }
    vkDestroyInstance(instance, nullptr);
    return info;
}

struct QnnSocProfile {
    int htpArch = 0;
    int vtcmMb = 0;
    bool isCutDownVtcm = false;
    const char* marketingName = "";
};

// Complete Qualcomm Hexagon HTP table including Snapdragon 8s Gen 3 (SM8635) with 4 MB VTCM
const std::unordered_map<std::string, QnnSocProfile>& getQnnSocTable() {
    static const std::unordered_map<std::string, QnnSocProfile> table = {
        {"SM8450", {69, 8, false, "Snapdragon 8 Gen 1"}},
        {"SM8475", {69, 8, false, "Snapdragon 8+ Gen 1"}},
        {"SM8550", {73, 8, false, "Snapdragon 8 Gen 2"}},
        {"SM8635", {73, 4, true,  "Snapdragon 8s Gen 3 (Hexagon V73, 4 MB VTCM)"}},
        {"SM7675", {73, 4, true,  "Snapdragon 7+ Gen 3 (Hexagon V73, 4 MB VTCM)"}},
        {"SM8650", {75, 8, false, "Snapdragon 8 Gen 3"}},
        {"SM8750", {79, 8, false, "Snapdragon 8 Elite"}},
        {"SM8845", {81, 8, false, "Snapdragon 8s Gen 4 / 8 Elite"}},
        {"SM8850", {81, 8, false, "Snapdragon 8 Elite Gen 5"}},
    };
    return table;
}

int roundHalfEven(double value) {
    double rounded = std::round(value);
    if (std::abs(rounded - value) == 0.5 && (static_cast<long long>(rounded) % 2 != 0)) {
        return static_cast<int>(rounded - 1.0);
    }
    return static_cast<int>(rounded);
}

// Mulberry32 PRNG matching Software Mansion's TypeScript sampler
class Mulberry32 {
public:
    explicit Mulberry32(uint32_t seed) : state_(seed) {}
    double next() {
        state_ += 0x6D2B79F5u;
        uint32_t t = state_;
        t = (t ^ (t >> 15)) * (t | 1u);
        t ^= t + (t ^ (t >> 7)) * (t | 61u);
        return static_cast<double>(t ^ (t >> 14)) / 4294967296.0;
    }
private:
    uint32_t state_;
};

std::vector<double> commitSchedule(int steps) {
    std::vector<double> sched(steps + 1, 0.0);
    for (int i = 0; i <= steps; ++i) {
        double t = static_cast<double>(i) / static_cast<double>(steps);
        sched[i] = (kTShift * t) / (1.0 - (1.0 - kTShift) * t);
    }
    return sched;
}

void samplePass(
    std::vector<int64_t>& tokens,
    int frames,
    const std::vector<float>& confidence,
    const std::vector<int64_t>& prediction,
    const std::vector<float>& heldLogProb,
    int step,
    const std::vector<double>& schedule,
    double remaskRatio,
    Mulberry32& rng
) {
    const int slots = 2 * frames;
    const bool last = (step == static_cast<int>(schedule.size()) - 2);
    std::vector<double> score(slots, 0.0);
    std::vector<int> masked;
    std::vector<int> held;
    masked.reserve(slots);
    held.reserve(slots);

    for (int i = 0; i < slots; ++i) {
        double u = rng.next();
        double gumbel = -std::log(-std::log(u + 1e-10) + 1e-10);
        if (tokens[i] != kMaskCode) {
            held.push_back(i);
            continue;
        }
        double penalty = kCodebookPenalty * static_cast<double>(i / frames);
        score[i] = (static_cast<double>(confidence[i]) - penalty) / kPositionTemperature + gumbel;
        masked.push_back(i);
    }

    int share = static_cast<int>(std::ceil(static_cast<double>(slots) * (schedule[step + 1] - schedule[step])));
    int count = last ? static_cast<int>(masked.size()) : std::min(static_cast<int>(masked.size()), share);

    std::sort(masked.begin(), masked.end(), [&](int a, int b) {
        return score[a] > score[b];
    });
    for (int k = 0; k < count; ++k) {
        int idx = masked[k];
        tokens[idx] = prediction[idx];
    }

    if (last || remaskRatio <= 0.0) return;

    std::sort(held.begin(), held.end(), [&](int a, int b) {
        return heldLogProb[a] < heldLogProb[b];
    });
    int remaskCount = std::min(static_cast<int>(held.size()), roundHalfEven(remaskRatio * static_cast<double>(count)));
    for (int k = 0; k < remaskCount; ++k) {
        tokens[held[k]] = kMaskCode;
    }
}

std::string verifyAcceleratorBackends(Module& mod, const std::string& label) {
    auto namesRes = mod.method_names();
    if (!namesRes.ok()) {
        throw std::runtime_error(label + ": nie można odczytać metod modelu .pte (" +
                                 std::to_string(static_cast<int>(namesRes.error())) + ")");
    }
    std::vector<std::string> usedBackends;
    for (const auto& mName : namesRes.get()) {
        if (mName == "get_model_schema") continue;
        auto metaRes = mod.method_meta(mName);
        if (!metaRes.ok()) {
            throw std::runtime_error(label + ": błąd odczytu metadanych metody '" + mName +
                                     "' (kod ExecuTorch " + std::to_string(static_cast<int>(metaRes.error())) +
                                     "). Jeśli to QNN na Snapdragon 8s Gen 3 (SM8635), binarny kontekst V73 mógł przekroczyć 4 MB VTCM.");
        }
        const auto& meta = metaRes.get();
        size_t nBackends = meta.num_backends();
        if (nBackends == 0) {
            throw std::runtime_error(label + ": metoda '" + mName + "' nie używa żadnego akceleratora NPU/GPU (odrzucenie trybu CPU)!");
        }
        for (size_t i = 0; i < nBackends; ++i) {
            auto bNameRes = meta.get_backend_name(i);
            if (!bNameRes.ok()) continue;
            std::string bName = bNameRes.get();
            if (bName.find("Xnnpack") != std::string::npos || bName.find("xnnpack") != std::string::npos) {
                throw std::runtime_error(label + ": wykryto zabroniony backend CPU (" + bName + ")!");
            }
            if (executorch::runtime::get_backend_class(bName.c_str()) == nullptr) {
                throw std::runtime_error(label + ": backend '" + bName + "' nie jest zarejestrowany w runtime!");
            }
            if (std::find(usedBackends.begin(), usedBackends.end(), bName) == usedBackends.end()) {
                usedBackends.push_back(bName);
            }
        }
    }
    std::ostringstream oss;
    for (size_t i = 0; i < usedBackends.size(); ++i) {
        if (i > 0) oss << "+";
        oss << usedBackends[i];
    }
    return oss.str();
}

struct QnnBucketInfo {
    std::string methodName;
    int frames = 0;
};

class NativeEngineState {
public:
    std::mutex mutex;
    std::unordered_map<std::string, std::unique_ptr<verbalis::Verbalizer>> verbalizers;
    std::unique_ptr<tokenizers::HFTokenizer> tokenizer;

    std::unique_ptr<Module> backbone;
    std::unique_ptr<Module> codecDecoder;
    std::unique_ptr<Module> codecEncoder;

    std::string encoderPath;
    std::string backboneBackendName;
    std::string codecBackendName;
    bool isQnnBucketed = false;

    // Limits
    int maxPromptTokens = 512;
    int maxReferenceFrames = 512;
    int minTargetFrames = 10;
    int maxTargetFrames = 1024;

    // QNN Bucketed metadata
    int qnnPrefix = 0;
    std::vector<QnnBucketInfo> qnnBuckets;

    std::string lastPerfSummary;

    verbalis::Verbalizer& getVerbalizer(const std::string& lang) {
        auto it = verbalizers.find(lang);
        if (it != verbalizers.end()) return *it->second;
        auto v = std::make_unique<verbalis::Verbalizer>(lang);
        auto& ref = *v;
        verbalizers[lang] = std::move(v);
        return ref;
    }
};

NativeEngineState& getState() {
    static NativeEngineState state;
    return state;
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_pl_reverb_npu_nativebridge_ReverbNative_nativeInitBackends(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jNativeLibDir
) {
    const char* cDir = env->GetStringUTFChars(jNativeLibDir, nullptr);
    std::string libDir(cDir ? cDir : "");
    if (cDir) env->ReleaseStringUTFChars(jNativeLibDir, cDir);

    using GetBackendClassFn = executorch::runtime::BackendInterface* (*)(const char*);

    try {
        auto loadAndBridgeBackend = [&](const std::string& soName, const char* backendName, bool required) {
            std::string fullPath = libDir.empty() ? soName : (libDir + "/" + soName);
            dlerror();
            void* handle = dlopen(fullPath.c_str(), RTLD_NOW | RTLD_GLOBAL);
            if (!handle && !libDir.empty()) {
                dlerror();
                handle = dlopen(soName.c_str(), RTLD_NOW | RTLD_GLOBAL);
            }
            if (!handle) {
                const char* err = dlerror();
                std::string errMsg = err ? err : "unknown dlopen error";
                if (required) {
                    throw std::runtime_error("Nie udało się załadować biblioteki " + soName + ": " + errMsg);
                } else {
                    LOGI("Optional backend %s skipped on this SoC: %s", soName.c_str(), errMsg.c_str());
                    return;
                }
            }

            // If Android Bionic isolated the backend's PLT into its local registry, bridge its singleton via dlsym!
            if (executorch::runtime::get_backend_class(backendName) == nullptr) {
                dlerror();
                auto fn = reinterpret_cast<GetBackendClassFn>(
                    dlsym(handle, "_ZN10executorch7runtime17get_backend_classEPKc")
                );
                if (fn != nullptr) {
                    executorch::runtime::BackendInterface* cls = fn(backendName);
                    if (cls != nullptr) {
                        auto regErr = executorch::runtime::register_backend(
                            executorch::runtime::Backend{backendName, cls}
                        );
                        LOGI("Bridged backend %s into libexecutorch.so via dlsym (err=%d)",
                             backendName, static_cast<int>(regErr));
                    }
                }
            }

            if (required && executorch::runtime::get_backend_class(backendName) == nullptr) {
                throw std::runtime_error(
                    std::string("Backend ") + backendName + " nie zarejestrował się w ExecuTorch po załadowaniu " + soName
                );
            }
            LOGI("Backend %s active in ExecuTorch runtime!", backendName);
        };

        loadAndBridgeBackend("libvulkan_executorch_backend.so", "VulkanBackend", /*required=*/true);
        loadAndBridgeBackend("libqnn_executorch_backend.so", "QnnBackend", /*required=*/false);
    } catch (const std::exception& e) {
        LOGE("nativeInitBackends failed: %s", e.what());
        jclass exCls = env->FindClass("java/lang/RuntimeException");
        env->ThrowNew(exCls, e.what());
    }
}

JNIEXPORT jstring JNICALL
Java_pl_reverb_npu_nativebridge_ReverbNative_nativeGetHardwareInfoJson(JNIEnv* env, jobject /*thiz*/) {
    std::string socModel = readSystemProp("ro.soc.model");
    std::string socManuf = readSystemProp("ro.soc.manufacturer");
    std::string board = readSystemProp("ro.board.platform");
    std::string deviceModel = readSystemProp("ro.product.model");
    const char* adspEnv = std::getenv("ADSP_LIBRARY_PATH");
    std::string adspPath = adspEnv ? adspEnv : "";

    auto gpu = queryVulkanGpu();

    // Check registered ExecuTorch backends
    std::vector<std::string> regBackends;
    size_t count = executorch::runtime::get_num_registered_backends();
    for (size_t i = 0; i < count; ++i) {
        auto res = executorch::runtime::get_backend_name(i);
        if (res.ok()) {
            regBackends.emplace_back(res.get());
        }
    }

    // Match Qualcomm SoC
    const auto& qnnTable = getQnnSocTable();
    auto qnnIt = qnnTable.find(socModel);
    int htpArch = 0;
    int vtcmMb = 0;
    bool isCutDownVtcm = false;
    std::string socMarketingName = socModel;
    bool skelPresent = false;

    if (qnnIt != qnnTable.end()) {
        htpArch = qnnIt->second.htpArch;
        vtcmMb = qnnIt->second.vtcmMb;
        isCutDownVtcm = qnnIt->second.isCutDownVtcm;
        socMarketingName = qnnIt->second.marketingName;

        if (!adspPath.empty()) {
            std::string firstDir = adspPath.substr(0, adspPath.find(';'));
            std::string skelFile = firstDir + "/libQnnHtpV" + std::to_string(htpArch) + "Skel.so";
            std::error_code ec;
            skelPresent = std::filesystem::exists(skelFile, ec);
        }
    } else if (socManuf.find("Mediatek") != std::string::npos ||
               socManuf.find("MediaTek") != std::string::npos ||
               socModel.rfind("MT", 0) == 0 ||
               board.rfind("mt", 0) == 0) {
        socMarketingName = "MediaTek Dimensity (" + (socModel.empty() ? board : socModel) + ")";
    }

    std::ostringstream oss;
    oss << "{"
        << "\"socModel\":\"" << jsonEscape(socModel) << "\","
        << "\"socManufacturer\":\"" << jsonEscape(socManuf) << "\","
        << "\"boardPlatform\":\"" << jsonEscape(board) << "\","
        << "\"deviceModel\":\"" << jsonEscape(deviceModel) << "\","
        << "\"socMarketingName\":\"" << jsonEscape(socMarketingName) << "\","
        << "\"htpArch\":" << htpArch << ","
        << "\"vtcmMb\":" << vtcmMb << ","
        << "\"isCutDownVtcm\":" << (isCutDownVtcm ? "true" : "false") << ","
        << "\"qnnSkelPresent\":" << (skelPresent ? "true" : "false") << ","
        << "\"vulkanAvailable\":" << (gpu.available ? "true" : "false") << ","
        << "\"vulkanGpuName\":\"" << jsonEscape(gpu.deviceName) << "\","
        << "\"vulkanApiVersion\":\"" << jsonEscape(gpu.apiVersion) << "\","
        << "\"registeredBackends\":[";
    for (size_t i = 0; i < regBackends.size(); ++i) {
        if (i > 0) oss << ",";
        oss << "\"" << jsonEscape(regBackends[i]) << "\"";
    }
    oss << "]}";

    std::string out = oss.str();
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT jstring JNICALL
Java_pl_reverb_npu_nativebridge_ReverbNative_nativeVerbalize(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jText,
    jstring jLang
) {
    const char* cText = env->GetStringUTFChars(jText, nullptr);
    const char* cLang = env->GetStringUTFChars(jLang, nullptr);
    std::string text(cText ? cText : "");
    std::string lang(cLang ? cLang : "pl");
    if (cText) env->ReleaseStringUTFChars(jText, cText);
    if (cLang) env->ReleaseStringUTFChars(jLang, cLang);

    try {
        auto& state = getState();
        std::lock_guard<std::mutex> lock(state.mutex);
        std::string normalized = state.getVerbalizer(lang).process(text);
        return env->NewStringUTF(normalized.c_str());
    } catch (const std::exception& e) {
        LOGE("nativeVerbalize failed: %s", e.what());
        return env->NewStringUTF(text.c_str());
    }
}

JNIEXPORT void JNICALL
Java_pl_reverb_npu_nativebridge_ReverbNative_nativeLoadTokenizer(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jTokenizerPath
) {
    const char* cPath = env->GetStringUTFChars(jTokenizerPath, nullptr);
    std::string path(cPath ? cPath : "");
    if (cPath) env->ReleaseStringUTFChars(jTokenizerPath, cPath);

    try {
        auto& state = getState();
        std::lock_guard<std::mutex> lock(state.mutex);
        auto tok = std::make_unique<tokenizers::HFTokenizer>();
        auto err = tok->load(path);
        if (err != tokenizers::Error::Ok) {
            throw std::runtime_error("Nie udało się załadować tokenizer.json z: " + path);
        }
        state.tokenizer = std::move(tok);
        LOGI("Loaded HFTokenizer from %s", path.c_str());
    } catch (const std::exception& e) {
        jclass exCls = env->FindClass("java/lang/RuntimeException");
        env->ThrowNew(exCls, e.what());
    }
}

JNIEXPORT jintArray JNICALL
Java_pl_reverb_npu_nativebridge_ReverbNative_nativeEncodePrompt(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jPrompt
) {
    const char* cPrompt = env->GetStringUTFChars(jPrompt, nullptr);
    std::string prompt(cPrompt ? cPrompt : "");
    if (cPrompt) env->ReleaseStringUTFChars(jPrompt, cPrompt);

    try {
        auto& state = getState();
        std::lock_guard<std::mutex> lock(state.mutex);
        if (!state.tokenizer) {
            throw std::runtime_error("Tokenizer nie został zainicjalizowany.");
        }
        auto res = state.tokenizer->encode(prompt, /*bos=*/0, /*eos=*/0);
        if (!res.ok()) {
            throw std::runtime_error("Błąd tokenizacji tekstu promptu.");
        }
        const auto& ids64 = res.get();
        std::vector<jint> ids32(ids64.size());
        for (size_t i = 0; i < ids64.size(); ++i) {
            ids32[i] = static_cast<jint>(ids64[i]);
        }
        jintArray arr = env->NewIntArray(static_cast<jsize>(ids32.size()));
        env->SetIntArrayRegion(arr, 0, static_cast<jsize>(ids32.size()), ids32.data());
        return arr;
    } catch (const std::exception& e) {
        jclass exCls = env->FindClass("java/lang/RuntimeException");
        env->ThrowNew(exCls, e.what());
        return nullptr;
    }
}

JNIEXPORT jstring JNICALL
Java_pl_reverb_npu_nativebridge_ReverbNative_nativeLoadPipeline(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jBackbonePath,
    jstring jDecoderPath,
    jstring jEncoderPath
) {
    const char* cBackbone = env->GetStringUTFChars(jBackbonePath, nullptr);
    const char* cDecoder = env->GetStringUTFChars(jDecoderPath, nullptr);
    const char* cEncoder = env->GetStringUTFChars(jEncoderPath, nullptr);
    std::string backbonePath(cBackbone ? cBackbone : "");
    std::string decoderPath(cDecoder ? cDecoder : "");
    std::string encoderPath(cEncoder ? cEncoder : "");
    if (cBackbone) env->ReleaseStringUTFChars(jBackbonePath, cBackbone);
    if (cDecoder) env->ReleaseStringUTFChars(jDecoderPath, cDecoder);
    if (cEncoder) env->ReleaseStringUTFChars(jEncoderPath, cEncoder);

    try {
        auto& state = getState();
        std::lock_guard<std::mutex> lock(state.mutex);

        // Release old modules first to free NPU VTCM / Vulkan VRAM
        state.codecEncoder.reset();
        state.codecDecoder.reset();
        state.backbone.reset();
        state.qnnBuckets.clear();

        auto t0 = std::chrono::steady_clock::now();

        auto backboneMod = std::make_unique<Module>(backbonePath, Module::LoadMode::Mmap);
        auto loadErr = backboneMod->load();
        if (loadErr != executorch::runtime::Error::Ok) {
            throw std::runtime_error("Nie udało się otworzyć modelu Backbone (" + backbonePath +
                                     "), kod błędu: " + std::to_string(static_cast<int>(loadErr)));
        }
        std::string bbBackend = verifyAcceleratorBackends(*backboneMod, "Backbone");

        // Eagerly load `prefill` to immediately verify NPU HTP / Vulkan hardware compatibility
        auto prefillLoadErr = backboneMod->load_method("prefill");
        if (prefillLoadErr != executorch::runtime::Error::Ok) {
            throw std::runtime_error(
                "Inicjalizacja metody 'prefill' na akceleratorze (" + bbBackend +
                ") nie powiodła się (kod ExecuTorch: " + std::to_string(static_cast<int>(prefillLoadErr)) +
                "). Na Snapdragon 8s Gen 3 (SM8635) standardowy plik v73.pte (8 MB VTCM) przekracza okrojoną pamięć 4 MB VTCM układu NPU — użyj Vulkan Compute lub pliku skompilowanego z --soc_model SM8635."
            );
        }

        auto methodNames = backboneMod->method_names().get();
        bool hasPolish = (methodNames.find("polish") != methodNames.end());

        if (hasPolish) {
            // Dynamic Vulkan backbone
            state.isQnnBucketed = false;
            state.maxPromptTokens = 512;
            state.maxReferenceFrames = 512;
            state.minTargetFrames = 10;
            state.maxTargetFrames = 1024;
        } else {
            // Static bucketed QNN Hexagon NPU backbone
            state.isQnnBucketed = true;
            auto prefillMeta = backboneMod->method_meta("prefill").get();
            auto in0 = prefillMeta.input_tensor_meta(0).get();
            state.qnnPrefix = static_cast<int>(in0.sizes()[0]);
            int half = state.qnnPrefix / 2;
            state.maxPromptTokens = half;
            state.maxReferenceFrames = half;

            for (const auto& mName : methodNames) {
                if (mName.rfind("step", 0) == 0) {
                    auto stepMeta = backboneMod->method_meta(mName).get();
                    auto stepIn0 = stepMeta.input_tensor_meta(0).get();
                    int frames = static_cast<int>(stepIn0.sizes()[1]);
                    state.qnnBuckets.push_back({mName, frames});
                }
            }
            std::sort(state.qnnBuckets.begin(), state.qnnBuckets.end(),
                      [](const QnnBucketInfo& a, const QnnBucketInfo& b) { return a.frames < b.frames; });
            if (state.qnnBuckets.empty()) {
                throw std::runtime_error("Model QNN nie zawiera metod 'step*'.");
            }
            state.minTargetFrames = 10;
            state.maxTargetFrames = state.qnnBuckets.back().frames;
        }

        auto decoderMod = std::make_unique<Module>(decoderPath, Module::LoadMode::Mmap);
        auto decErr = decoderMod->load();
        if (decErr != executorch::runtime::Error::Ok) {
            throw std::runtime_error("Nie udało się otworzyć modelu Codec Decoder (" + decoderPath + ")");
        }
        std::string decBackend = verifyAcceleratorBackends(*decoderMod, "CodecDecoder");
        auto decFwdErr = decoderMod->load_method("forward");
        if (decFwdErr != executorch::runtime::Error::Ok) {
            throw std::runtime_error("Błąd inicjalizacji Vulkan dla Codec Decoder (kod " +
                                     std::to_string(static_cast<int>(decFwdErr)) + ")");
        }

        state.backbone = std::move(backboneMod);
        state.codecDecoder = std::move(decoderMod);
        state.encoderPath = encoderPath;
        state.backboneBackendName = bbBackend;
        state.codecBackendName = decBackend;

        auto t1 = std::chrono::steady_clock::now();
        long loadMs = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();

        std::ostringstream oss;
        oss << "{"
            << "\"backboneBackend\":\"" << jsonEscape(bbBackend) << "\","
            << "\"codecBackend\":\"" << jsonEscape(decBackend) << "\","
            << "\"isQnnBucketed\":" << (state.isQnnBucketed ? "true" : "false") << ","
            << "\"maxPromptTokens\":" << state.maxPromptTokens << ","
            << "\"maxReferenceFrames\":" << state.maxReferenceFrames << ","
            << "\"maxTargetFrames\":" << state.maxTargetFrames << ","
            << "\"loadTimeMs\":" << loadMs
            << "}";
        return env->NewStringUTF(oss.str().c_str());
    } catch (const std::exception& e) {
        LOGE("nativeLoadPipeline error: %s", e.what());
        jclass exCls = env->FindClass("java/lang/RuntimeException");
        env->ThrowNew(exCls, e.what());
        return nullptr;
    }
}

JNIEXPORT jfloatArray JNICALL
Java_pl_reverb_npu_nativebridge_ReverbNative_nativeSynthesizeChunk(
    JNIEnv* env,
    jobject /*thiz*/,
    jintArray jPromptIds,
    jlongArray jRefCodes,
    jint targetFrames,
    jint steps,
    jfloat remaskRatio,
    jint seed
) {
    jsize promptLen = env->GetArrayLength(jPromptIds);
    jsize refTotalLen = env->GetArrayLength(jRefCodes);

    std::vector<jint> promptIds(promptLen);
    env->GetIntArrayRegion(jPromptIds, 0, promptLen, promptIds.data());

    std::vector<jlong> refCodes(refTotalLen);
    env->GetLongArrayRegion(jRefCodes, 0, refTotalLen, refCodes.data());

    try {
        auto& state = getState();
        std::lock_guard<std::mutex> lock(state.mutex);
        if (!state.backbone || !state.codecDecoder) {
            throw std::runtime_error("Modele akceleratora nie są załadowane.");
        }

        const int references = static_cast<int>(refTotalLen) / kCodebooks;
        if (references < 1 || references > state.maxReferenceFrames) {
            throw std::runtime_error("Długość głosu referencyjnego (" + std::to_string(references) +
                                     " ramek) przekracza limit modelu (" + std::to_string(state.maxReferenceFrames) + ").");
        }
        if (promptLen < 2 || promptLen > state.maxPromptTokens) {
            throw std::runtime_error("Długość promptu (" + std::to_string(promptLen) +
                                     " tokenów) przekracza limit modelu (" + std::to_string(state.maxPromptTokens) + ").");
        }

        const int frames = std::clamp(static_cast<int>(targetFrames), state.minTargetFrames, state.maxTargetFrames);
        std::vector<int64_t> tokens(kCodebooks * frames, kMaskCode);
        std::vector<float> passConfidence(2 * frames, 0.0f);
        std::vector<int64_t> passPrediction(2 * frames, 0);
        std::vector<float> passHeld(2 * frames, 0.0f);

        auto schedule = commitSchedule(steps);
        Mulberry32 rng(static_cast<uint32_t>(seed));

        auto tStart = std::chrono::steady_clock::now();
        long prefillMs = 0;
        long diffusionMs = 0;

        if (!state.isQnnBucketed) {
            // =========================================================================
            // 1A. VULKAN COMPUTE DYNAMIC BACKBONE (Adreno / Mali / Immortalis GPU)
            // =========================================================================
            auto t0 = std::chrono::steady_clock::now();
            std::vector<int64_t> ids64(promptLen);
            for (int i = 0; i < promptLen; ++i) ids64[i] = static_cast<int64_t>(promptIds[i]);
            std::vector<int64_t> ref64(refTotalLen);
            for (int i = 0; i < refTotalLen; ++i) ref64[i] = static_cast<int64_t>(refCodes[i]);

            auto tIds = from_blob(ids64.data(), {static_cast<SizesType>(promptLen)}, ScalarType::Long);
            auto tRef = from_blob(ref64.data(), {kCodebooks, static_cast<SizesType>(references)}, ScalarType::Long);

            auto prefillRes = state.backbone->execute("prefill", {tIds, tRef});
            if (!prefillRes.ok()) {
                throw std::runtime_error("Vulkan prefill nie powiódł się (kod " +
                                         std::to_string(static_cast<int>(prefillRes.error())) + ")");
            }
            const auto& outCacheTensor = prefillRes.get()[0].toTensor();
            const int prefixLen = promptLen + references;
            std::vector<uint16_t> kvCacheBuf(outCacheTensor.nbytes() / sizeof(uint16_t));
            std::memcpy(kvCacheBuf.data(), outCacheTensor.const_data_ptr(), outCacheTensor.nbytes());

            auto tCache = from_blob(
                kvCacheBuf.data(),
                {2, kCacheLayers, kCacheHeads, static_cast<SizesType>(prefixLen), kCacheHeadDim},
                ScalarType::Half
            );
            auto t1 = std::chrono::steady_clock::now();
            prefillMs = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();

            for (int step = 0; step < steps; ++step) {
                auto tTokens = from_blob(tokens.data(), {kCodebooks, static_cast<SizesType>(frames)}, ScalarType::Long);
                auto stepRes = state.backbone->execute("step", {tTokens, tCache});
                if (!stepRes.ok()) {
                    throw std::runtime_error("Vulkan step " + std::to_string(step) + " nie powiódł się.");
                }
                const auto& outs = stepRes.get();
                std::memcpy(passConfidence.data(), outs[0].toTensor().const_data_ptr(), passConfidence.size() * sizeof(float));
                std::memcpy(passPrediction.data(), outs[1].toTensor().const_data_ptr(), passPrediction.size() * sizeof(int64_t));
                std::memcpy(passHeld.data(), outs[2].toTensor().const_data_ptr(), passHeld.size() * sizeof(float));

                samplePass(tokens, frames, passConfidence, passPrediction, passHeld, step, schedule, remaskRatio, rng);
            }

            // Polish pass (codebooks 2-7)
            int64_t refFramesScalar = static_cast<int64_t>(references);
            auto tTokens = from_blob(tokens.data(), {kCodebooks, static_cast<SizesType>(frames)}, ScalarType::Long);
            auto tRefFrames = from_blob(&refFramesScalar, {1}, ScalarType::Long);
            auto polishRes = state.backbone->execute("polish", {tTokens, tRefFrames, tCache});
            if (!polishRes.ok()) {
                throw std::runtime_error("Vulkan polish nie powiódł się.");
            }
            const auto& fineTensor = polishRes.get()[0].toTensor();
            std::memcpy(tokens.data() + 2 * frames, fineTensor.const_data_ptr(), (kCodebooks - 2) * frames * sizeof(int64_t));

            auto t2 = std::chrono::steady_clock::now();
            diffusionMs = std::chrono::duration_cast<std::chrono::milliseconds>(t2 - t1).count();
        } else {
            // =========================================================================
            // 1B. QUALCOMM QNN HEXAGON NPU BUCKETED BACKBONE (Static Shapes)
            // =========================================================================
            auto t0 = std::chrono::steady_clock::now();
            const int prefix = state.qnnPrefix;
            const int half = prefix / 2;

            const QnnBucketInfo* bucket = nullptr;
            for (const auto& b : state.qnnBuckets) {
                if (b.frames >= frames) {
                    bucket = &b;
                    break;
                }
            }
            if (!bucket) bucket = &state.qnnBuckets.back();
            const int padded = bucket->frames;

            std::vector<int32_t> textBuf(prefix, 0);
            for (int i = 0; i < promptLen; ++i) textBuf[i] = static_cast<int32_t>(promptIds[i]);

            std::vector<int32_t> refBuf(kCodebooks * prefix, 0);
            for (int c = 0; c < kCodebooks; ++c) {
                for (int r = 0; r < references; ++r) {
                    refBuf[c * prefix + half + r] = static_cast<int32_t>(refCodes[c * references + r]);
                }
            }
            int32_t prefixLengths[2] = {static_cast<int32_t>(promptLen), static_cast<int32_t>(references)};

            auto tText = from_blob(textBuf.data(), {static_cast<SizesType>(prefix)}, ScalarType::Int, TensorShapeDynamism::STATIC);
            auto tRef = from_blob(refBuf.data(), {kCodebooks, static_cast<SizesType>(prefix)}, ScalarType::Int, TensorShapeDynamism::STATIC);
            auto tPrefLens = from_blob(prefixLengths, {2}, ScalarType::Int, TensorShapeDynamism::STATIC);

            auto prefillRes = state.backbone->execute("prefill", {tText, tRef, tPrefLens});
            if (!prefillRes.ok()) {
                throw std::runtime_error("QNN NPU prefill nie powiódł się (kod " +
                                         std::to_string(static_cast<int>(prefillRes.error())) + ")");
            }
            const auto& prefillOuts = prefillRes.get();
            const size_t numCachePieces = 2 * kCacheLayers;
            std::vector<std::vector<uint16_t>> cacheStorage(numCachePieces);
            std::vector<TensorPtr> cacheTensors;
            cacheTensors.reserve(numCachePieces);
            for (size_t i = 0; i < numCachePieces; ++i) {
                const auto& ct = prefillOuts[i].toTensor();
                cacheStorage[i].resize(ct.nbytes() / sizeof(uint16_t));
                std::memcpy(cacheStorage[i].data(), ct.const_data_ptr(), ct.nbytes());
                cacheTensors.push_back(from_blob(
                    cacheStorage[i].data(),
                    {kCacheHeads, static_cast<SizesType>(prefix), kCacheHeadDim},
                    ScalarType::Half,
                    TensorShapeDynamism::STATIC
                ));
            }
            auto t1 = std::chrono::steady_clock::now();
            prefillMs = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();

            std::vector<int32_t> padTokens(kCodebooks * padded, kCodes);
            std::vector<float> rawConf(2 * padded, 0.0f);
            std::vector<int32_t> rawPred(2 * padded, 0);
            std::vector<float> rawHeld(2 * padded, 0.0f);
            std::vector<int32_t> rawFine((kCodebooks - 2) * padded, 0);

            const size_t logitsElems = static_cast<size_t>(padded) * kLateCodebooks * kCodes;
            std::vector<uint16_t> logitsBuf0(logitsElems, 0);
            std::vector<uint16_t> logitsBuf1(logitsElems, 0);

            auto runQnnPass = [&](int lean, std::vector<uint16_t>& priorIn, std::vector<uint16_t>& logitsOut) {
                std::fill(padTokens.begin(), padTokens.end(), kCodes);
                for (int c = 0; c < kCodebooks; ++c) {
                    for (int f = 0; f < frames; ++f) {
                        padTokens[c * padded + f] = static_cast<int32_t>(tokens[c * frames + f]);
                    }
                }
                int32_t lengths[4] = {
                    static_cast<int32_t>(promptLen),
                    static_cast<int32_t>(references),
                    static_cast<int32_t>(frames),
                    static_cast<int32_t>(lean)
                };

                auto tPadTokens = from_blob(padTokens.data(), {kCodebooks, static_cast<SizesType>(padded)}, ScalarType::Int, TensorShapeDynamism::STATIC);
                auto tLengths = from_blob(lengths, {4}, ScalarType::Int, TensorShapeDynamism::STATIC);
                auto tPrior = from_blob(
                    priorIn.data(),
                    {static_cast<SizesType>(padded), kLateCodebooks, kCodes},
                    ScalarType::Half,
                    TensorShapeDynamism::STATIC
                );

                std::vector<EValue> stepInputs;
                stepInputs.reserve(3 + numCachePieces);
                stepInputs.emplace_back(tPadTokens);
                for (auto& ct : cacheTensors) stepInputs.emplace_back(ct);
                stepInputs.emplace_back(tLengths);
                stepInputs.emplace_back(tPrior);

                auto stepRes = state.backbone->execute(bucket->methodName, stepInputs);
                if (!stepRes.ok()) {
                    throw std::runtime_error("QNN NPU " + bucket->methodName + " nie powiódł się (kod " +
                                             std::to_string(static_cast<int>(stepRes.error())) +
                                             "). Możliwe przepełnienie 4 MB VTCM na SM8635.");
                }
                const auto& outs = stepRes.get();
                std::memcpy(rawConf.data(), outs[0].toTensor().const_data_ptr(), rawConf.size() * sizeof(float));
                std::memcpy(rawPred.data(), outs[1].toTensor().const_data_ptr(), rawPred.size() * sizeof(int32_t));
                std::memcpy(rawHeld.data(), outs[2].toTensor().const_data_ptr(), rawHeld.size() * sizeof(float));
                std::memcpy(rawFine.data(), outs[3].toTensor().const_data_ptr(), rawFine.size() * sizeof(int32_t));
                std::memcpy(logitsOut.data(), outs[4].toTensor().const_data_ptr(), logitsOut.size() * sizeof(uint16_t));
            };

            for (int step = 0; step < steps; ++step) {
                runQnnPass(0, logitsBuf0, logitsBuf1);
                for (int c = 0; c < 2; ++c) {
                    for (int f = 0; f < frames; ++f) {
                        passConfidence[c * frames + f] = rawConf[c * padded + f];
                        passPrediction[c * frames + f] = static_cast<int64_t>(rawPred[c * padded + f]);
                        passHeld[c * frames + f] = rawHeld[c * padded + f];
                    }
                }
                samplePass(tokens, frames, passConfidence, passPrediction, passHeld, step, schedule, remaskRatio, rng);
            }

            // Two-pass QNN polish over codebooks 2-3 then 4-7
            auto takeFine = [&](int fromCb, int toCb) {
                for (int c = fromCb; c < toCb; ++c) {
                    for (int f = 0; f < frames; ++f) {
                        tokens[(c + 2) * frames + f] = static_cast<int64_t>(rawFine[c * padded + f]);
                    }
                }
            };
            runQnnPass(references, logitsBuf1, logitsBuf0);
            takeFine(0, 2);
            runQnnPass(references, logitsBuf0, logitsBuf1);
            takeFine(2, kCodebooks - 2);

            auto t2 = std::chrono::steady_clock::now();
            diffusionMs = std::chrono::duration_cast<std::chrono::milliseconds>(t2 - t1).count();
        }

        // =========================================================================
        // 2. CODEC DECODER ON VULKAN COMPUTE GPU (codes [8, frames] -> PCM 24kHz)
        // =========================================================================
        auto tDec0 = std::chrono::steady_clock::now();
        auto tCodes = from_blob(tokens.data(), {kCodebooks, static_cast<SizesType>(frames)}, ScalarType::Long);
        auto decRes = state.codecDecoder->execute("forward", std::vector<EValue>{tCodes});
        if (!decRes.ok()) {
            throw std::runtime_error("Codec Decoder (Vulkan) nie powiódł się (kod " +
                                     std::to_string(static_cast<int>(decRes.error())) + ")");
        }
        const auto& audioTensor = decRes.get()[0].toTensor();
        const size_t numSamples = audioTensor.numel();
        std::vector<jfloat> pcm(numSamples);
        std::memcpy(pcm.data(), audioTensor.const_data_ptr(), numSamples * sizeof(float));

        auto tDec1 = std::chrono::steady_clock::now();
        long decodeMs = std::chrono::duration_cast<std::chrono::milliseconds>(tDec1 - tDec0).count();
        long totalMs = std::chrono::duration_cast<std::chrono::milliseconds>(tDec1 - tStart).count();
        double audioSec = static_cast<double>(numSamples) / static_cast<double>(kSampleRate);
        double rtfx = totalMs > 0 ? (audioSec / (static_cast<double>(totalMs) / 1000.0)) : 0.0;

        std::ostringstream perf;
        perf.precision(2);
        perf << std::fixed
             << "Backbone (" << state.backboneBackendName << "): prefill " << prefillMs
             << " ms + dyfuzja " << diffusionMs << " ms | Codec (" << state.codecBackendName
             << "): " << decodeMs << " ms | Razem: " << totalMs << " ms (" << rtfx << "x RT)";
        state.lastPerfSummary = perf.str();

        jfloatArray outArr = env->NewFloatArray(static_cast<jsize>(numSamples));
        env->SetFloatArrayRegion(outArr, 0, static_cast<jsize>(numSamples), pcm.data());
        return outArr;
    } catch (const std::exception& e) {
        LOGE("nativeSynthesizeChunk error: %s", e.what());
        jclass exCls = env->FindClass("java/lang/RuntimeException");
        env->ThrowNew(exCls, e.what());
        return nullptr;
    }
}

JNIEXPORT jlongArray JNICALL
Java_pl_reverb_npu_nativebridge_ReverbNative_nativeEncodeVoice(
    JNIEnv* env,
    jobject /*thiz*/,
    jfloatArray jAudio24k
) {
    jsize numSamples = env->GetArrayLength(jAudio24k);
    std::vector<float> audio(numSamples);
    env->GetFloatArrayRegion(jAudio24k, 0, numSamples, audio.data());

    try {
        auto& state = getState();
        std::lock_guard<std::mutex> lock(state.mutex);

        int frames = static_cast<int>(numSamples) / kFrameSamples;
        if (frames < 25 || frames > 500) {
            throw std::runtime_error("Próbka głosu do klonowania musi mieć od 1 do 20 sekund (otrzymano " +
                                     std::to_string(frames / 25.0) + " s).");
        }

        if (!state.codecEncoder) {
            if (state.encoderPath.empty()) {
                throw std::runtime_error("Brak ścieżki do modelu Codec Encoder (codec_encoder_vulkan_int8.pte).");
            }
            auto encMod = std::make_unique<Module>(state.encoderPath, Module::LoadMode::Mmap);
            auto loadErr = encMod->load();
            if (loadErr != executorch::runtime::Error::Ok) {
                throw std::runtime_error("Nie udało się załadować Codec Encoder z: " + state.encoderPath);
            }
            verifyAcceleratorBackends(*encMod, "CodecEncoder");
            auto fwdErr = encMod->load_method("forward");
            if (fwdErr != executorch::runtime::Error::Ok) {
                throw std::runtime_error("Błąd inicjalizacji Vulkan dla Codec Encoder (kod " +
                                         std::to_string(static_cast<int>(fwdErr)) + ")");
            }
            state.codecEncoder = std::move(encMod);
        }

        auto tAudio = from_blob(
            audio.data(),
            {static_cast<SizesType>(frames), kFrameSamples},
            ScalarType::Float
        );
        auto encRes = state.codecEncoder->execute("forward", std::vector<EValue>{tAudio});
        if (!encRes.ok()) {
            throw std::runtime_error("Klonowanie głosu na akceleratorze Vulkan nie powiodło się (kod " +
                                     std::to_string(static_cast<int>(encRes.error())) + ")");
        }
        const auto& codesTensor = encRes.get()[0].toTensor();
        const size_t totalCodes = codesTensor.numel();
        std::vector<jlong> outCodes(totalCodes);
        std::memcpy(outCodes.data(), codesTensor.const_data_ptr(), totalCodes * sizeof(int64_t));

        jlongArray outArr = env->NewLongArray(static_cast<jsize>(totalCodes));
        env->SetLongArrayRegion(outArr, 0, static_cast<jsize>(totalCodes), outCodes.data());
        return outArr;
    } catch (const std::exception& e) {
        LOGE("nativeEncodeVoice error: %s", e.what());
        jclass exCls = env->FindClass("java/lang/RuntimeException");
        env->ThrowNew(exCls, e.what());
        return nullptr;
    }
}

JNIEXPORT jstring JNICALL
Java_pl_reverb_npu_nativebridge_ReverbNative_nativeGetLastPerfSummary(JNIEnv* env, jobject /*thiz*/) {
    auto& state = getState();
    std::lock_guard<std::mutex> lock(state.mutex);
    return env->NewStringUTF(state.lastPerfSummary.c_str());
}

} // extern "C"
