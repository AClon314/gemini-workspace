package com.geminiworkspace.pioverlay.service

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

data class ViewportAnchor(
    val packageName: String,
    val parentClassName: String?,
    val parentRect: Rect?,
    val anchorRect: Rect?,
    val isFlinging: Boolean,
    val debugInfo: String,
)

/**
 * Tracks the primary scrollable conversation container and latest response anchor node
 * inside the Gemini APK. Caches located AccessibilityNodeInfo references and uses
 * node.refresh() during scroll events instead of re-traversing the whole view hierarchy.
 */
class GeminiNodeTracker {
    private var cachedScrollParent: AccessibilityNodeInfo? = null
    private var cachedAnchorNode: AccessibilityNodeInfo? = null
    private var lastScrollEventMs: Long = 0L
    private var rapidScrollCount: Int = 0
    private var lastFullScanMs: Long = 0L

    fun onScrollEvent(root: AccessibilityNodeInfo?, pkg: String): ViewportAnchor {
        val now = SystemClock.uptimeMillis()
        if (now - lastScrollEventMs < 75L) {
            rapidScrollCount += 1
        } else {
            rapidScrollCount = 0
        }
        lastScrollEventMs = now
        val isFlinging = rapidScrollCount >= 2

        // Fast path: refresh cached nodes without walking the tree
        val parent = cachedScrollParent
        val anchor = cachedAnchorNode
        if (parent != null && parent.refresh()) {
            val pRect = Rect().also { parent.getBoundsInScreen(it) }
            val aRect = if (anchor != null && anchor.refresh()) {
                Rect().also { anchor.getBoundsInScreen(it) }
            } else {
                // Re-pick last visible child inside cached scrollable container
                val picked = pickLatestAnchorChild(parent, pRect)
                replaceAnchor(picked)
                picked?.let { n -> Rect().also { n.getBoundsInScreen(it) } }
            }
            if (!pRect.isEmpty) {
                return ViewportAnchor(
                    packageName = pkg,
                    parentClassName = parent.className?.toString(),
                    parentRect = pRect,
                    anchorRect = aRect?.takeIf { !it.isEmpty },
                    isFlinging = isFlinging,
                    debugInfo = formatDebug(pkg, parent.className?.toString(), pRect, aRect, cached = true),
                )
            }
        }

        return refreshFromRoot(root, pkg, isFlinging = isFlinging, forceScan = true)
    }

    fun refreshFromRoot(
        root: AccessibilityNodeInfo?,
        pkg: String,
        isFlinging: Boolean = false,
        forceScan: Boolean = false,
    ): ViewportAnchor {
        if (root == null) {
            clearCache()
            return ViewportAnchor(pkg, null, null, null, isFlinging, "$pkg · root=null")
        }

        val now = SystemClock.uptimeMillis()
        if (!forceScan && now - lastFullScanMs < 180L && cachedScrollParent != null) {
            val parent = cachedScrollParent!!
            if (parent.refresh()) {
                val pRect = Rect().also { parent.getBoundsInScreen(it) }
                val aRect = cachedAnchorNode?.takeIf { it.refresh() }?.let { n ->
                    Rect().also { n.getBoundsInScreen(it) }
                }
                if (!pRect.isEmpty) {
                    return ViewportAnchor(
                        packageName = pkg,
                        parentClassName = parent.className?.toString(),
                        parentRect = pRect,
                        anchorRect = aRect?.takeIf { !it.isEmpty },
                        isFlinging = isFlinging,
                        debugInfo = formatDebug(pkg, parent.className?.toString(), pRect, aRect, cached = true),
                    )
                }
            }
        }

        lastFullScanMs = now
        val bestScrollable = findPrimaryScrollContainer(root)
        replaceParent(bestScrollable)

        if (bestScrollable == null) {
            replaceAnchor(null)
            return ViewportAnchor(pkg, null, null, null, isFlinging, "$pkg · no scrollable container")
        }

        val pRect = Rect().also { bestScrollable.getBoundsInScreen(it) }
        val anchor = pickLatestAnchorChild(bestScrollable, pRect)
        replaceAnchor(anchor)
        val aRect = anchor?.let { n -> Rect().also { n.getBoundsInScreen(it) } }?.takeIf { !it.isEmpty }

        return ViewportAnchor(
            packageName = pkg,
            parentClassName = bestScrollable.className?.toString(),
            parentRect = pRect.takeIf { !it.isEmpty },
            anchorRect = aRect,
            isFlinging = isFlinging,
            debugInfo = formatDebug(pkg, bestScrollable.className?.toString(), pRect, aRect, cached = false),
        )
    }

    fun clearCache() {
        replaceParent(null)
        replaceAnchor(null)
        rapidScrollCount = 0
    }

    private fun replaceParent(next: AccessibilityNodeInfo?) {
        if (cachedScrollParent === next) return
        cachedScrollParent = next
    }

    private fun replaceAnchor(next: AccessibilityNodeInfo?) {
        if (cachedAnchorNode === next) return
        cachedAnchorNode = next
    }

    /**
     * BFS for the largest visible scrollable container (RecyclerView / ScrollView / Compose LazyColumn).
     */
    private fun findPrimaryScrollContainer(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0L
        var visited = 0

        while (queue.isNotEmpty() && visited < 220) {
            val node = queue.removeFirst()
            visited += 1

            val cls = node.className?.toString() ?: ""
            val isScrollableContainer = node.isScrollable ||
                cls.contains("RecyclerView", ignoreCase = true) ||
                cls.contains("ScrollView", ignoreCase = true)

            if (isScrollableContainer && node.isVisibleToUser) {
                val rect = Rect().also { node.getBoundsInScreen(it) }
                val area = rect.width().toLong() * rect.height().toLong()
                // Ignore tiny horizontal carousels; pick the main vertical chat scroller
                if (rect.height() > 260 && rect.width() > 240 && area > bestArea) {
                    best = node
                    bestArea = area
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                val child = node.getChild(i) ?: continue
                queue.addLast(child)
            }
        }
        return best
    }

    /**
     * Picks the bottom-most visible direct child (typically the latest conversation turn)
     * inside the scrollable container so the pseudo-overlay can anchor to its bottom edge.
     */
    private fun pickLatestAnchorChild(
        parent: AccessibilityNodeInfo,
        parentRect: Rect,
    ): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestBottom = Int.MIN_VALUE
        val count = parent.childCount
        for (i in count - 1 downTo 0) {
            val child = parent.getChild(i) ?: continue
            if (!child.isVisibleToUser) continue
            val r = Rect().also { child.getBoundsInScreen(it) }
            if (r.isEmpty || r.height() < 24) continue
            if (r.bottom <= parentRect.top || r.top >= parentRect.bottom) continue
            if (r.bottom > bestBottom) {
                bestBottom = r.bottom
                best = child
            }
        }
        return best
    }

    private fun formatDebug(
        pkg: String,
        parentClass: String?,
        pRect: Rect?,
        aRect: Rect?,
        cached: Boolean,
    ): String {
        val shortCls = parentClass?.substringAfterLast('.') ?: "none"
        val pStr = pRect?.let { "[${it.left},${it.top}-${it.right},${it.bottom}]" } ?: "none"
        val aStr = aRect?.let { "[${it.left},${it.top}-${it.right},${it.bottom}]" } ?: "none"
        return "$pkg | $shortCls(${if (cached) "hit" else "scan"}) | vp=$pStr | anchor=$aStr"
    }
}
