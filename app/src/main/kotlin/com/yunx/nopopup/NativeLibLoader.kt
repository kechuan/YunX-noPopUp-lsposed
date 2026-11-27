package com.yunx.nopopup

import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File
import java.util.zip.ZipFile

/**
 * 在不同版本的 LSPosed / JingMatrix / LSPatch 环境中安全加载模块内嵌的 libdexkit.so。
 * 仅当缓存未命中（首次启动或 YunX 升级版本）时才会被调用。
 */
object NativeLibLoader {
    @Volatile
    private var loaded = false

    @Synchronized
    fun ensureDexKitLoaded(context: Context, modulePath: String?, log: (String) -> Unit) {
        if (loaded) return

        // 1. 优先尝试标准加载（现代 LSPosed 会将模块 native 目录加入模块 ClassLoader）
        runCatching {
            System.loadLibrary("dexkit")
            loaded = true
            log("Loaded libdexkit.so via System.loadLibrary")
            return
        }

        if (modulePath.isNullOrBlank()) {
            throw UnsatisfiedLinkError("modulePath is empty and System.loadLibrary(\"dexkit\") failed")
        }

        val candidateAbis = candidateAbis()

        // 2. Android 6+ linker 支持直接从 APK 内的未压缩条目 dlopen（配合 useLegacyPackaging = false）
        for (abi in candidateAbis) {
            val directPath = "$modulePath!/lib/$abi/libdexkit.so"
            val ok = runCatching {
                System.load(directPath)
                true
            }.getOrDefault(false)
            if (ok) {
                loaded = true
                log("Loaded libdexkit.so directly from APK ($abi)")
                return
            }
        }

        // 3. 最终兜底：从模块 APK 解压对应 ABI 的 .so 到目标应用 codeCacheDir 后加载
        ZipFile(modulePath).use { zip ->
            for (abi in candidateAbis) {
                val entryName = "lib/$abi/libdexkit.so"
                val entry = zip.getEntry(entryName) ?: continue
                val outDir = File(context.codeCacheDir, "yunx_nopopup_native/$abi")
                if (!outDir.exists()) outDir.mkdirs()
                val outFile = File(outDir, "libdexkit.so")
                if (!outFile.isFile || outFile.length() != entry.size) {
                    val tmpFile = File(outDir, "libdexkit.so.tmp")
                    zip.getInputStream(entry).use { input ->
                        tmpFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    tmpFile.setReadable(true, true)
                    tmpFile.setExecutable(true, true)
                    if (!tmpFile.renameTo(outFile)) {
                        tmpFile.copyTo(outFile, overwrite = true)
                        tmpFile.delete()
                    }
                }
                System.load(outFile.absolutePath)
                loaded = true
                log("Loaded libdexkit.so from extracted cache ($abi)")
                return
            }
        }

        throw UnsatisfiedLinkError("Unable to locate libdexkit.so for ABIs=${candidateAbis.joinToString()}")
    }

    private fun candidateAbis(): List<String> {
        val is64Bit = Process.is64Bit()
        val abis = if (is64Bit) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        val list = abis.toMutableList()
        if (list.isEmpty()) {
            list.add(if (is64Bit) "arm64-v8a" else "armeabi-v7a")
        }
        return list
    }
}
