package dev.edgekeys

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * [InputBackend] implementation that drives the root-owned native uinput
 * helper (app/src/main/cpp/uinput_keyboard.c) over an abstract Unix domain
 * socket named "dev.edgekeys.helper.v1".
 *
 * Wire protocol (UTF-8 lines, '\n' terminated):
 *   app -> helper : KEYDOWN <code> | KEYUP <code> | RELEASEALL | PING |
 *                   STATUS | REPEATCFG <delay> <rate> | EXIT
 *   helper -> app : OK | PONG | READY edgekeys-helper v1 | BYE | NODEVICE |
 *                   DEVICE <sysfs> | ERR <reason>
 *
 * The helper greets every accepted client with "READY edgekeys-helper v1",
 * releases ALL keys whenever its client disconnects (dead app can never leave
 * stuck keys), replaces a stale client on new connect, and exits cleanly on
 * EXIT. This class mirrors that behavior:
 *   - start(): try to reuse an already-running helper first (PING handshake);
 *     only when no socket exists does it check root, install the binary via
 *     su and spawn the persistent helper;
 *   - every sent command is one-way (fire-and-forget write) with the reply
 *     validated by the reader thread; a pending-reply watchdog + PING probes
 *     detect a wedged helper;
 *   - on link loss it retries reconnect up to 5 times (reinstalling/respawning
 *     the helper), then reports onBackendDied - never silently pretending.
 */
class RootUinputBackend(private val context: Context) : InputBackend {

    companion object {
        /** Must match EK_SOCKET_NAME in uinput_keyboard.c. */
        const val SOCKET_NAME = "dev.edgekeys.helper.v1"

        private const val TAG = "backend"
        private const val READER_TIMEOUT_MS = 10_000
        private const val REPLY_TIMEOUT_MS = 15_000
        private const val RECONNECT_ATTEMPTS = 5
        private const val RECONNECT_DELAY_MS = 2_000L
    }

    override val name: String = "root-uinput"

    @Volatile
    private var ready = false
    override val isReady: Boolean get() = ready

    private val running = AtomicBoolean(false)
    private var listener: InputBackend.Listener? = null

    private var socket: LocalSocket? = null
    private var output: OutputStream? = null
    private var readerThread: Thread? = null
    private var reconnectThread: Thread? = null

    private val writeLock = Any()
    private val pendingReplies = AtomicInteger(0)
    private val lastReplyMs = AtomicLong(0)

    @Synchronized
    override fun start(listener: InputBackend.Listener): Boolean {
        this.listener = listener
        running.set(true)
        StatusBus.info(TAG, "starting root-uinput backend...")

        // 1) Reuse a persistent helper from a previous session if it is alive.
        if (tryConnect()) return true

        // 2) Bring one up: root check -> install binary -> spawn -> connect.
        if (!RootManager.checkRoot()) {
            StatusBus.error(TAG, RootManager.lastError ?: "root (su) is not available")
            running.set(false)
            return false
        }
        if (!RootManager.installHelper(context)) {
            StatusBus.error(TAG, RootManager.lastError ?: "could not install helper binary")
            running.set(false)
            return false
        }
        if (!RootManager.startHelper()) {
            StatusBus.error(TAG, RootManager.lastError ?: "could not spawn helper")
            running.set(false)
            return false
        }
        var waited = 0
        while (waited < 6000 && running.get()) {
            Thread.sleep(250)
            waited += 250
            if (tryConnect()) return true
        }
        StatusBus.error(TAG, "helper socket never became reachable (${RootManager.SOCKET_NAME})")
        running.set(false)
        return false
    }

    @Synchronized
    override fun stop() {
        running.set(false)
        val hadLink = socket != null
        if (hadLink) {
            // Clean shutdown: helper releases all keys, destroys the uinput
            // device, unlinks nothing (abstract socket), exits.
            sendCommand("EXIT")
        }
        closeSocket()
        RootManager.stopHelper()
        ready = false
        StatusBus.info(TAG, "backend stopped")
    }

    @Synchronized
    override fun keyDown(keycode: Int): Boolean {
        if (!ready) return false
        return sendCommand("KEYDOWN $keycode")
    }

    @Synchronized
    override fun keyUp(keycode: Int): Boolean {
        if (!ready) return false
        return sendCommand("KEYUP $keycode")
    }

    @Synchronized
    override fun releaseAll(): Boolean {
        if (!ready) return true // nothing is held on our side
        val sent = sendCommand("RELEASEALL")
        if (!sent) StatusBus.warn(TAG, "RELEASEALL could not be delivered")
        return sent
    }

    // ------------------------------------------------------------------
    // Connection management
    // ------------------------------------------------------------------

    private fun tryConnect(): Boolean {
        val sock = LocalSocket()
        return try {
            sock.connect(LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
            try {
                sock.soTimeout = READER_TIMEOUT_MS
            } catch (_: Throwable) {
                // Non-fatal if SO_TIMEOUT is unavailable.
            }
            synchronized(writeLock) {
                socket = sock
                output = sock.outputStream
            }
            lastReplyMs.set(System.currentTimeMillis())
            startReader(sock)
            // Handshake: helper greets us with "READY edgekeys-helper v1".
            val alive = sendCommand("PING")
            if (alive) {
                ready = true
                sendCommand("STATUS")
                StatusBus.info(TAG, "connected to uinput helper")
            } else {
                closeSocket()
            }
            alive
        } catch (e: Exception) {
            try {
                sock.close()
            } catch (_: Exception) {
            }
            false
        }
    }

    private fun startReader(sock: LocalSocket) {
        val t = Thread {
            val input: InputStream = sock.inputStream
            val buf = ByteArray(512)
            val line = StringBuilder()
            try {
                while (running.get()) {
                    val n = try {
                        input.read(buf)
                    } catch (e: java.io.InterruptedIOException) {
                        -2 // SO_TIMEOUT elapsed
                    } catch (e: Exception) {
                        -1
                    }
                    when {
                        n > 0 -> {
                            lastReplyMs.set(System.currentTimeMillis())
                            for (i in 0 until n) {
                                val c = buf[i].toInt().toChar()
                                if (c == '\n') {
                                    handleLine(line.toString())
                                    line.setLength(0)
                                } else if (c != '\r') {
                                    line.append(c)
                                }
                            }
                        }
                        n == -2 -> {
                            // Read timed out. If we are still waiting for
                            // replies beyond the deadline, the helper is
                            // wedged; probe it with PING.
                            if (pendingReplies.get() > 0 &&
                                System.currentTimeMillis() - lastReplyMs.get() > REPLY_TIMEOUT_MS
                            ) {
                                throw IOException("helper stopped answering (pending=${pendingReplies.get()})")
                            }
                            sendCommand("PING")
                        }
                        else -> throw IOException("helper stream ended")
                    }
                }
            } catch (_: Exception) {
                // fall through to cleanup
            } finally {
                synchronized(writeLock) {
                    if (socket === sock) {
                        socket = null
                        output = null
                    }
                }
                try {
                    sock.close()
                } catch (_: Exception) {
                }
                if (socket == null && ready) {
                    ready = false
                    onLinkLost()
                } else if (socket == null) {
                    // stop() path: no recovery wanted
                }
            }
        }
        t.isDaemon = true
        t.name = "EdgeKeysSocketReader"
        readerThread = t
        t.start()
    }

    private fun onLinkLost() {
        if (!running.get()) return
        StatusBus.warn(TAG, "helper connection lost - releasing keys, reconnecting...")
        // Local state must forget pressed keys: the helper already released
        // everything on client disconnect (its own stuck-key safety).
        listener?.let { l -> runCatching { l.onBackendDied("helper connection lost") } }

        if (reconnectThread?.isAlive == true) return
        val t = Thread {
            var attempt = 0
            var recovered = false
            while (running.get() && attempt < RECONNECT_ATTEMPTS && !recovered) {
                attempt++
                try {
                    Thread.sleep(RECONNECT_DELAY_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get()) break
                if (tryConnect()) {
                    recovered = true
                } else {
                    // Helper process is probably gone; reinstall + respawn,
                    // then retry connecting.
                    RootManager.installHelper(context)
                    RootManager.startHelper()
                }
            }
            if (recovered) {
                StatusBus.info(TAG, "reconnected to helper (attempt $attempt)")
            } else if (running.get()) {
                StatusBus.error(TAG, "helper unreachable after $attempt reconnect attempt(s)")
                listener?.let { l -> runCatching { l.onBackendDied("helper unreachable after reconnects") } }
            }
        }
        t.isDaemon = true
        t.name = "EdgeKeysReconnect"
        reconnectThread = t
        t.start()
    }

    // ------------------------------------------------------------------
    // Protocol
    // ------------------------------------------------------------------

    private fun sendCommand(cmd: String): Boolean {
        val out: OutputStream = output ?: return false
        return try {
            synchronized(writeLock) {
                pendingReplies.incrementAndGet()
                out.write((cmd + "\n").toByteArray(Charsets.US_ASCII))
                out.flush()
            }
            true
        } catch (e: Exception) {
            pendingReplies.decrementAndGet()
            false
        }
    }

    private fun handleLine(line: String) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return
        when {
            trimmed == "PONG" -> lastReplyMs.set(System.currentTimeMillis())
            trimmed.startsWith("READY") -> lastReplyMs.set(System.currentTimeMillis())
            trimmed.startsWith("ERR") -> StatusBus.warn(TAG, "helper: $trimmed")
            trimmed == "NODEVICE" -> StatusBus.error(TAG, "helper reports no uinput device")
            trimmed.startsWith("DEVICE") -> StatusBus.info(TAG, "uinput device: ${trimmed.removePrefix("DEVICE ")}")
            trimmed == "BYE" -> StatusBus.info(TAG, "helper says goodbye")
            else -> StatusBus.info(TAG, "helper: $trimmed")
        }
        if (pendingReplies.get() > 0) pendingReplies.decrementAndGet()
    }

    private fun closeSocket() {
        synchronized(writeLock) {
            try {
                output?.close()
            } catch (_: Exception) {
            }
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            output = null
            socket = null
        }
    }
}
