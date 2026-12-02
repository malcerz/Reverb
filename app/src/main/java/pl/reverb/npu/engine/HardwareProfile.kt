package pl.reverb.npu.engine

import org.json.JSONObject

enum class AcceleratorMode(val titlePl: String, val subtitlePl: String) {
    VULKAN_COMPUTE(
        titlePl = "Vulkan Compute (GPU INT4)",
        subtitlePl = "Rekomendowany dla Snapdragon 8s Gen 3 (Adreno 735) oraz MediaTek Dimensity (Mali/Immortalis) — 0% CPU"
    ),
    QNN_HEXAGON_NPU(
        titlePl = "Qualcomm QNN (Hexagon NPU INT4 + Vulkan Codec)",
        subtitlePl = "Natywne NPU Hexagon HTP (automatyczny profil 4 MB VTCM dla 8s Gen 3 SM8635 oraz 8 MB VTCM dla 8 Gen 1/2/3/Elite)"
    )
}

data class HardwareInfo(
    val socModel: String,
    val socManufacturer: String,
    val boardPlatform: String,
    val deviceModel: String,
    val socMarketingName: String,
    val htpArch: Int,
    val vtcmMb: Int,
    val isCutDownVtcm: Boolean,
    val qnnSkelPresent: Boolean,
    val vulkanAvailable: Boolean,
    val vulkanGpuName: String,
    val vulkanApiVersion: String,
    val registeredBackends: List<String>
) {
    val isSnapdragon8sGen3Or7PlusGen3: Boolean
        get() = socModel == "SM8635" || socModel == "SM7675"

    val isMediaTek: Boolean
        get() = socManufacturer.contains("mediatek", ignoreCase = true) ||
            socModel.startsWith("MT", ignoreCase = true) ||
            boardPlatform.startsWith("mt", ignoreCase = true)

    val supportsFull8MbQnnOutOfBox: Boolean
        get() = htpArch in listOf(69, 73, 75, 79, 81) && !isCutDownVtcm && qnnSkelPresent

    val canAttemptQnn: Boolean
        get() = htpArch in listOf(69, 73, 75, 79, 81) && qnnSkelPresent &&
            registeredBackends.any { it.contains("Qnn", ignoreCase = true) }

    val recommendedMode: AcceleratorMode
        get() = if (supportsFull8MbQnnOutOfBox) {
            AcceleratorMode.QNN_HEXAGON_NPU
        } else {
            AcceleratorMode.VULKAN_COMPUTE
        }

    companion object {
        fun fromJson(jsonStr: String): HardwareInfo {
            val obj = JSONObject(jsonStr)
            val backendsArr = obj.optJSONArray("registeredBackends")
            val backends = buildList {
                if (backendsArr != null) {
                    for (i in 0 until backendsArr.length()) {
                        add(backendsArr.getString(i))
                    }
                }
            }
            return HardwareInfo(
                socModel = obj.optString("socModel"),
                socManufacturer = obj.optString("socManufacturer"),
                boardPlatform = obj.optString("boardPlatform"),
                deviceModel = obj.optString("deviceModel"),
                socMarketingName = obj.optString("socMarketingName"),
                htpArch = obj.optInt("htpArch", 0),
                vtcmMb = obj.optInt("vtcmMb", 0),
                isCutDownVtcm = obj.optBoolean("isCutDownVtcm", false),
                qnnSkelPresent = obj.optBoolean("qnnSkelPresent", false),
                vulkanAvailable = obj.optBoolean("vulkanAvailable", false),
                vulkanGpuName = obj.optString("vulkanGpuName"),
                vulkanApiVersion = obj.optString("vulkanApiVersion"),
                registeredBackends = backends
            )
        }
    }
}
