package com.autocoin.assistant.perception

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.autocoin.assistant.core.Box
import com.autocoin.assistant.core.Candidate
import com.autocoin.assistant.core.MarkSelector
import com.autocoin.assistant.model.NodeStats

/**
 * 遍历所有交互窗口（弹窗常在单独窗口里），收集候选元素与统计数据。
 * 候选 = 可点击节点 + 像关闭按钮的节点 + 带文字的节点。
 * 第 1 轮真机调研：喜番福利页的“去观看”等按钮本身不可点击，但文字节点存在，所以文字节点也要进清单。
 */
object NodeCollector {
    class Result(
        val candidates: List<Candidate>,
        val nodes: List<AccessibilityNodeInfo>,
        val stats: NodeStats,
    )

    private const val MAX_NODES = 4000
    private const val MAX_DEPTH = 80
    private val CLOSE_ID = Regex("close|skip|dismiss|cancel", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("\\s+")

    fun collect(svc: AccessibilityService): Result {
        val roots = ArrayList<AccessibilityNodeInfo>()
        val windows = runCatching { svc.windows }.getOrDefault(emptyList())
        for (w in windows) {
            when (w.type) {
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                AccessibilityWindowInfo.TYPE_INPUT_METHOD,
                AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> continue
            }
            val root = w.root ?: continue
            // 状态栏、导航栏属于系统界面窗口，不参与标号
            if (w.type == AccessibilityWindowInfo.TYPE_SYSTEM && root.packageName?.toString() == "com.android.systemui") continue
            roots += root
        }
        if (roots.isEmpty()) svc.rootInActiveWindow?.let { roots += it }

        val cands = ArrayList<Candidate>()
        val nodes = ArrayList<AccessibilityNodeInfo>()
        var total = 0
        var text = 0
        var interactiveCount = 0
        var web = false
        var truncated = false
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        roots.asReversed().forEach { stack.addLast(it to 0) }
        val rect = Rect()

        while (stack.isNotEmpty()) {
            if (total >= MAX_NODES) {
                truncated = true
                break
            }
            val (node, depth) = stack.removeLast()
            if (!node.isVisibleToUser) continue
            total++
            val own = ownLabel(node)
            if (!node.text.isNullOrBlank()) text++
            val cls = node.className?.toString().orEmpty()
            if (cls.contains("WebView")) web = true
            val interactive = node.isClickable || node.isLongClickable || node.isCheckable
            if (interactive) interactiveCount++
            val idName = node.viewIdResourceName?.substringAfter(":id/").orEmpty()
            val closeLike = MarkSelector.CLOSE_HINT.containsMatchIn(own) || CLOSE_ID.containsMatchIn(idName)

            if (interactive || closeLike || own.isNotEmpty()) {
                node.getBoundsInScreen(rect)
                var label = own.ifEmpty { if (interactive) descendantText(node) else "" }
                if (label.isEmpty() && idName.isNotEmpty()) label = "[id:$idName]"
                cands += Candidate(
                    box = Box(rect.left, rect.top, rect.right, rect.bottom),
                    label = label.take(40),
                    cls = cls.substringAfterLast('.'),
                    interactive = interactive,
                    ref = nodes.size,
                )
                nodes += node
            }
            if (depth < MAX_DEPTH) {
                for (i in node.childCount - 1 downTo 0) {
                    node.getChild(i)?.let { stack.addLast(it to depth + 1) }
                }
            }
        }
        return Result(cands, nodes, NodeStats(total, text, interactiveCount, web, roots.size, truncated))
    }

    /** 一个命中文字的节点（用于本地找按钮：强行停止、确定）。 */
    class Hit(val node: AccessibilityNodeInfo, val label: String, val box: Box, val enabled: Boolean, val pkg: String)

    private fun roots(svc: AccessibilityService): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        for (w in runCatching { svc.windows }.getOrDefault(emptyList())) {
            if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY || w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            w.root?.let { out += it }
        }
        if (out.isEmpty()) svc.rootInActiveWindow?.let { out += it }
        return out
    }

    /**
     * 轻量遍历：只取可见节点的文字（等待时每 0.5 秒读倒计时用，不截图）。
     * 服务没订阅“内容变化”事件（视频广告里这类事件极多），系统的节点缓存不会自动更新，
     * 所以读之前先清缓存（Android 14+）；更早的系统逐个节点 refresh。
     */
    fun texts(svc: AccessibilityService, maxNodes: Int = 1500): List<String> {
        val modern = Build.VERSION.SDK_INT >= 34
        if (modern) runCatching { svc.clearCache() }
        val out = ArrayList<String>()
        walk(svc, maxNodes) { n, _ ->
            if (!modern) runCatching { n.refresh() }
            ownLabel(n).takeIf { it.isNotEmpty() }?.let { out += it }
        }
        return out
    }

    /** 找文字与 [words] 之一完全相同（忽略空格与大小写）的可见节点。 */
    fun find(svc: AccessibilityService, words: Collection<String>, maxNodes: Int = 2000): List<Hit> {
        if (Build.VERSION.SDK_INT >= 34) runCatching { svc.clearCache() }
        val want = words.map { it.replace(" ", "").lowercase() }.toSet()
        val out = ArrayList<Hit>()
        val rect = Rect()
        walk(svc, maxNodes) { n, _ ->
            val l = ownLabel(n)
            if (l.isNotEmpty() && l.replace(" ", "").lowercase() in want) {
                n.getBoundsInScreen(rect)
                out += Hit(n, l, Box(rect.left, rect.top, rect.right, rect.bottom), enabledOf(n), n.packageName?.toString().orEmpty())
            }
        }
        return out
    }

    /** 文字节点常在按钮里面：按钮灰掉时文字节点自己仍报 enabled，所以看最近的可点击祖先。 */
    private fun enabledOf(n: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = n
        repeat(4) {
            val c = cur ?: return n.isEnabled
            if (c.isClickable || !c.isEnabled) return c.isEnabled
            cur = c.parent
        }
        return n.isEnabled
    }

    private inline fun walk(svc: AccessibilityService, maxNodes: Int, f: (AccessibilityNodeInfo, Int) -> Unit) {
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        roots(svc).asReversed().forEach { stack.addLast(it to 0) }
        var total = 0
        while (stack.isNotEmpty() && total < maxNodes) {
            val (node, depth) = stack.removeLast()
            if (!node.isVisibleToUser) continue
            total++
            f(node, depth)
            if (depth < MAX_DEPTH) for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it to depth + 1) }
        }
    }

    fun ownLabel(n: AccessibilityNodeInfo): String {
        val raw = n.text?.toString()?.takeIf { it.isNotBlank() }
            ?: n.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            ?: n.hintText?.toString()?.takeIf { it.isNotBlank() }
            ?: ""
        return raw.replace(SPACES, " ").trim()
    }

    /** 可点击容器本身没文字时，取最多两个子孙节点的文字作为标签。 */
    private fun descendantText(node: AccessibilityNodeInfo): String {
        val out = ArrayList<String>()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        for (i in 0 until node.childCount) node.getChild(i)?.let { queue.addLast(it to 1) }
        var visited = 0
        while (queue.isNotEmpty() && out.size < 2 && visited < 40) {
            val (n, d) = queue.removeFirst()
            visited++
            val l = ownLabel(n)
            if (l.isNotEmpty()) out += l
            if (d < 4) for (i in 0 until n.childCount) n.getChild(i)?.let { queue.addLast(it to d + 1) }
        }
        return out.joinToString(" ")
    }
}
