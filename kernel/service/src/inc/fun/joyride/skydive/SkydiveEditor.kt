package inc.`fun`.joyride.skydive

import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import org.json.JSONObject

/** Commit one edit to the focused editor. Never use the clipboard or retry an uncertain edit. */
internal object SkydiveEditor {
    fun sensitive(type: Int) = when (type and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION)) {
        0x81, 0x91, 0xe1, 0x12 -> true // password, visible password, web password, numeric password
        else -> false
    }

    // A Tab may advance the form, but must never activate Send, Go, or Done.
    fun navigation(key: String, options: Int): Int? {
        val action = options and EditorInfo.IME_MASK_ACTION
        return when (key.lowercase()) {
            "tab" -> EditorInfo.IME_ACTION_NEXT.takeIf {
                action == it || options and EditorInfo.IME_FLAG_NAVIGATE_NEXT != 0
            }
            "enter", "return" -> action.takeIf {
                options and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0 &&
                    (it == EditorInfo.IME_ACTION_NEXT || it == EditorInfo.IME_ACTION_PREVIOUS)
            }
            else -> null
        }
    }

    private fun reject(reason: String): Boolean {
        android.util.Log.i("Joyride", "editor reject: $reason")
        return false
    }

    fun apply(ax: SkydiveWindows, target: SkydiveWindows.Target, params: JSONObject, text: String?): Boolean {
        if (text != null && (text.isEmpty() || text.length > 8192)) return reject("invalid_text")
        // dispatch() just rechecked the window and binding against the picture.
        // A keyboard-only editor can accept text and explicit field navigation.
        // There is no node to verify a selection or infer the destination of a tap.
        if (target.input != null) {
            if (params.optBoolean("require_selection")) return reject("ime_require_selection")
            val ime = ax.inputMethod ?: return reject("ime_null")
            val connection = ime.currentInputConnection ?: return reject("ime_connection_null")
            if (text != null) connection.commitText(text, 1, null)
            else {
                val info = ime.currentInputEditorInfo ?: return reject("ime_info_null")
                val action = navigation(params.getString("key"), info.imeOptions) ?: return reject("ime_nav_unsupported key=${params.optString("key")}")
                connection.performEditorAction(action)
            }
            return true
        }
        val node = ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return reject("no_focus_input")
        if (!node.refresh() || node.windowId != target.id || !node.isEnabled || !node.isFocused ||
            !node.isEditable || node.isPassword || sensitive(node.inputType)) {
            return reject("node_invalid refresh=${node.windowId == target.id} win=${node.windowId}/${target.id} enabled=${node.isEnabled} focused=${node.isFocused} editable=${node.isEditable} pwd=${node.isPassword} sensitive=${sensitive(node.inputType)} cls=${node.className}")
        }
        val ime = ax.inputMethod
        val info = ime?.currentInputEditorInfo
        if (info != null && sensitive(info.inputType)) {
            return reject("ime_mismatch infoPkg=${info.packageName} nodePkg=${node.packageName} infoType=${info.inputType}")
        }
        if (info != null && !info.packageName.isNullOrBlank() &&
            info.packageName != node.packageName?.toString()) {
            return reject("ime_mismatch infoPkg=${info.packageName} nodePkg=${node.packageName} infoType=${info.inputType}")
        }
        val packageMatches = info == null || info.packageName.isNullOrBlank() ||
            info.packageName == node.packageName?.toString()
        val connection = if (ime != null && packageMatches && !sensitive(info?.inputType ?: 0) &&
            ime.currentInputStarted) ime.currentInputConnection else null
        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val start = minOf(node.textSelectionStart, node.textSelectionEnd)
        val end = maxOf(node.textSelectionStart, node.textSelectionEnd)
        if (params.optBoolean("require_selection")) {
            if (params.optBoolean("after_delete")) {
                if (existing.isNotEmpty()) return false
            } else if (existing.isEmpty() || start != 0 || end != existing.length) return false
        }
        if (text != null) {
            if (connection != null) {
                connection.commitText(text, 1, null)
                return true
            }
            android.util.Log.i("Joyride", "editor no ime connection; trying ACTION_SET_TEXT")
            // Editors without an IME can still implement ACTION_SET_TEXT. Never
            // replace unknown or truncated content when selection isn't available.
            if (start < 0 || end > existing.length || (node.text == null && end != 0)) return false
            val result = existing.replaceRange(start, end, text)
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, result)
            })
            if (ok && end < existing.length) node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start + text.length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, start + text.length)
            })
            return ok
        }
        val chord = params.getString("key")
        if (chord == "ctrl+a") {
            if (existing.isEmpty()) return false
            if (connection != null) { connection.performContextMenuAction(android.R.id.selectAll); return true }
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existing.length)
            })
        }
        if (connection == null || info == null) return false
        if (chord.equals("tab", ignoreCase = true)) {
            val action = navigation(chord, info.imeOptions) ?: return false
            connection.performEditorAction(action)
            return true
        }
        val key = chord.substringAfterLast('+').lowercase()
        val code = when (key) {
            "backspace" -> KeyEvent.KEYCODE_DEL
            "delete" -> KeyEvent.KEYCODE_FORWARD_DEL
            "left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "up" -> KeyEvent.KEYCODE_DPAD_UP
            "down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "home" -> KeyEvent.KEYCODE_MOVE_HOME
            "end" -> KeyEvent.KEYCODE_MOVE_END
            "enter", "return" -> {
                val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
                if (action in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS) {
                    connection.performEditorAction(action)
                    return true
                }
                KeyEvent.KEYCODE_ENTER
            }
            else -> {
                if (!chord.matches(Regex("[a-zA-Z0-9]"))) return false
                connection.commitText(chord, 1, null)
                return true
            }
        }
        val meta = (if ("ctrl+" in chord) KeyEvent.META_CTRL_ON else 0) or
            (if ("shift+" in chord) KeyEvent.META_SHIFT_ON else 0)
        val now = android.os.SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
            connection.sendKeyEvent(KeyEvent(now, now, action, code, 0, meta))
        return true
    }
}
