package dev.edgekeys

import android.content.Context
import android.os.Build
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * Root plumbing: su probing, helper staging and diagnostics.
 *
 * The helper binary ships inside the APK as lib/<abi>/libedgekeys_helper.so
 * (CMake names the executable with a lib prefix/.so suffix so AGP packages
 * it; a no-op bootstrap shared library forces the executable target to
 * compile). At runtime it is copied to /data/adb/edgekeys/helper
 * (root-owned, exec-friendly even under SELinux enforcing) and launched
 * through Magisk su with `exec ... --stdio` by [RootUinputBackend].
 */
object RootManager {

    private const val TAG = "root"

    const val HELPER_NAME = "libedgekeys_helper.so"
    const val INSTALL_DIR = "/data/adb/edgekeys"
    const val INSTALL_PATH = "$INSTALL_DIR/helper"

    private val helperLog = ArrayDeque<String>()

    @Volatile
    var lastHelperLog: String = ""
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** Blocking su probe (~100-500 ms on granted devices). Call off the UI thread. */
    fun hasRoot(): Boolean {
        val p = try {
            ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
        } catch (e: IOException) {
            lastError = "no su binary found (${e.message})"
            return false
        }
        return try {
            val out = StringBuilder()
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader().forEachLine { out.appendLine(it) }
                } catch (_: IOException) {
                }
            }
            reader.isDaemon = true
            reader.start()
            val finished = p.waitFor(6, TimeUnit.SECONDS)
            p.destroy()
            if (!finished) {
                lastError = "su timed out (grant dialog pending or dismissed?)"
                false
            } else {
                out.toString().contains("uid=0")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            p.destroy()
            lastError = "root check interrupted"
            false
        } catch (e: Exception) {
            lastError = "root check failed: ${e.message}"
            false
        }
    }

    /**
     * Locates the helper binary: prefers the package-manager-extracted copy
     * in nativeLibraryDir, falls back to reading it out of the APK.
     */
    fun helperSource(context: Context): File? {
        context.applicationInfo.nativeLibraryDir?.let { dir ->
            val f = File(dir, HELPER_NAME)
            if (f.exists() && f.length() > 0L) return f
        }
        return try {
            val out = File(context.filesDir, "bin/$HELPER_NAME")
            out.parentFile?.mkdirs()
            val source = context.applicationInfo.sourceDir
                ?: throw IllegalStateException("application sourceDir unavailable")
            ZipFile(File(source)).use { zip ->
                val entry = Build.SUPPORTED_ABIS.firstNotNullOfOrNull { abi ->
                    zip.getEntry("lib/$abi/$HELPER_NAME")
                } ?: throw IllegalStateException("helper entry missing from APK")
                zip.getInputStream(entry).use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                }
            }
            out
        } catch (e: Exception) {
            lastError = "helper staging failed: ${e.message}"
            null
        }
    }

    /**
     * Copies the helper to /data/adb/edgekeys/helper (root-owned,
     * exec-friendly even under SELinux enforcing). Returns the installed
     * path, or null when su refused; lastError carries the reason.
     */
    fun installHelper(context: Context): String? {
        val src = helperSource(context)
        if (src == null) {
            if (lastError == null) lastError = "helper binary missing from the APK"
            return null
        }
        // rm first: writing over a running binary fails with ETXTBSY.
        val cmd = "mkdir -p $INSTALL_DIR && rm -f $INSTALL_PATH && " +
            "cat ${shellQuote(src.absolutePath)} > $INSTALL_PATH && chmod 700 $INSTALL_PATH"
        val ok = runSu(cmd)
        if (ok) {
            StatusBus.info(TAG, "helper installed to $INSTALL_PATH")
            return INSTALL_PATH
        }
        if (lastError == null) lastError = "su refused the install command"
        return null
    }

    fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun runSu(command: String, timeoutMs: Long = 8000L): Boolean {
        val p = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (e: IOException) {
            lastError = "su failed: ${e.message}"
            return false
        }
        return try {
            val t = Thread {
                try { p.inputStream.bufferedReader().readText() } catch (_: IOException) {}
            }
            t.isDaemon = true
            t.start()
            val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            p.destroy()
            finished
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            p.destroy()
            lastError = "su command interrupted"
            false
        } catch (e: Exception) {
            lastError = "su command failed: ${e.message}"
            false
        }
    }

    /** Called from the helper stderr drain thread (off the UI thread). */
    fun noteHelperOutput(line: String) {
        synchronized(helperLog) {
            helperLog.addLast(line)
            while (helperLog.size > 12) helperLog.removeFirst()
            lastHelperLog = helperLog.joinToString("\n")
        }
    }
}
