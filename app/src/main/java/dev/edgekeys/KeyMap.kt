package dev.edgekeys

import org.json.JSONArray
import org.json.JSONObject

/**
 * Linux evdev key codes (linux/input-event-codes.h). Values are stable kernel
 * ABI; the C helper registers exactly this key set. Keep in sync with
 * ek_keys[] in app/src/main/cpp/uinput_keyboard.c.
 */
object LinuxKeycodes {
    const val ESC = 1
    const val ONE = 2
    const val TWO = 3
    const val THREE = 4
    const val FOUR = 5
    const val FIVE = 6
    const val SIX = 7
    const val SEVEN = 8
    const val EIGHT = 9
    const val NINE = 10
    const val ZERO = 11
    const val MINUS = 12
    const val EQUAL = 13
    const val BACKSPACE = 14
    const val TAB = 15
    const val Q = 16
    const val W = 17
    const val E = 18
    const val R = 19
    const val T = 20
    const val Y = 21
    const val U = 22
    const val I = 23
    const val O = 24
    const val P = 25
    const val LEFTBRACE = 26
    const val RIGHTBRACE = 27
    const val ENTER = 28
    const val LEFTCTRL = 29
    const val A = 30
    const val S = 31
    const val D = 32
    const val F = 33
    const val G = 34
    const val H = 35
    const val J = 36
    const val K = 37
    const val L = 38
    const val SEMICOLON = 39
    const val APOSTROPHE = 40
    const val GRAVE = 41
    const val LEFTSHIFT = 42
    const val BACKSLASH = 43
    const val Z = 44
    const val X = 45
    const val C = 46
    const val V = 47
    const val B = 48
    const val N = 49
    const val M = 50
    const val COMMA = 51
    const val DOT = 52
    const val SLASH = 53
    const val RIGHTSHIFT = 54
    const val KPASTERISK = 55
    const val LEFTALT = 56
    const val SPACE = 57
    const val CAPSLOCK = 58
    const val F1 = 59
    const val F2 = 60
    const val F3 = 61
    const val F4 = 62
    const val F5 = 63
    const val F6 = 64
    const val F7 = 65
    const val F8 = 66
    const val F9 = 67
    const val F10 = 68
    const val NUMLOCK = 69
    const val SCROLLLOCK = 70
    const val KP7 = 71
    const val KP8 = 72
    const val KP9 = 73
    const val KPMINUS = 74
    const val KP4 = 75
    const val KP5 = 76
    const val KP6 = 77
    const val KPPLUS = 78
    const val KP1 = 79
    const val KP2 = 80
    const val KP3 = 81
    const val KP0 = 82
    const val KPDOT = 83
    const val F11 = 87
    const val F12 = 88
    const val KPENTER = 96
    const val RIGHTCTRL = 97
    const val RIGHTALT = 100
    const val KPSLASH = 181
    const val HOME = 102
    const val UP = 103
    const val PAGEUP = 104
    const val LEFT = 105
    const val RIGHT = 106
    const val END = 107
    const val DOWN = 108
    const val PAGEDOWN = 109
    const val INSERT = 110
    const val DELETE = 111
}

/**
 * Full picker list (label, Linux keycode). Every entry is registered by the
 * helper, so any choice here is accepted by the wire protocol.
 */
object KeyMap {
    val choices: List<Pair<String, Int>> = listOf(
        "ESC" to LinuxKeycodes.ESC,
        "F1" to LinuxKeycodes.F1, "F2" to LinuxKeycodes.F2, "F3" to LinuxKeycodes.F3,
        "F4" to LinuxKeycodes.F4, "F5" to LinuxKeycodes.F5, "F6" to LinuxKeycodes.F6,
        "F7" to LinuxKeycodes.F7, "F8" to LinuxKeycodes.F8, "F9" to LinuxKeycodes.F9,
        "F10" to LinuxKeycodes.F10, "F11" to LinuxKeycodes.F11, "F12" to LinuxKeycodes.F12,
        "`" to LinuxKeycodes.GRAVE,
        "1" to LinuxKeycodes.ONE, "2" to LinuxKeycodes.TWO, "3" to LinuxKeycodes.THREE,
        "4" to LinuxKeycodes.FOUR, "5" to LinuxKeycodes.FIVE, "6" to LinuxKeycodes.SIX,
        "7" to LinuxKeycodes.SEVEN, "8" to LinuxKeycodes.EIGHT, "9" to LinuxKeycodes.NINE,
        "0" to LinuxKeycodes.ZERO,
        "-" to LinuxKeycodes.MINUS, "=" to LinuxKeycodes.EQUAL,
        "BACKSPACE" to LinuxKeycodes.BACKSPACE, "TAB" to LinuxKeycodes.TAB,
        "Q" to LinuxKeycodes.Q, "W" to LinuxKeycodes.W, "E" to LinuxKeycodes.E,
        "R" to LinuxKeycodes.R, "T" to LinuxKeycodes.T, "Y" to LinuxKeycodes.Y,
        "U" to LinuxKeycodes.U, "I" to LinuxKeycodes.I, "O" to LinuxKeycodes.O,
        "P" to LinuxKeycodes.P,
        "[" to LinuxKeycodes.LEFTBRACE, "]" to LinuxKeycodes.RIGHTBRACE,
        "\\" to LinuxKeycodes.BACKSLASH, "CAPSLOCK" to LinuxKeycodes.CAPSLOCK,
        "A" to LinuxKeycodes.A, "S" to LinuxKeycodes.S, "D" to LinuxKeycodes.D,
        "F" to LinuxKeycodes.F, "G" to LinuxKeycodes.G, "H" to LinuxKeycodes.H,
        "J" to LinuxKeycodes.J, "K" to LinuxKeycodes.K, "L" to LinuxKeycodes.L,
        ";" to LinuxKeycodes.SEMICOLON, "'" to LinuxKeycodes.APOSTROPHE,
        "ENTER" to LinuxKeycodes.ENTER,
        "L-SHIFT" to LinuxKeycodes.LEFTSHIFT, "Z" to LinuxKeycodes.Z,
        "X" to LinuxKeycodes.X, "C" to LinuxKeycodes.C, "V" to LinuxKeycodes.V,
        "B" to LinuxKeycodes.B, "N" to LinuxKeycodes.N, "M" to LinuxKeycodes.M,
        "," to LinuxKeycodes.COMMA, "." to LinuxKeycodes.DOT, "/" to LinuxKeycodes.SLASH,
        "R-SHIFT" to LinuxKeycodes.RIGHTSHIFT, "KP*" to LinuxKeycodes.KPASTERISK,
        "L-ALT" to LinuxKeycodes.LEFTALT, "SPACE" to LinuxKeycodes.SPACE,
        "L-CTRL" to LinuxKeycodes.LEFTCTRL,
        "KP7" to LinuxKeycodes.KP7, "KP8" to LinuxKeycodes.KP8, "KP9" to LinuxKeycodes.KP9,
        "KP-" to LinuxKeycodes.KPMINUS, "KP4" to LinuxKeycodes.KP4,
        "KP5" to LinuxKeycodes.KP5, "KP6" to LinuxKeycodes.KP6, "KP+" to LinuxKeycodes.KPPLUS,
        "KP1" to LinuxKeycodes.KP1, "KP2" to LinuxKeycodes.KP2, "KP3" to LinuxKeycodes.KP3,
        "KP0" to LinuxKeycodes.KP0, "KP." to LinuxKeycodes.KPDOT,
        "R-CTRL" to LinuxKeycodes.RIGHTCTRL, "R-ALT" to LinuxKeycodes.RIGHTALT,
        "KPENTER" to LinuxKeycodes.KPENTER, "KP/" to LinuxKeycodes.KPSLASH,
        "NUMLOCK" to LinuxKeycodes.NUMLOCK, "SCRLOCK" to LinuxKeycodes.SCROLLLOCK,
        "HOME" to LinuxKeycodes.HOME, "UP" to LinuxKeycodes.UP,
        "PGUP" to LinuxKeycodes.PAGEUP, "LEFT" to LinuxKeycodes.LEFT,
        "RIGHT" to LinuxKeycodes.RIGHT, "END" to LinuxKeycodes.END,
        "DOWN" to LinuxKeycodes.DOWN, "PGDN" to LinuxKeycodes.PAGEDOWN,
        "INS" to LinuxKeycodes.INSERT, "DEL" to LinuxKeycodes.DELETE,
    )

    fun nameOf(code: Int): String =
        choices.firstOrNull { it.second == code }?.first ?: "code $code"
}

/**
 * One floating button. Positions are fractions of the real screen size so a
 * layout survives resolution changes; sizes are dp. [keycodes] supports
 * multi-key bindings: pressed in order, released in reverse order.
 */
data class ButtonSpec(
    val id: String,
    val label: String,
    val keycodes: List<Int>,
    val xFrac: Float,
    val yFrac: Float,
    val widthDp: Int,
    val heightDp: Int,
    val colorHex: String,
    val opacity: Float,
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("label", label)
        .put("codes", JSONArray(keycodes))
        .put("x", xFrac.toDouble())
        .put("y", yFrac.toDouble())
        .put("w", widthDp)
        .put("h", heightDp)
        .put("color", colorHex)
        .put("opacity", opacity.toDouble())
        .put("enabled", enabled)

    companion object {
        fun fromJson(o: JSONObject): ButtonSpec {
            val codes = ArrayList<Int>()
            val arr = o.getJSONArray("codes")
            for (i in 0 until arr.length()) codes.add(arr.getInt(i))
            return ButtonSpec(
                id = o.getString("id"),
                label = o.optString("label", o.getString("id")),
                keycodes = codes,
                xFrac = o.getDouble("x").toFloat().coerceIn(0f, 1f),
                yFrac = o.getDouble("y").toFloat().coerceIn(0f, 1f),
                widthDp = o.optInt("w", 64).coerceIn(32, 128),
                heightDp = o.optInt("h", o.optInt("w", 64)).coerceIn(32, 128),
                colorHex = o.optString("color", "#1E88E5"),
                opacity = o.optDouble("opacity", 0.85).toFloat().coerceIn(0.2f, 1f),
                enabled = o.optBoolean("enabled", true)
            )
        }
    }
}
