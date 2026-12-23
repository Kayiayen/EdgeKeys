package dev.edgekeys

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import dev.edgekeys.LayoutManager
import dev.edgekeys.overlay.OverlayService

/**
 * Layout editor: per-button label / key mapping / size / color / opacity /
 * enabled, add & remove buttons, global opacity, drag-mode toggle (positions
 * buttons anywhere on screen edges), named layout profiles and
 * reset-to-defaults.
 */
class SettingsActivity : Activity() {

    private lateinit var layoutManager: LayoutManager
    private lateinit var rows: LinearLayout
    private lateinit var dragButton: Button
    private val palette = listOf(
        "#1E88E5", "#43A047", "#FB8C00", "#8E24AA", "#00ACC1", "#546E7A", "#D32F2F"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        layoutManager = LayoutManager.from(this)
        buildUi()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val pad = dp(20)
        val root = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(col)

        col.addView(TextView(this).apply {
            text = "Layout & settings"
            textSize = 22f
        })

        dragButton = Button(this).apply {
            setOnClickListener { toggleDragMode() }
        }
        col.addView(dragButton)

        // Global opacity: applied live on release.
        val opacityCaption = TextView(this).apply {
            text = "Global opacity: ${layoutManager.opacity()}%"
        }
        val opacitySeek = SeekBar(this).apply {
            max = 70 // 30..100
            progress = layoutManager.opacity() - 30
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    opacityCaption.text = "Global opacity: ${30 + value}%"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val v = 30 + (sb?.progress ?: 50)
                    layoutManager.setOpacity(v)
                    requestReload()
                }
            })
        }
        col.addView(opacityCaption)
        col.addView(opacitySeek)

        col.addView(Button(this).apply {
            text = "Add button"
            setOnClickListener {
                layoutManager.add(layoutManager.newButtonSpec("BTN"))
                rebuildRows()
                requestReload()
            }
        })

        col.addView(Button(this).apply {
            text = "Save profile"
            setOnClickListener { showSaveProfileDialog() }
        })

        col.addView(Button(this).apply {
            text = "Load profile"
            setOnClickListener { showLoadProfileDialog() }
        })

        col.addView(Button(this).apply {
            text = "Reset to defaults"
            setOnClickListener {
                AlertDialog.Builder(this@SettingsActivity)
                    .setMessage("Replace the current layout with the default one?")
                    .setPositiveButton("Reset") { _, _ ->
                        layoutManager.resetToDefaults()
                        rebuildRows()
                        requestReload()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        })

        col.addView(TextView(this).apply {
            text = "Buttons"
            textSize = 16f
            setPadding(0, dp(16), 0, dp(4))
        })

        rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(rows)

        setContentView(root)
        refreshDragButton()
        rebuildRows()
    }

    private fun refreshDragButton() {
        dragButton.text = if (layoutManager.isDragMode()) {
            "Drag mode: ON (drag buttons, turn OFF to play)"
        } else {
            "Drag mode: OFF"
        }
    }

    private fun toggleDragMode() {
        val newMode = !layoutManager.isDragMode()
        layoutManager.setDragMode(newMode)
        refreshDragButton()
        if (newMode) {
            // Make sure the overlay exists so there is something to drag.
            val svc = Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            Toast.makeText(this, "Drag buttons anywhere, then turn drag mode OFF", Toast.LENGTH_LONG).show()
        }
        if (OverlayService.isRunning) {
            startService(
                Intent(this, OverlayService::class.java)
                    .setAction(OverlayService.ACTION_SET_EDIT)
                    .putExtra(OverlayService.EXTRA_EDIT, newMode)
            )
        }
    }

    private fun requestReload() {
        if (OverlayService.isRunning) {
            startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_RELOAD))
        }
    }

    // ------------------------------------------------------------------
    // Rows / dialogs
    // ------------------------------------------------------------------

    private fun rebuildRows() {
        rows.removeAllViews()
        for (spec in layoutManager.loadButtons()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6), 0, 0)
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val info = TextView(this).apply {
                text = "${spec.label} -> " +
                    spec.keycodes.joinToString("+") { KeyMap.nameOf(it) } +
                    "  (${spec.widthDp}dp)" +
                    if (spec.enabled) "" else "  (disabled)"
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val keyBtn = Button(this).apply {
                text = "Key"
                setOnClickListener { showKeyDialog(spec) }
            }
            val editBtn = Button(this).apply {
                text = "Edit"
                setOnClickListener { showEditorDialog(spec) }
            }
            val delBtn = Button(this).apply {
                text = "X"
                setOnClickListener {
                    AlertDialog.Builder(this@SettingsActivity)
                        .setMessage("Remove button '${spec.label}'?")
                        .setPositiveButton("Remove") { _, _ ->
                            layoutManager.remove(spec.id)
                            rebuildRows()
                            requestReload()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            row.addView(info)
            row.addView(keyBtn)
            row.addView(editBtn)
            row.addView(delBtn)
            rows.addView(row)
        }
    }

    private fun showKeyDialog(spec: ButtonSpec) {
        val names = KeyMap.choices.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Key for '${spec.label}'")
            .setItems(names) { _, which ->
                layoutManager.updateButton(spec.id) { s ->
                    s.copy(keycodes = listOf(KeyMap.choices[which].second))
                }
                rebuildRows()
                requestReload()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showEditorDialog(spec: ButtonSpec) {
        val pad = dp(16)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        box.addView(TextView(this).apply { text = "Label" })
        val labelEdit = EditText(this).apply {
            setText(spec.label)
            setSingleLine(true)
        }
        box.addView(labelEdit)

        var size = spec.widthDp
        box.addView(TextView(this).apply { text = "Size (36-96 dp): $size" })
        val sizeCaption = TextView(this).apply { text = "$size dp" }
        val sizeSeek = SeekBar(this).apply {
            max = 60 // 36..96
            progress = (spec.widthDp - 36).coerceIn(0, 60)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    size = 36 + value
                    sizeCaption.text = "$size dp"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(sizeSeek)
        box.addView(sizeCaption)

        var colorIndex = palette.indexOf(spec.colorHex).let { if (it >= 0) it else 0 }
        val colorBtn = Button(this).apply {
            text = "Color: ${palette[colorIndex]}"
            setOnClickListener {
                colorIndex = (colorIndex + 1) % palette.size
                text = "Color: ${palette[colorIndex]}"
            }
        }
        box.addView(colorBtn)

        // Per-button opacity (multiplied with the global opacity in the overlay).
        var opacity = (spec.opacity * 100f).toInt().coerceIn(10, 100)
        box.addView(TextView(this).apply {
            text = "Opacity: $opacity%"
            setPadding(0, dp(10), 0, 0)
        })
        val opacityCaption = TextView(this).apply { text = "$opacity%" }
        val opacitySeek = SeekBar(this).apply {
            max = 90 // 10..100
            progress = (opacity - 10).coerceIn(0, 90)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    opacity = 10 + value
                    opacityCaption.text = "$opacity%"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(opacitySeek)
        box.addView(opacityCaption)

        // Per-button enable/disable (spec parity).
        var enabled = spec.enabled
        box.addView(CheckBox(this).apply {
            text = "Enabled"
            isChecked = enabled
            setOnCheckedChangeListener { _, checked -> enabled = checked }
        })

        AlertDialog.Builder(this)
            .setTitle("Edit button '${spec.label}'")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                layoutManager.updateButton(spec.id) { s ->
                    s.copy(
                        label = labelEdit.text.toString().trim().ifEmpty { s.label },
                        widthDp = size,
                        heightDp = size,
                        colorHex = palette[colorIndex],
                        opacity = opacity / 100f,
                        enabled = enabled
                    )
                }
                rebuildRows()
                requestReload()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSaveProfileDialog() {
        val input = EditText(this).apply { hint = "Profile name" }
        AlertDialog.Builder(this)
            .setTitle("Save current layout as profile")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString()
                if (layoutManager.saveProfile(name)) {
                    Toast.makeText(this, "Profile '$name' saved", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Name required", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLoadProfileDialog() {
        val names = layoutManager.profileNames()
        if (names.isEmpty()) {
            Toast.makeText(this, "No saved profiles yet", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Load profile")
            .setItems(names.toTypedArray()) { _, which ->
                if (layoutManager.loadProfile(names[which])) {
                    refreshDragButton()
                    rebuildRows()
                    requestReload()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
