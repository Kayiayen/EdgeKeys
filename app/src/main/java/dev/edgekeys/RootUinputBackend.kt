package dev.edgekeys

import android.content.Context
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * [InputBackend] implementation that drives the root helper over its stdio
 * streams (the transport used by the app - no extra SELinux policy surface).
 *
 * The helper is spawned through `su -c "exec /data/adb/edgekeys/helper
 * --stdio"`; the v1 line protocol documented in README.md then flows over
 * the su process's stdin/stdout pipes.
 *
 * Lifecycle safety (spec section 13):
 *  - the helper sets PR_SET_PDEATHSIG and releases every held key when its
 *    client disconnects, on SIGTERM/SIGINT/SIGHUP, or on stdin EOF - so an
 *    app crash can never leave a key stuck;
 *  - graceful stop sends EXIT (helper releases all keys + destroys device);
 *  - if the link breaks mid-session we surface a hard error immediately and
 *    let the service hide the (now dead) buttons instead of silently
 *    pretending everything still works.
 *
 * All protocol writes run on a single worker thread so KEYDOWN/KEYUP
 * ordering is preserved; the reader thread owns all reads. A watchdog
 * PINGs the helper every 5 s and forces a link-loss when it stops
 * answering.
 */
class RootUinputBackend(private val context: Context) : InputBackend {

    companion object {
        private const val TAG = "backend"
        private const val HANDSHAKE_TIMEOUT_MS = 8000L
        private const val WATCHDOG_INTERVAL_MS = 5000L
        private const val WATCHDOG_STALE_MS = 15_000L
    }

    override val name: String = "root-uinput"

    @Volatile
    private var ready = false
    override val isReady: Boolean get() = ready

    private val running = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val pendingReplies = AtomicInteger(0)
    private val lastReplyMs = AtomicLong(0)

    private var listener: InputBackend.Listener? = null
    private var suProc: Process? = null

    @Volatile private var reader: BufferedReader? = null
    @Volatile private var writer: BufferedWriter? = null
    private var readerThread: Thread? = null
    private var watchdogThread: Thread? = null
    private val writeLock = Any()

    private val io: ExecutorService =
        Executors.newSingleThreadExecutor { r -> Thread(r, "edgekeys-io") }

    @Synchronized
    override fun start(listener: InputBackend.Listener): Boolean {
        this.listener = listener
        if (ready) return true
        running.set(true)
        stopping.set(false)
        StatusBus.info(TAG, "starting root-uinput backend (stdio transport)...")

        // Fast path: a helper from a previous session may still be alive.
        if (spawnAndHandshake()) return true

        if (stopping.get()) return false

        // Fresh install + spawn.
        if (!RootManager.hasRoot()) {
            StatusBus.error(TAG, RootManager.lastError ?: "root (su) is not available")
            running.set(false)
            return false
        }
        if (RootManager.installHelper(context) == null) {
            StatusBus.error(TAG, RootManager.lastError ?: "could not stage the helper binary")
            running.set(false)
            return false
        }
        if (spawnAndHandshake()) return true

        StatusBus.error(TAG, RootManager.lastError ?: "helper handshake failed")
        running.set(false)
        return false
    }

    private fun spawnAndHandshake(): Boolean {
        val installed = RootManager.installHelper(context)
        if (installed == null) {
            StatusBus.error(TAG, RootManager.lastError ?: "could not stage the helper binary")
            return false
        }
        StatusBus.info(TAG, "launching root helper (--stdio)...")
        val p = try {
            ProcessBuilder("su", "-c", "exec ${RootManager.shellQuote(installed)} --stdio")
                .redirectErrorStream(false)
                .start()
        } catch (e: IOException) {
            StatusBus.error(TAG, "su failed: ${e.message}")
            return false
        }
        suProc = p

        // Drain stderr (diagnostics + FATAL lines) so pipes never fill.
        Thread {
            try {
                p.errorStream.bufferedReader().forEachLine { RootManager.noteHelperOutput(it) }
            } catch (_: IOException) {
            }
        }.start()

        synchronized(writeLock) {
            writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.US_ASCII))
            reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.US_ASCII))
        }

        // Watchdog: if the handshake stalls (dismissed grant dialog, dead
        // helper), destroy the process so the blocking reads unblock. Only
        // this attempt's own process is targeted, so a stale watchdog from a
        // previous failed spawn can never kill a fresh handshake in progress.
        lastReplyMs.set(System.currentTimeMillis())
        val wd = Thread {
            try {
                Thread.sleep(HANDSHAKE_TIMEOUT_MS)
            } catch (_: InterruptedException) {
            }
            if (!ready && suProc === p) {
                try { p.destroy() } catch (_: Exception) {}
            }
        }
        wd.isDaemon = true
        wd.start()

        // Handshake 1: the helper greets with "READY edgekeys-helper v1".
        val greeting = readLineSync()
        if (greeting == null || !greeting.startsWith("READY")) {
            StatusBus.error(TAG, "helper greeting failed (${greeting ?: "no response"})")
            cleanupAfterSpawn(p)
            return false
        }

        // Handshake 2: STATUS probe - "READY uinput ok" or "NODEVICE".
        writeRaw("STATUS")
        val status = readLineSync() ?: ""
        if (!status.startsWith("READY")) {
            StatusBus.error(TAG, "virtual keyboard unavailable on this kernel ($status)")
            cleanupAfterSpawn(p)
            return false
        }

        pendingReplies.set(0)
        ready = true
        // Mark the session as started: stop() guards on this flag, so without
        // it the graceful EXIT would never be sent and the helper (holding
        // the virtual device) would outlive the overlay session.
        started.set(true)
        lastReplyMs.set(System.currentTimeMillis())
        startReader(p)
        startWatchdog()
        StatusBus.info(TAG, "virtual keyboard ready ($status)")
        return true
    }

    private fun startReader(p: Process) {
        val br = reader ?: return
        val r = Runnable {
            var lost: String? = null
            try {
                while (ready && !stopping.get()) {
                    val line = br.readLine()
                    if (line == null) {
                        lost = "helper stream closed"
                        break
                    }
                    val t = line.trim()
                    when {
                        t.isEmpty() -> {}
                        t == "BYE" -> lost = "helper exited (BYE)"
                        t.startsWith("ERR") -> StatusBus.warn(TAG, "helper: $t")
                        t.startsWith("NODEVICE") ->
                            StatusBus.error(TAG, "helper reports no uinput device")
                        t.startsWith("OK") || t == "PONG" || t.startsWith("READY") ->
                            lastReplyMs.set(System.currentTimeMillis())
                        else -> RootManager.noteHelperOutput(t)
                    }
                }
            } catch (_: IOException) {
                // expected when the link is torn down during stop()
            }
            if (lost != null && !stopping.get() && ready) {
                ready = false
                onLinkLost(lost)
            }
        }
        readerThread = Thread(r, "edgekeys-reader").apply {
            isDaemon = true
            start()
        }
    }

    private fun startWatchdog() {
        val r = Runnable {
            while (ready && !stopping.get()) {
                try {
                    Thread.sleep(WATCHDOG_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (!ready || stopping.get()) break
                if (!sendCommand("PING")) break
                if (System.currentTimeMillis() - lastReplyMs.get() > WATCHDOG_STALE_MS) {
                    ready = false
                    onLinkLost("helper stopped answering PING")
                    break
                }
            }
        }
        watchdogThread = Thread(r, "edgekeys-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    private fun onLinkLost(reason: String) {
        // The helper releases all held keys when its client disappears (its
        // own stuck-key safety), so local state can simply be dropped.
        cleanupAfterSpawn(suProc ?: return)
        listener?.let { l -> runCatching { l.onBackendDied(reason) } }
    }

    // ------------------------------------------------------------------
    // Protocol
    // ------------------------------------------------------------------

    private fun sendCommand(line: String): Boolean {
        val w = writer ?: return false
        return try {
            synchronized(writeLock) {
                pendingReplies.incrementAndGet()
                w.write(line)
                w.write("\n")
                w.flush()
            }
            true
        } catch (e: IOException) {
            pendingReplies.decrementAndGet()
            false
        }
    }

    /** Used during the handshake, before the reply-counting reader starts. */
    private fun writeRaw(line: String): Boolean {
        val w = writer ?: return false
        return try {
            synchronized(writeLock) {
                w.write(line)
                w.write("\n")
                w.flush()
            }
            true
        } catch (e: IOException) {
            false
        }
    }

    /** Blocking read used only during the handshake (before startReader). */
    private fun readLineSync(): String? {
        val r = reader ?: return null
        return try {
            synchronized(writeLock) { r.readLine() }
        } catch (e: IOException) {
            null
        }
    }

    private fun cleanupAfterSpawn(p: Process) {
        synchronized(writeLock) {
            try { writer?.close() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
            writer = null
            reader = null
        }
        try { p.outputStream.close() } catch (_: Exception) {}
        try { p.destroy() } catch (_: Exception) {}
        if (suProc === p) suProc = null
    }

    private fun cleanupStreams() {
        synchronized(writeLock) {
            try { writer?.close() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
            writer = null
            reader = null
        }
    }

    @Synchronized
    override fun stop() {
        if (!started.getAndSet(false)) return
        stopping.set(true)
        running.set(false)
        if (ready) {
            // Helper releases all keys + destroys the uinput device on EXIT.
            writeRaw("EXIT")
        }
        ready = false
        cleanupStreams()
        try { suProc?.outputStream?.close() } catch (_: Exception) {}
        try { suProc?.destroy() } catch (_: Exception) {}
        suProc = null
        io.shutdown()
        StatusBus.info(TAG, "backend stopped - all keys released")
    }

    @Synchronized
    override fun keyDown(keycode: Int): Boolean {
        if (!ready) return false
        io.execute {
            if (!sendCommand("KEYDOWN $keycode") && ready) {
                ready = false
                onLinkLost("write failed")
            }
        }
        return true
    }

    @Synchronized
    override fun keyUp(keycode: Int): Boolean {
        if (!ready) return false
        io.execute {
            if (!sendCommand("KEYUP $keycode") && ready) {
                ready = false
                onLinkLost("write failed")
            }
        }
        return true
    }

    @Synchronized
    override fun releaseAll(): Boolean {
        if (!ready) return true // nothing is held on our side
        return sendCommand("RELEASEALL")
    }
}
