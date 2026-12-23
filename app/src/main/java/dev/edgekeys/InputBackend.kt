package dev.edgekeys

/**
 * Abstraction over the mechanism that injects Linux keyboard events.
 * Only the root/uinput backend ships today; other backends (e.g. Shizuku,
 * only if it can reliably operate /dev/uinput) can implement this interface
 * without touching the overlay or UI code.
 */
interface InputBackend {

    val name: String

    /** True while the link to the key-injection path is up. */
    val isReady: Boolean

    /**
     * Bring the backend up. Called once from a background thread; may block.
     * Returns false on permanent failure (reasons are published via StatusBus).
     */
    fun start(listener: Listener): Boolean

    /** Shut down completely; must never leave a key pressed behind. */
    fun stop()

    fun keyDown(keycode: Int): Boolean

    fun keyUp(keycode: Int): Boolean

    fun releaseAll(): Boolean

    /** Called when the link dies and could NOT be recovered automatically. */
    interface Listener {
        fun onBackendDied(reason: String)
    }
}
