package dev.edgekeys

import android.content.Context
import android.os.Build
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * Owns the root side of the pipeline: su availability, helper binary
 * resolution/install, and the helper process lifecycle.
 *
 * Helper resolution order:
 *  1. nativeLibraryDir/libedgekeys_helper.so - the CMake executable is
 *     packaged as lib*.so and extracted there with the exec bit intact
 *     (packaging.jniLibs.useLegacyPackaging = true);
 *  2. extracted from the installed APK (lib/<abi>/libedgekeys_helper.so) into
 *     the app's private dir - we never exec it from app storage ourselves;
 *     the exec is done by Magisk su (root), which is unaffected by the
 *     targetSdk 29+ W^X restriction.
 *
 * The installed copy lives at /data/adb/edgekeys/helper (README documents
 * this). su is invoked only for setup + helper session - never per keystroke.
 */
object RootManager {

    private const val TAG = "root"

    const val HELPER_LIB_NAME = "libedgekeys_helper.so"
    const val INSTALL_DIR = "/data/adb/edgekeys"
    const val INSTALL_PATH = "$INSTALL_DIR/helper"

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var helperProcess: Process? = null

    @Volatile
    var isHelperRunning: Boolean = false
        private set

    /** `su -c id` must report uid 0. 6 s timeout covers a Magisk grant dialog. */
    fun checkRoot(): Boolean {
        val p = try {
            Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
        } catch (e: IOException) {
            lastError = "su binary not found (${e.message})"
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
            if (!finished) {
                p.destroy()
                lastError = "su timed out (grant dialog pending or denied?)"
                return false
            }
            reader.join(1000)
            val text = out.toString().trim()
            if (text.contains("uid=0")) {
                StatusBus.info(TAG, "su available (uid 0)")
                true
            } else {
                lastError = "su responded: $text"
                false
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

    /** Locate (or extract) the helper binary. Returns null with lastError set. */
    fun resolveHelperSource(context: Context): File? {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        if (nativeDir != null) {
            val f = File(nativeDir, HELPER_LIB_NAME)
            if (f.exists() && f.length() > 0) return f
        }
        try {
            ZipFile(context.applicationInfo.sourceDir).use { zip ->
                for (abi in Build.SUPPORTED_ABIS) {
                    val entry = zip.getEntry("lib/$abi/$HELPER_LIB_NAME") ?: continue
                    val out = File(context.getDir("bin", Context.MODE_PRIVATE), HELPER_LIB_NAME)
                    zip.getInputStream(entry).use { input ->
                        out.outputStream().use { output -> input.copyTo(output) }
                    }
                    out.setReadable(true)
                    out.setWritable(true)
                    out.setExecutable(true)
                    StatusBus.info(TAG, "helper extracted from APK to ${out.absolutePath}")
                    return out
                }
            }
        } catch (e: Exception) {
            lastError = "APK helper extraction failed: ${e.message}"
        }
        if (lastError == null) {
            lastError = "helper binary $HELPER_LIB_NAME not found (neither nativeLibraryDir nor APK)"
        }
        return null
    }

    /** Copy the helper to /data/adb/edgekeys/helper via su and make it executable. */
    fun installHelper(context: Context): Boolean {
        val src = resolveHelperSource(context)
        if (src == null) {
            if (lastError == null) lastError = "helper binary missing"
            return false
        }
        val ok = runSu("mkdir -p $INSTALL_DIR && cat ${shellQuote(src.absolutePath)} > $INSTALL_PATH && chmod 755 $INSTALL_PATH")
        if (ok) {
            StatusBus.info(TAG, "helper installed to $INSTALL_PATH")
        }
        return ok
    }

    /**
     * Spawn the persistent helper: `su -c "exec /data/adb/edgekeys/helper"`.
     * The `exec` makes the su shell replace itself with the helper, so
     * killing the Process kills the helper (and the helper's PR_SET_PDEATHSIG
     * releases all keys when that happens). Stdout/stderr are drained so the
     * helper never blocks on a full pipe; FATAL lines surface in StatusBus.
     */
    fun startHelper(): Boolean {
        if (isHelperRunning) return true
        val p = try {
            Runtime.getRuntime().exec(arrayOf("su", "-c", "exec $INSTALL_PATH"))
        } catch (e: IOException) {
            lastError = "failed to launch su for helper: ${e.message}"
            return false
        }
        helperProcess = p
        val stdout = Thread {
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (line.startsWith("FATAL") || line.startsWith("ERROR")) {
                        StatusBus.error(TAG, line)
                    } else {
                        StatusBus.info(TAG, "helper: $line")
                    }
                }
            } catch (_: IOException) {
            }
        }
        val stderr = Thread {
            try {
                p.errorStream.bufferedReader().forEachLine { line ->
                    StatusBus.warn(TAG, "helper: $line")
                }
            } catch (_: IOException) {
            }
        }
        stdout.isDaemon = true
        stderr.isDaemon = true
        stdout.start()
        stderr.start()
        isHelperRunning = true
        StatusBus.info(TAG, "helper process launched")
        return true
    }

    /** Kill the helper process handle (clean EXIT is sent by the backend first). */
    fun stopHelper() {
        val p = helperProcess
        helperProcess = null
        isHelperRunning = false
        if (p != null) {
            try {
                p.destroy()
            } catch (_: Exception) {
            }
        }
    }

    fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun runSu(command: String): Boolean {
        val p = try {
            Runtime.getRuntime().exec(arrayOf("su", "-c", command))
        } catch (e: IOException) {
            lastError = "su failed: ${e.message}"
            return false
        }
        return try {
            val err = StringBuilder()
            val reader = Thread {
                try {
                    p.errorStream.bufferedReader().forEachLine { err.appendLine(it) }
                } catch (_: IOException) {
                }
            }
            reader.isDaemon = true
            reader.start()
            val finished = p.waitFor(10, TimeUnit.SECONDS)
            if (!finished) {
                p.destroy()
                lastError = "su timed out running: $command"
                return false
            }
            reader.join(1000)
            if (p.exitValue() == 0) {
                true
            } else {
                lastError = "su command failed (exit ${p.exitValue()}): ${err.toString().trim()}"
                false
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            p.destroy()
            lastError = "su command interrupted"
            false
        } catch (e: Exception) {
            lastError = "su command error: ${e.message}"
            false
        }
    }
}
