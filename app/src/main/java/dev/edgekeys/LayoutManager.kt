package dev.edgekeys

import android.content.Context
import org.json.JSONArray
import java.util.UUID

/**
 * Persists the button layout + settings as JSON in SharedPreferences, and
 * owns the default edge layout (W/A/S/D stacked on the left edge, Jump/
 * Sprint/Sneak/Inv on the right edge - positions Minecraft's own editor
 * does not allow, which is the whole point of EdgeKeys).
 */
class LayoutManager private constructor(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("edgekeys_layout", Context.MODE_PRIVATE)

    companion object {
        @Volatile
        private var instance: LayoutManager? = null

        fun from(context: Context): LayoutManager =
            instance ?: synchronized(this) {
                instance ?: LayoutManager(context).also { instance = it }
            }
    }

    // ------------------------------------------------------------------
    // Buttons
    // ------------------------------------------------------------------

    fun loadButtons(): MutableList<ButtonSpec> {
        val raw = prefs.getString("buttons", null) ?: return defaultLayout()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<ButtonSpec>(arr.length())
            for (i in 0 until arr.length()) {
                out.add(ButtonSpec.fromJson(arr.getJSONObject(i)))
            }
            if (out.isEmpty()) defaultLayout() else out
        } catch (e: Exception) {
            StatusBus.warn("layout", "saved layout unreadable, using defaults")
            defaultLayout()
        }
    }

    fun saveButtons(buttons: List<ButtonSpec>) {
        val arr = JSONArray()
        for (b in buttons) arr.put(b.toJson())
        prefs.edit().putString("buttons", arr.toString()).apply()
    }

    fun add(spec: ButtonSpec) {
        val list = loadButtons()
        list.add(spec)
        saveButtons(list)
    }

    fun remove(id: String) {
        val list = loadButtons()
        list.removeAll { it.id == id }
        saveButtons(list)
    }

    /** Restores the stock W/A/S/D + Jump/Sprint/Sneak/Inv edge layout. */
    fun resetToDefaults() {
        saveButtons(defaultLayout())
    }

    fun updateButton(id: String, transform: (ButtonSpec) -> ButtonSpec): Boolean {
        val list = loadButtons()
        val i = list.indexOfFirst { it.id == id }
        if (i < 0) return false
        list[i] = transform(list[i])
        saveButtons(list)
        return true
    }

    fun updatePosition(id: String, xFrac: Float, yFrac: Float): Boolean =
        updateButton(id) {
            it.copy(xFrac = xFrac.coerceIn(0f, 1f), yFrac = yFrac.coerceIn(0f, 1f))
        }

    fun newButtonSpec(label: String): ButtonSpec = ButtonSpec(
        id = UUID.randomUUID().toString(),
        label = label,
        keycodes = listOf(LinuxKeycodes.W),
        xFrac = 0.5f,
        yFrac = 0.5f,
        widthDp = 64,
        heightDp = 64,
        colorHex = "#1E88E5",
        opacity = 0.85f
    )

    fun defaultLayout(): MutableList<ButtonSpec> = arrayListOf(
        ButtonSpec("w", "W", listOf(LinuxKeycodes.W), 0.06f, 0.56f, 64, 64, "#1E88E5", 0.85f),
        ButtonSpec("a", "A", listOf(LinuxKeycodes.A), 0.06f, 0.69f, 64, 64, "#1E88E5", 0.85f),
        ButtonSpec("s", "S", listOf(LinuxKeycodes.S), 0.06f, 0.82f, 64, 64, "#1E88E5", 0.85f),
        ButtonSpec("d", "D", listOf(LinuxKeycodes.D), 0.06f, 0.95f, 64, 64, "#1E88E5", 0.85f),
        ButtonSpec("jump", "JMP", listOf(LinuxKeycodes.SPACE), 0.94f, 0.68f, 64, 64, "#43A047", 0.85f),
        ButtonSpec("sneak", "SNK", listOf(LinuxKeycodes.LEFTSHIFT), 0.94f, 0.81f, 64, 64, "#FB8C00", 0.85f),
        ButtonSpec("sprint", "SPR", listOf(LinuxKeycodes.LEFTCTRL), 0.94f, 0.55f, 64, 64, "#8E24AA", 0.85f),
        ButtonSpec("inv", "INV", listOf(LinuxKeycodes.E), 0.94f, 0.08f, 64, 64, "#546E7A", 0.85f)
    )

    // ------------------------------------------------------------------
    // Profiles (README: save/load named layouts)
    // ------------------------------------------------------------------

    fun saveProfile(name: String): Boolean {
        val clean = name.trim()
        if (clean.isEmpty()) return false
        val arr = JSONArray()
        for (b in loadButtons()) arr.put(b.toJson())
        prefs.edit().putString("profile_$clean", arr.toString()).apply()
        return true
    }

    fun profileNames(): List<String> =
        prefs.all.keys.filter { it.startsWith("profile_") }
            .map { it.removePrefix("profile_") }
            .sorted()

    fun loadProfile(name: String): Boolean {
        val raw = prefs.getString("profile_$name", null) ?: return false
        prefs.edit().putString("buttons", raw).apply()
        return true
    }

    fun deleteProfile(name: String) {
        prefs.edit().remove("profile_$name").apply()
    }

    // ------------------------------------------------------------------
    // Global settings
    // ------------------------------------------------------------------

    /** 30..100 (%) - global overlay opacity multiplier. */
    fun opacity(): Int = prefs.getInt("opacity", 80)

    fun setOpacity(value: Int) {
        prefs.edit().putInt("opacity", value.coerceIn(30, 100)).apply()
    }

    /** Drag/edit mode is persisted so the overlay restores the right mode. */
    fun isDragMode(): Boolean = prefs.getBoolean("drag_mode", false)

    fun setDragMode(on: Boolean) {
        prefs.edit().putBoolean("drag_mode", on).apply()
    }
}
