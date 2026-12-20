package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import inc.`fun`.joyride.provider.Tools
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** Executes the nine normalized mobile tools on the main thread against the existing Joyride Android actions. */
internal class ActionExecutor(
    private val owner: SkydiveForeground,
    private val ax: SkydiveWindows,
) {
    private fun fail(message: String, done: (Boolean, JSONObject) -> Unit) =
        done(false, JSONObject().put("error", message))

    private fun succeed(result: JSONObject = JSONObject().put("ok", true), done: (Boolean, JSONObject) -> Unit) =
        done(true, result)

    private fun finishAction(ok: Boolean, generation: Long, done: (Boolean, JSONObject) -> Unit) {
        if (ok) succeed(done = done)
        else fail(if (owner.generation != generation) "stale_window" else "action_failed", done)
    }

    private fun coordinate(args: JSONObject, key: String): Double? {
        if (!args.has(key)) return null
        val value = args.optDouble(key, Double.NaN)
        return value.takeIf { it.isFinite() && it in 0.0..1000.0 }
    }

    fun execute(name: String, args: JSONObject, done: (Boolean, JSONObject) -> Unit) {
        when (name) {
            Tools.TAP -> tap(args, done)
            Tools.SWIPE -> swipe(args, done)
            Tools.TYPE_TEXT -> typeText(args, done)
            Tools.PRESS_KEY -> pressKey(args, done)
            Tools.OPEN_APP -> openApp(args, done)
            Tools.DRAW_INK -> drawInk(args, done)
            Tools.CLEAR_INK -> clearInk(done)
            Tools.ANNOUNCE -> announce(args, done)
            Tools.GET_UI_TREE -> uiTree(args, done)
            else -> fail("unsupported_tool", done)
        }
    }

    private fun tap(args: JSONObject, done: (Boolean, JSONObject) -> Unit) {
        val x = coordinate(args, "x") ?: return fail("invalid_x", done)
        val y = coordinate(args, "y") ?: return fail("invalid_y", done)
        val frame = owner.currentFrame() ?: return fail("no_frame", done)
        val generation = owner.generation
        if (generation < 0) return fail("stale_window", done)
        val params = JSONObject()
            .put("x", (x * frame.first / 1000.0).roundToInt())
            .put("y", (y * frame.second / 1000.0).roundToInt())
            .put("input_window", generation)
            .put("mouse_button", if (args.optBoolean("long_press", false)) "right" else "left")
        owner.dispatch("click", params) { ok -> finishAction(ok, generation, done) }
    }

    private fun swipe(args: JSONObject, done: (Boolean, JSONObject) -> Unit) {
        val fromX = coordinate(args, "from_x") ?: return fail("invalid_from_x", done)
        val fromY = coordinate(args, "from_y") ?: return fail("invalid_from_y", done)
        val toX = coordinate(args, "to_x") ?: return fail("invalid_to_x", done)
        val toY = coordinate(args, "to_y") ?: return fail("invalid_to_y", done)
        val frame = owner.currentFrame() ?: return fail("no_frame", done)
        val generation = owner.generation
        if (generation < 0) return fail("stale_window", done)
        val params = JSONObject()
            .put("from_x", (fromX * frame.first / 1000.0).roundToInt())
            .put("from_y", (fromY * frame.second / 1000.0).roundToInt())
            .put("to_x", (toX * frame.first / 1000.0).roundToInt())
            .put("to_y", (toY * frame.second / 1000.0).roundToInt())
            .put("input_window", generation)
        owner.dispatch("drag", params) { ok -> finishAction(ok, generation, done) }
    }

    private fun typeText(args: JSONObject, done: (Boolean, JSONObject) -> Unit) {
        val text = args.optString("text")
        if (text.isEmpty() || text.length > 8192) return fail("invalid_text", done)
        val generation = owner.generation
        if (generation < 0) return fail("stale_window", done)
        fun type() {
            val params = JSONObject().put("text", text).put("input_window", generation)
            owner.dispatch("type_text", params) { ok -> finishAction(ok, generation, done) }
        }
        if (args.optBoolean("clear_first", false)) {
            val selectAll = JSONObject().put("key", "ctrl+a").put("input_window", generation)
            // Selecting all can legitimately fail on an empty field; typing still proceeds.
            owner.dispatch("press_key", selectAll) { type() }
        } else type()
    }

    private fun pressKey(args: JSONObject, done: (Boolean, JSONObject) -> Unit) {
        val key = args.optString("key").trim().lowercase()
        when (key) {
            "back", "home", "recents" -> {
                val action = when (key) {
                    "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                    "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                    else -> AccessibilityService.GLOBAL_ACTION_RECENTS
                }
                val ok = runCatching { ax.performGlobalAction(action) }.getOrDefault(false)
                if (ok) succeed(done = done) else fail("global_action_failed", done)
            }
            "all_apps" -> {
                val ok = runCatching {
                    val home = packageManager().resolveActivity(
                        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0
                    )
                    val pkg = home?.activityInfo?.packageName ?: return@runCatching false
                    ax.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(pkg)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }.getOrDefault(false)
                if (ok) succeed(done = done) else fail("all_apps_failed", done)
            }
            "enter", "backspace" -> {
                val generation = owner.generation
                if (generation < 0) return fail("stale_window", done)
                val params = JSONObject().put("key", key).put("input_window", generation)
                owner.dispatch("press_key", params) { ok -> finishAction(ok, generation, done) }
            }
            else -> fail("unsupported_key", done)
        }
    }

    private fun packageManager() = ax.packageManager

    private fun openApp(args: JSONObject, done: (Boolean, JSONObject) -> Unit) {
        val packageName = args.optString("package_name").trim()
        val appName = args.optString("app_name").trim()
        if (packageName.isEmpty() && appName.isEmpty()) return fail("missing_app", done)
        val pm = packageManager()
        var resolved = packageName.takeIf { it.isNotEmpty() }
        if (resolved != null && pm.getLaunchIntentForPackage(resolved) == null) resolved = null
        if (resolved == null && appName.isNotEmpty()) {
            val matches = mutableListOf<Pair<String, String>>()
            val seen = mutableSetOf<String>()
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            for (info in pm.queryIntentActivities(query, 0)) {
                val pkg = info.activityInfo?.packageName ?: continue
                if (!seen.add(pkg)) continue
                val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
                matches.add(pkg to label)
            }
            val exact = matches.firstOrNull { it.second.equals(appName, ignoreCase = true) }
            val partial = exact ?: matches.firstOrNull { it.second.contains(appName, ignoreCase = true) }
            resolved = partial?.first
        }
        val pkg = resolved ?: return fail("app_not_found", done)
        val launch = pm.getLaunchIntentForPackage(pkg) ?: return fail("app_not_found", done)
        val ok = runCatching {
            ax.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        if (ok) succeed(JSONObject().put("ok", true).put("package_name", pkg), done)
        else fail("launch_failed", done)
    }

    private fun drawInk(args: JSONObject, done: (Boolean, JSONObject) -> Unit) {
        val frame = owner.currentFrame() ?: return fail("no_frame", done)
        val points = args.optJSONArray("points") ?: return fail("invalid_points", done)
        if (points.length() !in 1..4096) return fail("invalid_points", done)
        val text = args.optString("text").trim().takeIf { it.isNotEmpty() }
        if (text != null && (points.length() != 1 || text.length > 2000)) return fail("invalid_caption", done)
        val xy = JSONArray()
        for (i in 0 until points.length()) {
            val point = points.optJSONArray(i) ?: return fail("invalid_point", done)
            val x = point.optDouble(0, Double.NaN)
            val y = point.optDouble(1, Double.NaN)
            if (!x.isFinite() || !y.isFinite() || x !in 0.0..1000.0 || y !in 0.0..1000.0) {
                return fail("invalid_point", done)
            }
            xy.put((x * frame.first / 1000.0).roundToInt())
            xy.put((y * frame.second / 1000.0).roundToInt())
        }
        val size = args.optDouble("size", 12.0)
        if (!size.isFinite() || size <= 0.0 || size > 64.0) return fail("invalid_size", done)
        val params = JSONObject().put("xy", xy).put("size", size)
        args.optString("color").trim().takeIf { it.isNotEmpty() }?.let { params.put("color", it) }
        text?.let { params.put("text", it) }
        val ok = owner.drawInk(params, frame.first, frame.second)
        if (ok) succeed(done = done) else fail("ink_failed", done)
    }

    private fun clearInk(done: (Boolean, JSONObject) -> Unit) {
        val ok = owner.drawInk(JSONObject().put("clear", true), 1, 1)
        if (ok) succeed(done = done) else fail("clear_failed", done)
    }

    private fun announce(args: JSONObject, done: (Boolean, JSONObject) -> Unit) {
        val text = args.optString("text").trim()
        if (text.isEmpty() || text.length > 8192) return fail("invalid_text", done)
        val ok = owner.announce(text)
        if (ok) succeed(done = done) else fail("announce_failed", done)
    }

    private fun uiTree(args: JSONObject, done: (Boolean, JSONObject) -> Unit) {
        val maxNodes = args.optInt("max_nodes", 60).coerceIn(1, 120)
        val tree = UiTreeExtractor.dump(ax, maxNodes) ?: return fail("no_ui_tree", done)
        succeed(JSONObject().put("tree", tree), done)
    }
}
