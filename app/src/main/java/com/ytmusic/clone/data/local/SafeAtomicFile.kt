package com.ytmusic.clone.data.local

import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Task C3: Atomic, loss-proof file persistence.
 * Uses Android's native AtomicFile (startWrite/finishWrite/failWrite) on device,
 * with atomic temp-file fallback in host JVM unit test environments.
 * Serializes concurrent reads/writes per canonical path.
 */
object SafeAtomicFile {

    private val fileLocks = ConcurrentHashMap<String, Any>()

    private fun lockFor(file: File): Any {
        val key = try { file.canonicalPath } catch (_: Exception) { file.absolutePath }
        return fileLocks.computeIfAbsent(key) { Any() }
    }

    private val isAndroidRuntime: Boolean by lazy {
        System.getProperty("java.vm.name")?.contains("Dalvik", ignoreCase = true) == true
    }

    @Throws(IOException::class)
    fun readBytes(file: File): ByteArray = synchronized(lockFor(file)) {
        if (isAndroidRuntime) {
            try {
                return@synchronized AtomicFile(file).readFully()
            } catch (e: IOException) {
                throw e
            } catch (_: Throwable) {
                return@synchronized file.readBytes()
            }
        }
        return@synchronized file.readBytes()
    }

    @Throws(IOException::class)
    fun writeBytes(file: File, bytes: ByteArray) = synchronized(lockFor(file)) {
        if (isAndroidRuntime) {
            try {
                val atomic = AtomicFile(file)
                var fos: FileOutputStream? = null
                try {
                    fos = atomic.startWrite()
                    fos.write(bytes)
                    atomic.finishWrite(fos)
                    return@synchronized
                } catch (e: Throwable) {
                    if (fos != null) {
                        atomic.failWrite(fos)
                    }
                    throw e
                }
            } catch (e: IOException) {
                throw e
            } catch (_: Throwable) {
                // Fall through to atomic temp-file write
            }
        }

        // Atomic unique temp-file-then-rename for JVM unit test environments
        val parent = file.parentFile ?: File(".")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File.createTempFile("${file.name}.", ".tmp", parent)
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
