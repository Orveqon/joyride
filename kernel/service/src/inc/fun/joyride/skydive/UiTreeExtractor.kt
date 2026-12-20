package inc.`fun`.joyride.skydive

import android.graphics.Rect
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo

/** Compacts the focused window's AccessibilityNodeInfo tree into text with normalized 0..1000 bounds. */
internal object UiTreeExtractor {
    private const val MAX_CHARS = 7_000

    fun dump(ax: SkydiveWindows, maxNodes: Int = 60): String? {
        val root = ax.treeRoot() ?: return null
        val bounds = ax.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
            ?: Rect(0, 0, 1, 1)
        val width = bounds.width().coerceAtLeast(1)
        val height = bounds.height().coerceAtLeast(1)
        val limit = maxNodes.coerceIn(1, 120)
        val out = StringBuilder("UI tree (bounds are x1,y1,x2,y2 normalized 0..1000):\n")
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var printed = 0
        var visited = 0
        while (queue.isNotEmpty() && printed < limit && visited < 600 && out.length < MAX_CHARS) {
            val node = queue.removeFirst()
            visited++
            val screen = Rect()
            node.getBoundsInScreen(screen)
            val sensitive = node.isPassword || (node.isEditable && SkydiveEditor.sensitive(node.inputType))
            val label = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val description = node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val viewId = node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
            val className = node.className?.toString()?.substringAfterLast('.')?.ifBlank { "Node" } ?: "Node"
            val flags = buildList {
                if (node.isClickable) add("click")
                if (node.isEditable) add("edit")
                if (node.isScrollable) add("scroll")
                if (node.isCheckable) add(if (node.isChecked) "checked" else "checkable")
                if (!node.isEnabled) add("disabled")
            }
            if (sensitive || label != null || description != null || viewId != null || flags.isNotEmpty()) {
                out.append('[').append(printed++).append("] ").append(className)
                if (sensitive) {
                    out.append(" <sensitive>")
                } else {
                    if (label != null) out.append(" \"").append(clean(label)).append('"')
                    if (description != null && description != label) {
                        out.append(" desc=\"").append(clean(description)).append('"')
                    }
                    if (viewId != null) out.append(" id=").append(viewId)
                    out.append(" bounds=")
                        .append(normalize(screen.left, width)).append(',')
                        .append(normalize(screen.top, height)).append(',')
                        .append(normalize(screen.right, width)).append(',')
                        .append(normalize(screen.bottom, height))
                    if (flags.isNotEmpty()) out.append(' ').append(flags.joinToString(","))
                }
                out.append('\n')
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
        }
        return out.toString().trimEnd().takeIf { it.contains('\n') }
    }

    private fun normalize(value: Int, size: Int) = (value.toLong() * 1000 / size).toInt().coerceIn(0, 1000)

    private fun clean(value: String) = value.replace('\n', ' ').replace('"', '\'').take(100)
}
