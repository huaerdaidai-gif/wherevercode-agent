// WhereverCode Agent — Android
//
// 本地模型席 B：llama.cpp 运行时加载器。
//
// native 库 libwherevercode_llama.so（JNI 桥源码见
// android/app/src/main/cpp/llama_jni.cpp，链接 llama.cpp）打包进
// jniLibs 后，本加载器在服务启动时把启用模型的权重加载进内存
// 闲置（load 只建 model/context，不推理）；判断时才 generate；
// 关开关/服务销毁 close() 释放权重内存。
//
// 诚实边界：本分支不含预编译 .so（llama.cpp 源码与 NDK 打包归
// 集成席，见 README.md）。库缺失时 state=UNAVAILABLE、
// lastError 明说，判断一律等待，绝不假装模型已加载。
// 真机加载/推理 NOT_RUN。

package wherevercode.agent.core.localmodel

import java.io.File

enum class LlamaRuntimeState {
    IDLE, LOADING, LOADED, UNAVAILABLE, LOAD_FAILED,
}

interface LlamaRuntime {
    val state: LlamaRuntimeState
    val loadedModelName: String?
    val lastError: String?

    /** 加载权重进内存闲置，不推理。已加载同一文件直接返回 true。 */
    fun load(modelFile: File): Boolean

    /** 同步推理一小段；未加载/失败返回 null。调用方负责超时护栏。 */
    fun generate(prompt: String, maxTokens: Int = 128): String?

    /** 释放权重内存；可重复调用。 */
    fun close()
}

/** JNI 桥：符号与 cpp/llama_jni.cpp 一一对应。 */
object LlamaJni {
    external fun loadModel(path: String): Long
    external fun generate(handle: Long, prompt: String, maxTokens: Int): String?
    external fun freeModel(handle: Long)
}

class NativeLlamaRuntime(
    private val loadLibrary: (String) -> Unit = { System.loadLibrary(it) },
) : LlamaRuntime {

    @Volatile
    override var state: LlamaRuntimeState = LlamaRuntimeState.IDLE
        private set

    @Volatile
    override var loadedModelName: String? = null
        private set

    @Volatile
    override var lastError: String? = null
        private set

    private var handle: Long = 0L
    private var loadedPath: String? = null
    private var libraryMissing: Boolean = false

    @Synchronized
    override fun load(modelFile: File): Boolean {
        if (state == LlamaRuntimeState.LOADED &&
            loadedPath == modelFile.absolutePath
        ) {
            return true
        }
        closeLocked()
        if (GgufHeader.parse(modelFile) == null) {
            state = LlamaRuntimeState.LOAD_FAILED
            lastError = "gguf_header_invalid: ${modelFile.name}"
            return false
        }
        if (libraryMissing) {
            state = LlamaRuntimeState.UNAVAILABLE
            lastError = "native_library_missing: lib$LIBRARY_NAME.so 未打包"
            return false
        }
        state = LlamaRuntimeState.LOADING
        try {
            loadLibrary(LIBRARY_NAME)
        } catch (e: UnsatisfiedLinkError) {
            libraryMissing = true
            state = LlamaRuntimeState.UNAVAILABLE
            lastError = "native_library_missing: lib$LIBRARY_NAME.so 未打包"
            return false
        } catch (e: SecurityException) {
            state = LlamaRuntimeState.UNAVAILABLE
            lastError = "native_library_blocked: ${e.message}"
            return false
        }
        val h = try {
            LlamaJni.loadModel(modelFile.absolutePath)
        } catch (e: UnsatisfiedLinkError) {
            libraryMissing = true
            state = LlamaRuntimeState.UNAVAILABLE
            lastError = "native_library_missing: JNI 符号缺失"
            return false
        } catch (e: Throwable) {
            state = LlamaRuntimeState.LOAD_FAILED
            lastError = "llama_load_failed: ${e.message}"
            return false
        }
        if (h == 0L) {
            state = LlamaRuntimeState.LOAD_FAILED
            lastError = "llama_load_failed: ${modelFile.name}"
            return false
        }
        handle = h
        loadedPath = modelFile.absolutePath
        loadedModelName = modelFile.name
        lastError = null
        state = LlamaRuntimeState.LOADED
        return true
    }

    @Synchronized
    override fun generate(prompt: String, maxTokens: Int): String? {
        if (state != LlamaRuntimeState.LOADED || handle == 0L) return null
        return try {
            LlamaJni.generate(handle, prompt, maxTokens)
        } catch (e: Throwable) {
            lastError = "llama_generate_failed: ${e.message}"
            null
        }
    }

    @Synchronized
    override fun close() = closeLocked()

    private fun closeLocked() {
        if (handle != 0L) {
            runCatching { LlamaJni.freeModel(handle) }
            handle = 0L
        }
        loadedPath = null
        loadedModelName = null
        if (state == LlamaRuntimeState.LOADED ||
            state == LlamaRuntimeState.LOADING
        ) {
            state = LlamaRuntimeState.IDLE
        }
    }

    companion object {
        const val LIBRARY_NAME: String = "wherevercode_llama"
    }
}
