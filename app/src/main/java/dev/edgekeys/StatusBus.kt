package dev.edgekeys

import android.os.Handler
import android.os.Looper
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Tiny dependency-free status/event bus. Everything that happens on the root
 * path (root check, helper install, socket connect, protocol errors) is
 * published here and shown in MainActivity's log, so failures are always
 * visible instead of silent (spec: report meaningful errors, never pretend).
 *
 * Listeners are invoked on the main thread; history is replayed on subscribe.
 */
object StatusBus {

    enum class Level { INFO, WARN, ERROR }

    data class Event(val timeMs: Long, val level: Level, val tag: String, val message: String)

    fun interface Listener {
        fun onEvent(event: Event)
    }

    private const val HISTORY_LIMIT = 120

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val history = ArrayDeque<Event>()
    private val historyLock = Any()
    private val main = Handler(Looper.getMainLooper())

    fun post(level: Level, tag: String, message: String) {
        val event = Event(System.currentTimeMillis(), level, tag, message)
        synchronized(historyLock) {
            history.addLast(event)
            while (history.size > HISTORY_LIMIT) history.removeFirst()
        }
        main.post {
            for (l in listeners) l.onEvent(event)
        }
    }

    fun info(tag: String, message: String) = post(Level.INFO, tag, message)

    fun warn(tag: String, message: String) = post(Level.WARN, tag, message)

    fun error(tag: String, message: String) = post(Level.ERROR, tag, message)

    fun addListener(listener: Listener) {
        listeners.add(listener)
        // Replay what we already have so late subscribers see the full picture.
        for (event in recent()) main.post { listener.onEvent(event) }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun recent(): List<Event> = synchronized(historyLock) { history.toList() }

    fun lastError(): String? = synchronized(historyLock) {
        history.lastOrNull { it.level == Level.ERROR }?.message
    }
}
