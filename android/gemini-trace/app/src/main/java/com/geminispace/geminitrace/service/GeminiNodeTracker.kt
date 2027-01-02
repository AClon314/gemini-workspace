package com.geminispace.geminitrace.service

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

enum class AnchorMode {
    /** Left navigation drawer is open (tablet permanent side panel or phone swipe-right drawer). */
    DRAWER_THREAD_BAR,
    /**
     * Inline Pi-style live execution console rendered in the empty whitespace canvas
     * directly below Gemini's thinking / streaming message container while responding.
     */
    STREAMING_CANVAS,
    /** Aligned to the top-right header band of Gemini's "Thinking / Agent processing" card. */
    AGENT_CARD_HEADER,
    /** Docked cleanly in the top-right of Gemini's toolbar / safe chat viewport. */
    VIEWPORT_TOP_DOCK,
}

data class ViewportAnchor(
    val packageName: String,
    val isGeminiChatScreen: Boolean,
    val parentClassName: String?,
    val safeViewportRect: Rect?,
    val anchorRect: Rect?,
    /** Open slot inside the action bar between `...` and `TTS`. */
    val actionBarSlotRect: Rect? = null,
    /** Open slot inside Gemini's top toolbar between the model title and action icons. */
    val topBarSlotRect: Rect? = null,
    /** Empty whitespace canvas below the active streaming/thinking turn down to the composer. */
    val liveCanvasRect: Rect? = null,
    /** Bounds of the left navigation drawer when open. */
    val drawerRect: Rect? = null,
    val activeThreadKey: String? = null,
    val activeThreadTitle: String? = null,
    val activeTurnHash: String? = null,
    val activePromptPreview: String? = null,
    val domSubagentCount: Int = 0,
    val anchorMode: AnchorMode,
    val isStreaming: Boolean,
    /** True when Gemini's own Stop button is visible in the accessibility tree (not merely a running MCP call). */
    val domStreaming: Boolean = false,
    /** True when the user is viewing the bottom/active streaming turn (false when scrolled up into history). */
    val isViewingActiveTurn: Boolean = true,
    val isFlinging: Boolean,
    val debugInfo: String,
)

/**
 * Tracks Gemini App's real UI DOM tree using verified viewIdResourceNames from
 * `com.google.android.googlequicksearchbox` (Robin MainActivity):
 * - Chat list: `assistant_robin_chat_history_list` (RecyclerView)
 * - Top header: `assistant_robin_chat_header_container` (defines safeTop)
 * - Bottom composer: `assistant_chat_history_footer` (defines safeBottom & tracks IME)
 * - Action bar: `assistant_robin_message_content_actions_section` (👍 👎 分享 复制 ⋯ | 🔊)
 * - Agent processing card: `assistant_robin_agent_processing_view` (live thinking card)
 * - Assistant turn container: `assistant_robin_content_message_container` (streaming/completed turn)
 * - Streaming status: `assistant_robin_response_streaming_status_a11y`
 */
class GeminiNodeTracker {
    private var cachedChatList: AccessibilityNodeInfo? = null
    private var cachedHeader: AccessibilityNodeInfo? = null
    private var cachedFooter: AccessibilityNodeInfo? = null
    private var cachedAnchorNode: AccessibilityNodeInfo? = null
    private var cachedAnchorMode: AnchorMode = AnchorMode.VIEWPORT_TOP_DOCK
    private var cachedStreaming: Boolean = false
    private var activeThreadTitle: String? = null
    private var activeThreadKey: String? = null
    private var cachedTurnHash: String? = null
    private var cachedPromptPreview: String? = null
    private var cachedDomSubagentCount: Int = 0
    private data class ObservedTurn(
        val turnHash: String,
        val promptText: String,
        var answerSnippet: String? = null,
    )

    private val observedTurns = ArrayList<ObservedTurn>()
    private var cachedTopBarSlot: Rect? = null

    fun setActiveThreadTitle(title: String?) {
        val cleaned = title?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val nextKey = "th_${fnv1a64Hex(cleaned)}"
        if (nextKey != activeThreadKey) {
            observedTurns.clear()
        }
        activeThreadTitle = cleaned
        activeThreadKey = nextKey
    }

    fun tryExtractThreadClick(source: AccessibilityNodeInfo?): String? {
        var cur: AccessibilityNodeInfo? = source
        var depth = 0
        while (cur != null && depth < 5) {
            val rid = cur.viewIdResourceName ?: ""
            if (rid.endsWith(":id/thread_item")) {
                val title = collectFirstText(cur)
                if (!title.isNullOrBlank()) {
                    setActiveThreadTitle(title)
                    return title
                }
            }
            cur = cur.parent
            depth += 1
        }
        return null
    }

    private var lastScrollEventMs: Long = 0L
    private var rapidScrollCount: Int = 0
    private var lastFullScanMs: Long = 0L

    fun onScrollEvent(
        root: AccessibilityNodeInfo?,
        pkg: String,
        hasRunningToolCall: Boolean = false,
    ): ViewportAnchor {
        val now = SystemClock.uptimeMillis()
        if (now - lastScrollEventMs < 75L) {
            rapidScrollCount += 1
        } else {
            rapidScrollCount = 0
        }
        lastScrollEventMs = now
        val isFlinging = rapidScrollCount >= 2

        val list = cachedChatList
        if (list != null && list.refresh()) {
            // If cachedStreaming was true, verify the Stop button is still visible (or a tool call is running)
            // and check whether the user scrolled up away from the bottom active turn.
            if (cachedStreaming && !hasRunningToolCall && root != null && !detectStreaming(root)) {
                cachedStreaming = false
                return refreshFromRoot(root, pkg, isFlinging = isFlinging, forceScan = true, hasRunningToolCall = hasRunningToolCall)
            }
            if (cachedStreaming && canScrollForward(list)) {
                // User scrolled up into historical turns — do a full scan so live canvas hides immediately
                return refreshFromRoot(root, pkg, isFlinging = isFlinging, forceScan = true, hasRunningToolCall = hasRunningToolCall)
            }
            val listRect = Rect().also { list.getBoundsInScreen(it) }
            if (!listRect.isEmpty) {
                val safeVp = computeSafeViewport(listRect, cachedHeader, cachedFooter, refreshBounds = true)
                val anchor = cachedAnchorNode
                val aRect = if (anchor != null && anchor.refresh()) {
                    Rect().also { anchor.getBoundsInScreen(it) }.takeIf { !it.isEmpty }
                } else {
                    null
                }
                if (aRect != null) {
                    val canvas = if (cachedAnchorMode == AnchorMode.STREAMING_CANVAS) {
                        computeLiveCanvasRect(aRect, safeVp)
                    } else {
                        null
                    }
                    val effectiveMode = if (cachedAnchorMode == AnchorMode.STREAMING_CANVAS && canvas == null) {
                        AnchorMode.AGENT_CARD_HEADER
                    } else {
                        cachedAnchorMode
                    }
                    return ViewportAnchor(
                        packageName = pkg,
                        isGeminiChatScreen = true,
                        parentClassName = list.className?.toString(),
                        safeViewportRect = safeVp,
                        anchorRect = aRect,
                        actionBarSlotRect = null,
                        topBarSlotRect = cachedTopBarSlot,
                        liveCanvasRect = canvas,
                        activeThreadKey = activeThreadKey,
                        activeThreadTitle = activeThreadTitle,
                        activeTurnHash = cachedTurnHash,
                        activePromptPreview = cachedPromptPreview,
                        domSubagentCount = cachedDomSubagentCount,
                        anchorMode = effectiveMode,
                        isStreaming = cachedStreaming,
                        isFlinging = isFlinging,
                        debugInfo = formatDebug(pkg, effectiveMode, safeVp, canvas ?: aRect, cached = true),
                    )
                }
            }
        }

        return refreshFromRoot(root, pkg, isFlinging = isFlinging, forceScan = true, hasRunningToolCall = hasRunningToolCall)
    }

    fun refreshFromRoot(
        root: AccessibilityNodeInfo?,
        pkg: String,
        isFlinging: Boolean = false,
        forceScan: Boolean = false,
        hasRunningToolCall: Boolean = false,
    ): ViewportAnchor {
        if (root == null) {
            clearCache()
            return ViewportAnchor(
                packageName = pkg,
                isGeminiChatScreen = false,
                parentClassName = null,
                safeViewportRect = null,
                anchorRect = null,
                actionBarSlotRect = null,
                topBarSlotRect = null,
                liveCanvasRect = null,
                anchorMode = AnchorMode.VIEWPORT_TOP_DOCK,
                isStreaming = false,
                isFlinging = isFlinging,
                debugInfo = "$pkg | root=null",
            )
        }

        val now = SystemClock.uptimeMillis()
        if (!forceScan && now - lastFullScanMs < 140L && cachedChatList != null) {
            if (cachedStreaming && !hasRunningToolCall && !detectStreaming(root)) {
                cachedStreaming = false
            } else {
                val list = cachedChatList!!
                if (list.refresh()) {
                    val listRect = Rect().also { list.getBoundsInScreen(it) }
                    if (!listRect.isEmpty) {
                        val safeVp = computeSafeViewport(listRect, cachedHeader, cachedFooter, refreshBounds = true)
                        val aRect = cachedAnchorNode?.takeIf { it.refresh() }?.let { n ->
                            Rect().also { n.getBoundsInScreen(it) }.takeIf { !it.isEmpty }
                        }
                        val canvas = if (aRect != null && cachedAnchorMode == AnchorMode.STREAMING_CANVAS) {
                            computeLiveCanvasRect(aRect, safeVp)
                        } else {
                            null
                        }
                        val effectiveMode = when {
                            aRect == null -> AnchorMode.VIEWPORT_TOP_DOCK
                            cachedAnchorMode == AnchorMode.STREAMING_CANVAS && canvas == null -> AnchorMode.AGENT_CARD_HEADER
                            else -> cachedAnchorMode
                        }
                        return ViewportAnchor(
                            packageName = pkg,
                            isGeminiChatScreen = true,
                            parentClassName = list.className?.toString(),
                            safeViewportRect = safeVp,
                            anchorRect = aRect,
                            actionBarSlotRect = null,
                            topBarSlotRect = cachedTopBarSlot,
                            liveCanvasRect = canvas,
                            activeThreadKey = activeThreadKey,
                            activeThreadTitle = activeThreadTitle,
                            activeTurnHash = cachedTurnHash,
                            activePromptPreview = cachedPromptPreview,
                            domSubagentCount = cachedDomSubagentCount,
                            anchorMode = effectiveMode,
                            isStreaming = cachedStreaming,
                            isFlinging = isFlinging,
                            debugInfo = formatDebug(pkg, effectiveMode, safeVp, canvas ?: aRect, cached = true),
                        )
                    }
                }
            }
        }

        lastFullScanMs = now

        val chatList = findFirstById(root, ID_CHAT_HISTORY_LIST)
        val chatFragment = if (chatList == null) findFirstById(root, ID_CHAT_FRAGMENT) else null
        val drawerNode = findFirstById(root, ID_SIDE_NAV_DRAWER)
        val drawerRect = drawerNode?.takeIf { it.isVisibleToUser }?.let { n ->
            Rect().also { n.getBoundsInScreen(it) }.takeIf { !it.isEmpty && it.width() > 260 && it.right > 260 }
        }
        val isDrawerOpen = drawerRect != null && !root.findAccessibilityNodeInfosByViewId(ID_THREAD_ITEM).isNullOrEmpty()
        val isGeminiChat = chatList != null || chatFragment != null || isDrawerOpen

        if (!isGeminiChat) {
            clearCache()
            return ViewportAnchor(
                packageName = pkg,
                isGeminiChatScreen = false,
                parentClassName = null,
                safeViewportRect = null,
                anchorRect = null,
                actionBarSlotRect = null,
                topBarSlotRect = null,
                liveCanvasRect = null,
                drawerRect = null,
                activeThreadKey = activeThreadKey,
                activeThreadTitle = activeThreadTitle,
                activeTurnHash = null,
                activePromptPreview = null,
                anchorMode = AnchorMode.VIEWPORT_TOP_DOCK,
                isStreaming = false,
                isFlinging = isFlinging,
                debugInfo = "$pkg | not Gemini chat screen",
            )
        }

        // If the left navigation drawer is open on phone (covering chat), show the Session Trace entry inside drawer
        if (isDrawerOpen && drawerRect != null && chatList == null) {
            // Try to infer an active thread title from the first visible thread item if none was clicked yet
            if (activeThreadTitle == null) {
                val firstItem = root.findAccessibilityNodeInfosByViewId(ID_THREAD_ITEM)?.firstOrNull()
                collectFirstText(firstItem)?.let { setActiveThreadTitle(it) }
            }
            return ViewportAnchor(
                packageName = pkg,
                isGeminiChatScreen = true,
                parentClassName = "SideNavDrawer",
                safeViewportRect = drawerRect,
                anchorRect = drawerRect,
                drawerRect = drawerRect,
                activeThreadKey = activeThreadKey,
                activeThreadTitle = activeThreadTitle,
                activeTurnHash = cachedTurnHash,
                activePromptPreview = cachedPromptPreview,
                domSubagentCount = cachedDomSubagentCount,
                anchorMode = AnchorMode.DRAWER_THREAD_BAR,
                isStreaming = false,
                isFlinging = isFlinging,
                debugInfo = "$pkg | DRAWER_THREAD_BAR | thread=${activeThreadTitle ?: "none"} | drawer=$drawerRect",
            )
        }

        val header = findFirstById(root, ID_CHAT_HEADER)
        val footer = findFirstById(root, ID_CHAT_FOOTER)
        val domStreaming = detectStreaming(root)
        val isStreaming = domStreaming || hasRunningToolCall

        cachedChatList = chatList ?: chatFragment
        cachedHeader = header
        cachedFooter = footer
        cachedStreaming = isStreaming

        val containerRect = Rect().also { (chatList ?: chatFragment ?: drawerNode)!!.getBoundsInScreen(it) }
        val safeVp = computeSafeViewport(containerRect, header, footer, refreshBounds = false)
        val topBarSlot = computeTopBarSlot(header)
        cachedTopBarSlot = topBarSlot

        val contentNodes = root.findAccessibilityNodeInfosByViewId(ID_CONTENT_MESSAGE)
        val contentTurn = pickBottomMostVisible(contentNodes, safeVp)
        val agentCard = pickBottomMostVisible(root.findAccessibilityNodeInfosByViewId(ID_AGENT_PROCESSING), safeVp)
        val detectedSubagents = extractDomSubagentCount(agentCard)
        if (detectedSubagents > 0) {
            cachedDomSubagentCount = maxOf(cachedDomSubagentCount, detectedSubagents)
        }
        val userMessages = root.findAccessibilityNodeInfosByViewId(ID_USER_MESSAGE_TEXT)

        val promptText = pickTurnPromptAtTopBorder(userMessages, contentNodes, safeVp)
        if (!promptText.isNullOrBlank()) {
            cachedPromptPreview = promptText.replace('\n', ' ').trim().take(120)
            val nextHash = "t_${fnv1a64Hex(promptText.trim())}"
            if (nextHash != cachedTurnHash) {
                cachedDomSubagentCount = 0
            }
            cachedTurnHash = nextHash
            if (activeThreadKey == null) {
                activeThreadTitle = cachedPromptPreview!!.take(36)
                activeThreadKey = "th_${fnv1a64Hex(activeThreadTitle!!)}"
            }
        }

        val viewingActiveTurn = isViewingActiveStreamingTurn(chatList, root, contentTurn, agentCard, safeVp)

        // 1. While actively streaming/thinking AND viewing the latest turn (not scrolled up into history):
        // render Pi Live Console in the whitespace below the active turn.
        if (isStreaming && viewingActiveTurn) {
            val activeTurn = contentTurn ?: agentCard
            if (activeTurn != null) {
                val aRect = Rect().also { activeTurn.getBoundsInScreen(it) }
                val canvas = computeLiveCanvasRect(aRect, safeVp)
                if (canvas != null) {
                    cachedAnchorNode = activeTurn
                    cachedAnchorMode = AnchorMode.STREAMING_CANVAS
                    return ViewportAnchor(
                        packageName = pkg,
                        isGeminiChatScreen = true,
                        parentClassName = chatList?.className?.toString() ?: "ChatFragment",
                        safeViewportRect = safeVp,
                        anchorRect = aRect,
                        actionBarSlotRect = null,
                        topBarSlotRect = topBarSlot,
                        liveCanvasRect = canvas,
                        drawerRect = drawerRect,
                        activeThreadKey = activeThreadKey,
                        activeThreadTitle = activeThreadTitle,
                        activeTurnHash = cachedTurnHash,
                        activePromptPreview = cachedPromptPreview,
                        domSubagentCount = cachedDomSubagentCount,
                        anchorMode = AnchorMode.STREAMING_CANVAS,
                        isStreaming = true,
                        domStreaming = domStreaming,
                        isViewingActiveTurn = true,
                        isFlinging = isFlinging,
                        debugInfo = formatDebug(pkg, AnchorMode.STREAMING_CANVAS, safeVp, canvas, cached = false),
                    )
                }
            }
            // If streaming text has filled down the screen (little whitespace left), dock cleanly on agent card header
            if (agentCard != null) {
                val aRect = Rect().also { agentCard.getBoundsInScreen(it) }
                cachedAnchorNode = agentCard
                cachedAnchorMode = AnchorMode.AGENT_CARD_HEADER
                return ViewportAnchor(
                    packageName = pkg,
                    isGeminiChatScreen = true,
                    parentClassName = chatList?.className?.toString() ?: "ChatFragment",
                    safeViewportRect = safeVp,
                    anchorRect = aRect,
                    actionBarSlotRect = null,
                    topBarSlotRect = topBarSlot,
                    liveCanvasRect = null,
                    drawerRect = drawerRect,
                    activeThreadKey = activeThreadKey,
                    activeThreadTitle = activeThreadTitle,
                    activeTurnHash = cachedTurnHash,
                    activePromptPreview = cachedPromptPreview,
                    domSubagentCount = cachedDomSubagentCount,
                    anchorMode = AnchorMode.AGENT_CARD_HEADER,
                    isStreaming = true,
                    domStreaming = domStreaming,
                    isViewingActiveTurn = true,
                    isFlinging = isFlinging,
                    debugInfo = formatDebug(pkg, AnchorMode.AGENT_CARD_HEADER, safeVp, aRect, cached = false),
                )
            }
        }

        // 2. Idle / completed turn / scrolled up into history: keep history pill docked cleanly in top-right
        cachedAnchorNode = null
        cachedAnchorMode = AnchorMode.VIEWPORT_TOP_DOCK
        return ViewportAnchor(
            packageName = pkg,
            isGeminiChatScreen = true,
            parentClassName = chatList?.className?.toString() ?: "ChatFragment",
            safeViewportRect = safeVp,
            anchorRect = null,
            actionBarSlotRect = null,
            topBarSlotRect = topBarSlot,
            liveCanvasRect = null,
            drawerRect = drawerRect,
            activeThreadKey = activeThreadKey,
            activeThreadTitle = activeThreadTitle,
            activeTurnHash = cachedTurnHash,
            activePromptPreview = cachedPromptPreview,
            domSubagentCount = cachedDomSubagentCount,
            anchorMode = AnchorMode.VIEWPORT_TOP_DOCK,
            isStreaming = isStreaming,
            domStreaming = domStreaming,
            isViewingActiveTurn = viewingActiveTurn,
            isFlinging = isFlinging,
            debugInfo = formatDebug(pkg, AnchorMode.VIEWPORT_TOP_DOCK, safeVp, topBarSlot, cached = false),
        )
    }

    fun clearCache() {
        cachedChatList = null
        cachedHeader = null
        cachedFooter = null
        cachedAnchorNode = null
        cachedAnchorMode = AnchorMode.VIEWPORT_TOP_DOCK
        cachedStreaming = false
        rapidScrollCount = 0
    }

    /**
     * Authoritative streaming detection: Gemini displays `assistant_robin_stop_icon_button_compose`
     * strictly while actively generating/thinking, and replaces it with mic/Live icons immediately
     * upon completion. Unlike `assistant_robin_response_streaming_status_a11y`, the Stop button
     * never lingers in the accessibility tree after the turn finishes.
     */
    private fun detectStreaming(root: AccessibilityNodeInfo): Boolean {
        val stopBtn = findFirstById(root, ID_STOP_BUTTON) ?: return false
        if (!stopBtn.isVisibleToUser) return false
        val r = Rect().also { stopBtn.getBoundsInScreen(it) }
        return !r.isEmpty
    }

    private fun canScrollForward(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        return try {
            node.actionList?.any {
                it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.id
            } == true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns true only when the user is currently looking at the live/latest streaming turn
     * rather than scrolled up into historical Q&A turns.
     */
    private fun isViewingActiveStreamingTurn(
        chatList: AccessibilityNodeInfo?,
        root: AccessibilityNodeInfo,
        contentTurn: AccessibilityNodeInfo?,
        agentCard: AccessibilityNodeInfo?,
        safeVp: Rect,
    ): Boolean {
        // If Gemini's live thinking/agent card is directly visible, we are on the active turn.
        if (agentCard != null) return true
        // If the chat RecyclerView can still scroll down toward newer messages, user scrolled up into history.
        if (canScrollForward(chatList)) return false
        // If the bottom-most visible content turn already has a completed 👍/👎/Copy action bar below it,
        // it is a finished historical turn, not an actively generating turn.
        if (contentTurn != null) {
            val cRect = Rect().also { contentTurn.getBoundsInScreen(it) }
            val actionBars = root.findAccessibilityNodeInfosByViewId(ID_ACTIONS_SECTION)
            if (!actionBars.isNullOrEmpty()) {
                val hasCompletedBarForTurn = actionBars.any { bar ->
                    if (!bar.isVisibleToUser) return@any false
                    val bRect = Rect().also { bar.getBoundsInScreen(it) }
                    !bRect.isEmpty &&
                        bRect.top >= cRect.bottom - 120 &&
                        bRect.top <= safeVp.bottom
                }
                if (hasCompletedBarForTurn) return false
            }
        }
        return true
    }

    private fun findFirstById(root: AccessibilityNodeInfo, viewId: String): AccessibilityNodeInfo? {
        return try {
            val list = root.findAccessibilityNodeInfosByViewId(viewId)
            list?.firstOrNull { it.isVisibleToUser } ?: list?.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Computes the available empty whitespace below the active streaming/thinking turn
     * down to the bottom composer. Returns null if fewer than 200px remain.
     */
    private fun computeLiveCanvasRect(activeTurnRect: Rect, safeVp: Rect): Rect? {
        val top = maxOf(activeTurnRect.bottom + 4, safeVp.top + 8)
        val bottom = safeVp.bottom - 16
        if (bottom - top < 200) return null
        val left = activeTurnRect.left.coerceAtLeast(safeVp.left + 24)
        val right = activeTurnRect.right.coerceAtMost(safeVp.right - 24)
        if (right - left < 300) return null
        return Rect(left, top, right, bottom)
    }

    /**
     * Dynamically locates the empty horizontal band in Gemini's TopBar between the left title
     * (e.g. "Gemini Neon" / "Helium 高") and the right icons ("发起新对话" / "更多选项") so the
     * top-docked pill never overlaps AI answer text or toolbar buttons.
     */
    private fun computeTopBarSlot(header: AccessibilityNodeInfo?): Rect? {
        if (header == null) return null
        val hRect = Rect().also { header.getBoundsInScreen(it) }
        if (hRect.isEmpty || hRect.width() < 400 || hRect.height() < 80) return null
        // Reject mid-transition off-screen header bounds during app switch animations
        if (hRect.top < -20 || hRect.left < -40) return null

        val midX = hRect.centerX()
        var leftEdge = hRect.left + (hRect.width() * 0.42f).toInt()
        var rightEdge = hRect.right - 140
        var btnTop = hRect.bottom - 117
        var btnBottom = hRect.bottom - 46

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(header)
        var visited = 0
        while (queue.isNotEmpty() && visited < 60) {
            val n = queue.removeFirst()
            visited += 1
            val hasLabel = !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank()
            if (hasLabel && n.isVisibleToUser) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (!r.isEmpty && r.width() < hRect.width() * 0.6f && r.height() in 24..140) {
                    btnTop = r.top
                    btnBottom = r.bottom
                    if (r.centerX() < midX) {
                        leftEdge = maxOf(leftEdge, r.right + 16)
                    } else {
                        rightEdge = minOf(rightEdge, r.left - 16)
                    }
                }
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.addLast(it) }
            }
        }

        if (rightEdge - leftEdge < 120) return null
        return Rect(leftEdge, btnTop, rightEdge, btnBottom)
    }

    private fun computeSafeViewport(
        listRect: Rect,
        header: AccessibilityNodeInfo?,
        footer: AccessibilityNodeInfo?,
        refreshBounds: Boolean = true,
    ): Rect {
        var top = listRect.top
        var bottom = listRect.bottom

        if (header != null && (!refreshBounds || header.refresh())) {
            val hRect = Rect().also { header.getBoundsInScreen(it) }
            if (!hRect.isEmpty && hRect.bottom in (listRect.top + 1) until listRect.bottom) {
                top = maxOf(top, hRect.bottom)
            }
        }
        if (footer != null && (!refreshBounds || footer.refresh())) {
            val fRect = Rect().also { footer.getBoundsInScreen(it) }
            if (!fRect.isEmpty && fRect.top in (top + 1)..listRect.bottom) {
                bottom = minOf(bottom, fRect.top)
            }
        }

        if (bottom <= top + 40) {
            return Rect(listRect)
        }
        return Rect(listRect.left, top, listRect.right, bottom)
    }

    private fun pickBottomMostVisible(
        candidates: List<AccessibilityNodeInfo>?,
        safeVp: Rect,
    ): AccessibilityNodeInfo? {
        if (candidates.isNullOrEmpty()) return null
        var best: AccessibilityNodeInfo? = null
        var bestBottom = Int.MIN_VALUE
        for (node in candidates) {
            if (!node.isVisibleToUser) continue
            val r = Rect().also { node.getBoundsInScreen(it) }
            if (r.isEmpty || r.height() < 32) continue
            if (r.bottom <= safeVp.top || r.top >= safeVp.bottom) continue
            if (r.bottom > bestBottom) {
                bestBottom = r.bottom
                best = node
            }
        }
        return best
    }

    private fun formatDebug(
        pkg: String,
        mode: AnchorMode,
        safeVp: Rect?,
        aRect: Rect?,
        cached: Boolean,
    ): String {
        val vpStr = safeVp?.let { "[${it.left},${it.top}-${it.right},${it.bottom}]" } ?: "none"
        val aStr = aRect?.let { "[${it.left},${it.top}-${it.right},${it.bottom}]" } ?: "none"
        return "$pkg | ${mode.name}(${if (cached) "hit" else "scan"}) | safeVp=$vpStr | anchor=$aStr"
    }

    /**
     * Resolves which Q&A turn currently intersects the top bar's bottom border (`safeVp.top`).
     *
     * Rules:
     * 1. Pick the bottom-most user prompt whose top is at or above `safeVp.top + 32px`
     *    (including prompts that have scrolled above the top bar while their answer is still crossing it).
     * 2. If RecyclerView already recycled that turn's user prompt off the top while its answer container
     *    is still crossing `safeVp.top`, match the answer snippet or step back from the next visible prompt
     *    using `observedTurns`, rather than jumping prematurely to a turn below the border.
     * 3. If no content crosses `safeVp.top` (e.g. top of chat), pick the top-most visible user prompt.
     */
    private fun pickTurnPromptAtTopBorder(
        userNodes: List<AccessibilityNodeInfo>?,
        contentNodes: List<AccessibilityNodeInfo>?,
        safeVp: Rect,
    ): String? {
        val borderY = safeVp.top
        val tolerancePx = 32

        val prompts = ArrayList<Pair<Rect, String>>()
        if (!userNodes.isNullOrEmpty()) {
            for (n in userNodes) {
                val text = n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.isEmpty) continue
                prompts.add(r to text)
            }
            prompts.sortBy { it.first.top }
        }

        val contents = ArrayList<Pair<Rect, AccessibilityNodeInfo>>()
        if (!contentNodes.isNullOrEmpty()) {
            for (n in contentNodes) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.isEmpty || r.height() < 24) continue
                contents.add(r to n)
            }
            contents.sortBy { it.first.top }
        }

        // Record observed turns & prompt->answer associations in vertical order
        for (i in prompts.indices) {
            val (pRect, pText) = prompts[i]
            val nextPromptTop = prompts.getOrNull(i + 1)?.first?.top ?: Int.MAX_VALUE
            val matchingContent = contents.firstOrNull { (cRect, _) ->
                cRect.top >= pRect.top - 24 && cRect.top < nextPromptTop - 16
            }
            val snippet = matchingContent?.second?.let { extractAnswerSnippet(it) }
            recordObservedTurn(pText, snippet, beforePromptText = prompts.getOrNull(i + 1)?.second)
        }

        // 1. Bottom-most user prompt whose top has reached or passed the top bar's bottom border
        val activeAtOrAboveBorder = prompts.lastOrNull { (r, _) -> r.top <= borderY + tolerancePx }
        if (activeAtOrAboveBorder != null) {
            return activeAtOrAboveBorder.second
        }

        // 2. No prompt at/above border: check if an answer block is crossing the top border
        val crossingContent = contents.firstOrNull { (r, _) ->
            r.top <= borderY + tolerancePx && r.bottom > borderY
        }
        if (crossingContent != null) {
            val snippet = extractAnswerSnippet(crossingContent.second)
            if (snippet != null) {
                observedTurns.firstOrNull { it.answerSnippet == snippet }?.let { return it.promptText }
            }
            val firstBelowPrompt = prompts.firstOrNull { (r, _) -> r.top >= crossingContent.first.bottom - 48 }
            if (firstBelowPrompt != null) {
                val nextHash = "t_${fnv1a64Hex(firstBelowPrompt.second)}"
                val idx = observedTurns.indexOfFirst { it.turnHash == nextHash }
                if (idx > 0) {
                    return observedTurns[idx - 1].promptText
                }
            }
            // Don't prematurely switch to a prompt that is still below this answer
            return null
        }

        // 3. Top of conversation (first prompt starts below border)
        return prompts.firstOrNull { (r, _) -> r.top < safeVp.bottom }?.second
    }

    private fun recordObservedTurn(promptText: String, answerSnippet: String?, beforePromptText: String?) {
        val hash = "t_${fnv1a64Hex(promptText)}"
        val existingIdx = observedTurns.indexOfFirst { it.turnHash == hash }
        if (existingIdx >= 0) {
            if (!answerSnippet.isNullOrBlank() && observedTurns[existingIdx].answerSnippet.isNullOrBlank()) {
                observedTurns[existingIdx].answerSnippet = answerSnippet
            }
            return
        }
        val entry = ObservedTurn(hash, promptText, answerSnippet)
        if (beforePromptText != null) {
            val nextHash = "t_${fnv1a64Hex(beforePromptText)}"
            val nextIdx = observedTurns.indexOfFirst { it.turnHash == nextHash }
            if (nextIdx >= 0) {
                observedTurns.add(nextIdx, entry)
                trimObservedTurns()
                return
            }
        }
        observedTurns.add(entry)
        trimObservedTurns()
    }

    private fun trimObservedTurns() {
        while (observedTurns.size > 60) {
            observedTurns.removeAt(0)
        }
    }

    private fun extractAnswerSnippet(node: AccessibilityNodeInfo): String? {
        val parts = ArrayList<String>()
        collectTexts(node, parts, maxNodes = 12)
        return parts.joinToString(" ").replace(Regex("\\s+"), " ").trim().take(80).takeIf { it.length >= 8 }
    }

    private fun collectFirstText(node: AccessibilityNodeInfo?): String? {
        if (node == null) return null
        val own = node.text?.toString()?.trim()
        if (!own.isNullOrEmpty()) return own
        for (i in 0 until node.childCount) {
            val childText = collectFirstText(node.getChild(i))
            if (!childText.isNullOrEmpty()) return childText
        }
        return null
    }

    private fun fnv1a64Hex(input: String): String {
        var hash = -0x340d631b7bdddcdbL
        val prime = 0x100000001b3L
        for (b in input.toByteArray(Charsets.UTF_8)) {
            hash = (hash xor (b.toLong() and 0xffL)) * prime
        }
        return java.lang.Long.toUnsignedString(hash, 16).padStart(16, '0')
    }

    companion object {
        private const val NS = "com.google.android.googlequicksearchbox:id/"
        const val ID_CHAT_FRAGMENT = "${NS}assistant_robin_chat_fragment_container"
        const val ID_CHAT_HISTORY_LIST = "${NS}assistant_robin_chat_history_list"
        const val ID_CHAT_HEADER = "${NS}assistant_robin_chat_header_container"
        const val ID_CHAT_FOOTER = "${NS}assistant_chat_history_footer"
        const val ID_SIDE_NAV_DRAWER = "${NS}assistant_robin_side_nav_host_drawer_container"
        const val ID_THREAD_ITEM = "${NS}thread_item"
        const val ID_USER_MESSAGE_TEXT = "${NS}assistant_robin_user_message_text"
        const val ID_ACTIONS_SECTION = "${NS}assistant_robin_message_content_actions_section"
        const val ID_AGENT_PROCESSING = "${NS}assistant_robin_agent_processing_view"
        const val ID_CONTENT_MESSAGE = "${NS}assistant_robin_content_message_container"
        const val ID_STREAMING_STATUS = "${NS}assistant_robin_response_streaming_status_a11y"
        const val ID_STOP_BUTTON = "${NS}assistant_robin_stop_icon_button_compose"
    }

    private val subagentCountRegex = Regex("(\\d+)\\s*(?:个?子代理|sub[- ]?agents?|agents?)", RegexOption.IGNORE_CASE)

    /**
     * Attempts real subagent count detection from Gemini's `assistant_robin_agent_processing_view`
     * accessibility subtree (explicit count text or multiple distinct agent/task rows).
     * Returns 0 when Gemini only exposes a single generic status line (e.g. "正在深入思考").
     */
    private fun extractDomSubagentCount(agentCard: AccessibilityNodeInfo?): Int {
        if (agentCard == null) return 0
        val texts = ArrayList<String>()
        collectTexts(agentCard, texts, maxNodes = 48)
        for (t in texts) {
            val match = subagentCountRegex.find(t)
            if (match != null) {
                val n = match.groupValues[1].toIntOrNull()
                if (n != null && n > 0) return n
            }
        }
        val agentLikeRows = texts.filter { t ->
            val lower = t.lowercase()
            t.length >= 4 &&
                t != "正在深入思考" &&
                t != "Thinking" &&
                (lower.contains("agent") || t.contains("代理") || t.contains("研究员") || t.contains("任务"))
        }.distinct()
        return if (agentLikeRows.size >= 2) agentLikeRows.size else 0
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, out: MutableList<String>, maxNodes: Int) {
        if (node == null || out.size >= maxNodes) return
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= maxNodes) break
            collectTexts(node.getChild(i), out, maxNodes)
        }
    }
}
