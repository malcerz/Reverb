package pl.reverb.npu.nativebridge

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.File

object ReverbNative {
    private const val TAG = "ReverbNative"

    @Volatile
    private var initialized = false

    /**
     * Initializes ADSP_LIBRARY_PATH, preloads libexecutorch.so with RTLD_GLOBAL
     * BEFORE System.loadLibrary("executorch") so Android Bionic sets DF_1_GLOBAL,
     * and bridges VulkanBackend & QnnBackend into ExecuTorch's global registry.
     */
    @Synchronized
    fun ensureInitialized(context: Context) {
        if (initialized) return
        exposeQnnHexagonSkels(context)
        val libDir = context.applicationInfo.nativeLibraryDir.orEmpty()
        System.loadLibrary("fbjni")
        System.loadLibrary("reverb_preloader")
        nativePreloadGlobal(libDir)
        System.loadLibrary("executorch")
        System.loadLibrary("reverb_jni")
        nativeInitBackends(libDir)
        initialized = true
    }

    private fun exposeQnnHexagonSkels(context: Context) {
        val libDir = context.applicationInfo.nativeLibraryDir ?: return
        val skels = File(libDir).list()?.filter {
            it.startsWith("libQnnHtpV") && it.endsWith("Skel.so")
        }.orEmpty()

        if (skels.isNotEmpty()) {
            val defaultDspPaths = "/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp"
            val adspPath = "$libDir;$defaultDspPaths"
            try {
                Os.setenv("ADSP_LIBRARY_PATH", adspPath, true)
                Log.i(TAG, "Configured ADSP_LIBRARY_PATH=$adspPath (found skels: $skels)")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to set ADSP_LIBRARY_PATH: ${e.message}")
            }
        }
    }

    private external fun nativePreloadGlobal(nativeLibDir: String)
    private external fun nativeInitBackends(nativeLibDir: String)
    external fun nativeGetHardwareInfoJson(): String
    external fun nativeVerbalize(text: String, language: String): String
    external fun nativeLoadTokenizer(tokenizerPath: String)
    external fun nativeEncodePrompt(prompt: String): IntArray
    external fun nativeLoadPipeline(
        backbonePath: String,
        decoderPath: String,
        encoderPath: String
    ): String

    external fun nativeSynthesizeChunk(
        promptIds: IntArray,
        refCodes: LongArray,
        targetFrames: Int,
        steps: Int,
        remaskRatio: Float,
        seed: Int
    ): FloatArray

    external fun nativeEncodeVoice(audio24k: FloatArray): LongArray
    external fun nativeGetLastPerfSummary(): String
}
