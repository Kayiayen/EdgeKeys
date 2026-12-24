package dev.edgekeys.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import dev.edgekeys.InputBackend
import dev.edgekeys.InputManager
import dev.edgekeys.LayoutManager
import dev.edgekeys.MainActivity
import dev.edgekeys.OverlayController
import dev.edgekeys.R
import dev.edgekeys.RootUinputBackend
import dev.edgekeys.StatusBus

/**
 * Foreground service owning the overlay + input backend.
 *
 * Lifecycle:
 *  - ACTION_START: startForeground immediately (5 s rule), bring the backend
 *    up on a worker thread, then build the overlay windows on success. On
 *    failure: publish the reason via StatusBus, release everything, stop.
 *  - ACTION_SET_EDIT: toggle drag mode.
 *  - ACTION_RELOAD: rebuild windows from the persisted layout (settings UI).
 *  - ACTION_TOGGLE_VISIBILITY: hide (releases all keys) / show, via the
 *    notification action.
 *  - ACTION_STOP / stopService: blocking release of every key, backend stop.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_START = "dev.edgekeys.action.START"
        const val ACTION_STOP = "dev.edgekeys.action.STOP"
        const val ACTION_SET_EDIT = "dev.edgekeys.action.SET_EDIT"
        const val ACTION_RELOAD = "dev.edgekeys.action.RELOAD"
        const val ACTION_TOGGLE_VISIBILITY = "dev.edgekeys.action.TOGGLE_VISIBILITY"
        const val EXTRA_EDIT = "edit"

        private const val CHANNEL_ID = "edgekeys_overlay"
        private const val NOTIFICATION_ID = 1

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private var input: InputManager? = null
    private var controller: OverlayController? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
        )
        isRunning = true
        StatusBus.info("service", "overlay service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        when (intent?.action ?: ACTION_START) {
            ACTION_STOP -> {
                stopKeyboard()
                stopForeground(true)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SET_EDIT -> {
                val edit = if (intent!!.hasExtra(EXTRA_EDIT)) {
                    intent.getBooleanExtra(EXTRA_EDIT, false)
                } else {
                    LayoutManager.from(this).isDragMode()
                }
                controller?.editMode = edit
            }
            ACTION_RELOAD -> main.post { controller?.reload() }
            ACTION_TOGGLE_VISIBILITY -> main.post { toggleVisibility() }
            else -> startKeyboard()
        }
        return START_STICKY
    }

    private fun startKeyboard() {
        if (input != null) {
            main.post { controller?.reload() }
            return
        }
        val layout = LayoutManager.from(this)
        val manager = InputManager(RootUinputBackend(this))
        input = manager
        controller = OverlayController(this, manager, layout)

        // su / socket setup blocks; never run it on the main thread.
        Thread {
            val ok = manager.start(object : InputManager.Callbacks {
                override fun onBackendStateChanged(ready: Boolean, reason: String?) {
                    main.post {
                        if (ready) {
                            updateNotification()
                        } else {
                            // Permanent backend death: release keys, hide the
                            // (now dead) buttons, stop with a clear diagnostic.
                            StatusBus.error("service", reason ?: "backend died")
                            controller?.hideAll()
                            stopForeground(true)
                            stopSelf()
                        }
                    }
                }
            })
            main.post {
                if (ok) {
                    // Backend is up only now - build the windows so the user
                    // never sees buttons that silently do nothing.
                    controller?.reload()
                } else {
                    StatusBus.error("service", "backend start failed - see status log")
                    controller?.hideAll()
                    stopForeground(true)
                    stopSelf()
                }
            }
        }.start()
    }

    private fun toggleVisibility() {
        val c = controller ?: return
        if (c.isShowing) {
            input?.releaseEverything() // never leave keys held while hidden
            c.hideAll()
            StatusBus.info("service", "overlay hidden (all keys released)")
        } else {
            c.reload()
            StatusBus.info("service", "overlay shown")
        }
    }

    private fun stopKeyboard() {
        // InputManager.stop() blocks until RELEASEALL + backend.stop() ran.
        input?.stop()
        input = null
        // Capture the controller BEFORE nulling it and hide synchronously.
        // The old code posted hideAll() to the main looper while nulling the
        // field first, so the posted lambda saw null and the button windows
        // were never removed - the overlay stayed on screen after Stop until
        // the whole process was killed. stopKeyboard() only ever runs on the
        // main thread (onStartCommand/onDestroy), so a synchronous call is safe.
        val c = controller
        controller = null
        c?.hideAll()
        StatusBus.info("service", "keyboard stopped, all keys released")
    }

    override fun onDestroy() {
        stopKeyboard()
        isRunning = false
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // stopWithTask=false: keep the overlay session alive when the
        // launcher task is swiped away. Keys stay bound to visible buttons.
        super.onTaskRemoved(rootIntent)
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val toggleIntent = PendingIntent.getService(
            this, 1,
            Intent(this, OverlayService::class.java).setAction(ACTION_TOGGLE_VISIBILITY),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_overlay)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, getString(R.string.notif_hide), toggleIntent)
            .addAction(0, getString(R.string.notif_stop), stopIntent)
            .build()
    }
}
