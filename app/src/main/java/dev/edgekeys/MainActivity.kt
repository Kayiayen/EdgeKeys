package dev.edgekeys

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.edgekeys.overlay.OverlayService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Status + control screen. Everything that happens on the root path is
 * visible here via [StatusBus]; nothing can silently fail.
 */
class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var permButton: Button
    private lateinit var statusText: TextView
    private lateinit var logText: TextView

    private val busListener = StatusBus.Listener { main.post { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()

        val root = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(col)

        val title = TextView(this).apply {
            text = "EdgeKeys"
            textSize = 28f
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "Floating uinput keyboard for Minecraft Bedrock"
            textSize = 12f
            gravity = Gravity.CENTER
        }
        statusText = TextView(this).apply {
            textSize = 13f
            setPadding(0, pad / 2, 0, 0)
        }
        logText = TextView(this).apply {
            textSize = 11f
            setPadding(0, pad / 2, 0, pad)
        }

        permButton = Button(this).apply {
            setOnClickListener { requestOverlayPermission() }
        }
        val rootButton = Button(this).apply {
            text = getString(R.string.check_root)
            setOnClickListener { checkRoot() }
        }
        val startButton = Button(this).apply {
            text = getString(R.string.start_overlay)
            setOnClickListener { startOverlay() }
        }
        val stopButton = Button(this).apply {
            text = getString(R.string.stop_overlay)
            setOnClickListener { stopService(Intent(this@MainActivity, OverlayService::class.java)) }
        }
        val settingsButton = Button(this).apply {
            text = getString(R.string.settings)
            setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
        }

        col.addView(title)
        col.addView(subtitle)
        col.addView(statusText)
        col.addView(permButton)
        col.addView(rootButton)
        col.addView(startButton)
        col.addView(stopButton)
        col.addView(settingsButton)
        col.addView(logText)

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        StatusBus.addListener(busListener)
        refresh()
    }

    override fun onPause() {
        super.onPause()
        StatusBus.removeListener(busListener)
    }

    private fun refresh() {
        val overlayOk = Settings.canDrawOverlays(this)
        permButton.text = if (overlayOk) {
            "Overlay permission: granted"
        } else {
            getString(R.string.grant_overlay)
        }
        val events = StatusBus.recent().takeLast(8)
        statusText.text = events.lastOrNull()?.let { ev ->
            "${ev.level.name.lowercase()} [${ev.tag}]: ${ev.message}"
        } ?: "idle - check root, then start the overlay"
        logText.text = events.joinToString("\n") { ev ->
            timeFmt.format(Date(ev.timeMs)) + "  " + ev.level.name + " [" + ev.tag + "] " + ev.message
        }
    }

    private fun requestOverlayPermission() {
        if (Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Overlay permission already granted", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Open Settings > Apps > EdgeKeys > Display over other apps",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun checkRoot() {
        StatusBus.info("ui", "checking root access...")
        Thread {
            val ok = RootManager.checkRoot()
            if (!ok) {
                StatusBus.error("root", RootManager.lastError ?: "root check failed")
            }
            main.post { refresh() }
        }.start()
    }

    private fun startOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.err_need_overlay, Toast.LENGTH_LONG).show()
            return
        }
        val intent = Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_START)
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}
