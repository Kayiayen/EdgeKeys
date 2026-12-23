package dev.edgekeys

import android.os.Handler
import android.os.HandlerThread
import android.util.SparseIntArray
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Routes overlay button events to the active [InputBackend] from a single
 * FIFO worker thread (ordering guaranteed, UI thread never blocks on socket
 * I/O), with per-key reference counting:
 *  - a keycode is pressed when its refcount goes 0 -> 1;
 *  - it is released only when the count drops back to 0;
 *  - two buttons mapped to the same key (e.g. two Sprint variants, or a
 *    Ctrl+W combo button plus a plain W button) therefore release correctly.
 */
class InputManager(private val backend: InputBackend) : InputBackend.Listener {

    interface Callbacks {
        fun onBackendStateChanged(ready: Boolean, reason: String?)
    }

    private val lock = Any()
    private val refCounts = SparseIntArray()
    private val pressedCodesByButton = HashMap<String, MutableList<Int>>()

    private val worker = HandlerThread("EdgeKeysInput").apply { start() }
    private val workerHandler = Handler(worker.looper)

    @Volatile
    private var callbacks: Callbacks? = null

    fun start(callbacks: Callbacks): Boolean {
        this.callbacks = callbacks
        return backend.start(this)
    }

    /** First finger landed on a button (0 -> 1 transition was coalesced upstream). */
    fun onButtonPressed(buttonId: String, keycodes: List<Int>) {
        workerHandler.post {
            synchronized(lock) {
                if (pressedCodesByButton.containsKey(buttonId)) return@synchronized
                val list = ArrayList<Int>(keycodes.size)
                for (code in keycodes) {
                    if (acquire(code)) list.add(code)
                }
                pressedCodesByButton[buttonId] = list
            }
        }
    }

    /** Last finger left the button (1 -> 0 transition was coalesced upstream). */
    fun onButtonReleased(buttonId: String) {
        workerHandler.post {
            val pressed = synchronized(lock) { pressedCodesByButton.remove(buttonId) }
            if (pressed != null) {
                // Release in reverse order (combos: Ctrl+W releases W first).
                for (code in pressed.asReversed()) releaseOne(code)
            }
        }
    }

    /** Nuke everything (service stop, backend death, overlay hidden). */
    fun releaseEverything() {
        workerHandler.post {
            synchronized(lock) {
                pressedCodesByButton.clear()
                refCounts.clear()
            }
            backend.releaseAll()
        }
    }

    /**
     * Blocking stop used on service destroy: guarantees RELEASEALL + backend
     * teardown are executed before the process can go away.
     */
    fun stop() {
        val latch = CountDownLatch(1)
        workerHandler.post {
            try {
                synchronized(lock) {
                    pressedCodesByButton.clear()
                    refCounts.clear()
                }
                backend.releaseAll()
                backend.stop()
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(3, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        worker.quitSafely()
    }

    private fun acquire(code: Int): Boolean {
        val old = refCounts.get(code, 0)
        refCounts.put(code, old + 1)
        if (old == 0) {
            val ok = backend.keyDown(code)
            if (!ok) {
                refCounts.put(code, old)
                StatusBus.warn("input", "KEYDOWN $code failed (backend down?)")
                return false
            }
        }
        return true
    }

    private fun releaseOne(code: Int) {
        val old = refCounts.get(code, 0)
        if (old <= 0) return
        if (old == 1) {
            refCounts.put(code, 0)
            // A stray KEYUP is ignored by the helper, so this is always safe.
            backend.keyUp(code)
        } else {
            refCounts.put(code, old - 1)
        }
    }

    /** Backend gave up (permanent death): forget local pressed state. */
    override fun onBackendDied(reason: String) {
        synchronized(lock) {
            pressedCodesByButton.clear()
            refCounts.clear()
        }
        callbacks?.onBackendStateChanged(false, reason)
    }
}
