package com.geminiworkspace.pioverlay.service

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

enum class AnchorMode {
    /** Aligned to the top-right header band of Gemini's "Thinking / Agent processing" card. */
    AGENT_CARD_HEADER,
    /** Tucked directly inside the empty slot of the 👍 👎 Share Copy ⋯ [Pi] 🔊 action bar. */
    ACTION_BAR_INLINE,
    /** Aligned to the bottom-right edge of the latest visible assistant response container. */
    MESSAGE_TURN_BOTTOM,
    /** Fallback dock inside the top-right of the safe chat viewport (e.g. zero-state chat). */
    VIEWPORT_TOP_DOCK,
}

data class ViewportAnchor(
    val packageName: String,
    val isGeminiChatScreen: Boolean,
    val parentClassName: String?,
    val safeViewportRect: Rect?,
    val anchorRect: Rect?,
    /** Optional exact horizontal/vertical slot inside the action bar between `...` and `TTS`. */
    val actionBarSlotRect: Rect? = null,
    val anchorMode: AnchorMode,
    val isStreaming: Boolean,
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
 * - Assistant turn container: `assistant_robin_content_message_container` (fallback turn anchor)
 * - Streaming status: `assistant_robin_response_streaming_status_a11y`
 */
class GeminiNodeTracker {
    private var cachedChatList: AccessibilityNodeInfo? = null
    private var cachedHeader: AccessibilityNodeInfo? = null
    private var cachedFooter: AccessibilityNodeInfo? = null
    private var cachedAnchorNode: AccessibilityNodeInfo? = null
    private var cachedActionsRow: AccessibilityNodeInfo? = null
    private var cachedTtsBtn: AccessibilityNodeInfo? = null
    private var cachedAnchorMode: AnchorMode = AnchorMode.VIEWPORT_TOP_DOCK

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

        val list = cachedChatList
        if (list != null && list.refresh()) {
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
                    val slot = if (cachedAnchorMode == AnchorMode.ACTION_BAR_INLINE) {
                        computeActionBarSlot(aRect, cachedActionsRow, cachedTtsBtn, refreshBounds = true)
                    } else {
                        null
                    }
                    return ViewportAnchor(
                        packageName = pkg,
                        isGeminiChatScreen = true,
                        parentClassName = list.className?.toString(),
                        safeViewportRect = safeVp,
                        anchorRect = aRect,
                        actionBarSlotRect = slot,
                        anchorMode = cachedAnchorMode,
                        isStreaming = false,
                        isFlinging = isFlinging,
                        debugInfo = formatDebug(pkg, cachedAnchorMode, safeVp, slot ?: aRect, cached = true),
                    )
                }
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
            return ViewportAnchor(
                packageName = pkg,
                isGeminiChatScreen = false,
                parentClassName = null,
                safeViewportRect = null,
                anchorRect = null,
                actionBarSlotRect = null,
                anchorMode = AnchorMode.VIEWPORT_TOP_DOCK,
                isStreaming = false,
                isFlinging = isFlinging,
                debugInfo = "$pkg | root=null",
            )
        }

        val now = SystemClock.uptimeMillis()
        if (!forceScan && now - lastFullScanMs < 140L && cachedChatList != null) {
            val list = cachedChatList!!
            if (list.refresh()) {
                val listRect = Rect().also { list.getBoundsInScreen(it) }
                if (!listRect.isEmpty) {
                    val safeVp = computeSafeViewport(listRect, cachedHeader, cachedFooter, refreshBounds = true)
                    val aRect = cachedAnchorNode?.takeIf { it.refresh() }?.let { n ->
                        Rect().also { n.getBoundsInScreen(it) }.takeIf { !it.isEmpty }
                    }
                    val slot = if (aRect != null && cachedAnchorMode == AnchorMode.ACTION_BAR_INLINE) {
                        computeActionBarSlot(aRect, cachedActionsRow, cachedTtsBtn, refreshBounds = true)
                    } else {
                        null
                    }
                    return ViewportAnchor(
                        packageName = pkg,
                        isGeminiChatScreen = true,
                        parentClassName = list.className?.toString(),
                        safeViewportRect = safeVp,
                        anchorRect = aRect,
                        actionBarSlotRect = slot,
                        anchorMode = if (aRect != null) cachedAnchorMode else AnchorMode.VIEWPORT_TOP_DOCK,
                        isStreaming = false,
                        isFlinging = isFlinging,
                        debugInfo = formatDebug(pkg, cachedAnchorMode, safeVp, slot ?: aRect, cached = true),
                    )
                }
            }
        }

        lastFullScanMs = now

        val chatList = findFirstById(root, ID_CHAT_HISTORY_LIST)
        val chatFragment = if (chatList == null) findFirstById(root, ID_CHAT_FRAGMENT) else null
        val isGeminiChat = chatList != null || chatFragment != null

        if (!isGeminiChat) {
            clearCache()
            return ViewportAnchor(
                packageName = pkg,
                isGeminiChatScreen = false,
                parentClassName = null,
                safeViewportRect = null,
                anchorRect = null,
                actionBarSlotRect = null,
                anchorMode = AnchorMode.VIEWPORT_TOP_DOCK,
                isStreaming = false,
                isFlinging = isFlinging,
                debugInfo = "$pkg | not Gemini chat screen",
            )
        }

        val header = findFirstById(root, ID_CHAT_HEADER)
        val footer = findFirstById(root, ID_CHAT_FOOTER)
        val isStreaming = findFirstById(root, ID_STREAMING_STATUS) != null

        cachedChatList = chatList ?: chatFragment
        cachedHeader = header
        cachedFooter = footer

        val containerRect = Rect().also { (chatList ?: chatFragment)!!.getBoundsInScreen(it) }
        val safeVp = computeSafeViewport(containerRect, header, footer, refreshBounds = false)

        val agentCard = pickBottomMostVisible(root.findAccessibilityNodeInfosByViewId(ID_AGENT_PROCESSING), safeVp)
        val actionsSection = pickBottomMostVisible(root.findAccessibilityNodeInfosByViewId(ID_ACTIONS_SECTION), safeVp)

        // 1. While actively streaming/thinking, prefer the live Agent processing card header
        if (isStreaming && agentCard != null) {
            val aRect = Rect().also { agentCard.getBoundsInScreen(it) }
            cachedAnchorNode = agentCard
            cachedActionsRow = null
            cachedTtsBtn = null
            cachedAnchorMode = AnchorMode.AGENT_CARD_HEADER
            return ViewportAnchor(
                packageName = pkg,
                isGeminiChatScreen = true,
                parentClassName = chatList?.className?.toString() ?: "ChatFragment",
                safeViewportRect = safeVp,
                anchorRect = aRect,
                actionBarSlotRect = null,
                anchorMode = AnchorMode.AGENT_CARD_HEADER,
                isStreaming = true,
                isFlinging = isFlinging,
                debugInfo = formatDebug(pkg, AnchorMode.AGENT_CARD_HEADER, safeVp, aRect, cached = false),
            )
        }

        // 2. Tail anchor: tuck neatly inside the 👍 👎 Share Copy ⋯ [Pi] 🔊 action bar
        if (actionsSection != null) {
            val aRect = Rect().also { actionsSection.getBoundsInScreen(it) }
            val actionsRow = findFirstById(actionsSection, ID_ACTIONS_ROW)
            val ttsBtn = findFirstById(actionsSection, ID_ACTION_TTS_BTN)
            val slot = computeActionBarSlot(aRect, actionsRow, ttsBtn, refreshBounds = false)
            cachedAnchorNode = actionsSection
            cachedActionsRow = actionsRow
            cachedTtsBtn = ttsBtn
            cachedAnchorMode = AnchorMode.ACTION_BAR_INLINE
            return ViewportAnchor(
                packageName = pkg,
                isGeminiChatScreen = true,
                parentClassName = chatList?.className?.toString() ?: "ChatFragment",
                safeViewportRect = safeVp,
                anchorRect = aRect,
                actionBarSlotRect = slot,
                anchorMode = AnchorMode.ACTION_BAR_INLINE,
                isStreaming = isStreaming,
                isFlinging = isFlinging,
                debugInfo = formatDebug(pkg, AnchorMode.ACTION_BAR_INLINE, safeVp, slot, cached = false),
            )
        }

        // 3. Fallback to Agent processing card header if visible (e.g. collapsed thinking turn)
        if (agentCard != null) {
            val aRect = Rect().also { agentCard.getBoundsInScreen(it) }
            cachedAnchorNode = agentCard
            cachedActionsRow = null
            cachedTtsBtn = null
            cachedAnchorMode = AnchorMode.AGENT_CARD_HEADER
            return ViewportAnchor(
                packageName = pkg,
                isGeminiChatScreen = true,
                parentClassName = chatList?.className?.toString() ?: "ChatFragment",
                safeViewportRect = safeVp,
                anchorRect = aRect,
                actionBarSlotRect = null,
                anchorMode = AnchorMode.AGENT_CARD_HEADER,
                isStreaming = isStreaming,
                isFlinging = isFlinging,
                debugInfo = formatDebug(pkg, AnchorMode.AGENT_CARD_HEADER, safeVp, aRect, cached = false),
            )
        }

        // 4. Fallback to latest visible assistant response container
        val messageTurn = pickBottomMostVisible(root.findAccessibilityNodeInfosByViewId(ID_CONTENT_MESSAGE), safeVp)
        if (messageTurn != null) {
            val aRect = Rect().also { messageTurn.getBoundsInScreen(it) }
            cachedAnchorNode = messageTurn
            cachedActionsRow = null
            cachedTtsBtn = null
            cachedAnchorMode = AnchorMode.MESSAGE_TURN_BOTTOM
            return ViewportAnchor(
                packageName = pkg,
                isGeminiChatScreen = true,
                parentClassName = chatList?.className?.toString() ?: "ChatFragment",
                safeViewportRect = safeVp,
                anchorRect = aRect,
                actionBarSlotRect = null,
                anchorMode = AnchorMode.MESSAGE_TURN_BOTTOM,
                isStreaming = isStreaming,
                isFlinging = isFlinging,
                debugInfo = formatDebug(pkg, AnchorMode.MESSAGE_TURN_BOTTOM, safeVp, aRect, cached = false),
            )
        }

        // 5. Zero-state fallback
        cachedAnchorNode = null
        cachedActionsRow = null
        cachedTtsBtn = null
        cachedAnchorMode = AnchorMode.VIEWPORT_TOP_DOCK
        return ViewportAnchor(
            packageName = pkg,
            isGeminiChatScreen = true,
            parentClassName = chatList?.className?.toString() ?: "ChatFragment",
            safeViewportRect = safeVp,
            anchorRect = null,
            actionBarSlotRect = null,
            anchorMode = AnchorMode.VIEWPORT_TOP_DOCK,
            isStreaming = isStreaming,
            isFlinging = isFlinging,
            debugInfo = formatDebug(pkg, AnchorMode.VIEWPORT_TOP_DOCK, safeVp, null, cached = false),
        )
    }

    fun clearCache() {
        cachedChatList = null
        cachedHeader = null
        cachedFooter = null
        cachedAnchorNode = null
        cachedActionsRow = null
        cachedTtsBtn = null
        cachedAnchorMode = AnchorMode.VIEWPORT_TOP_DOCK
        rapidScrollCount = 0
    }

    private fun findFirstById(root: AccessibilityNodeInfo, viewId: String): AccessibilityNodeInfo? {
        return try {
            val list = root.findAccessibilityNodeInfosByViewId(viewId)
            list?.firstOrNull { it.isVisibleToUser } ?: list?.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    private fun computeActionBarSlot(
        sectionRect: Rect,
        actionsRow: AccessibilityNodeInfo?,
        ttsBtn: AccessibilityNodeInfo?,
        refreshBounds: Boolean,
    ): Rect {
        var slotLeft = sectionRect.left + (sectionRect.width() * 0.62f).toInt()
        var slotRight = sectionRect.right

        if (actionsRow != null && (!refreshBounds || actionsRow.refresh())) {
            val r = Rect().also { actionsRow.getBoundsInScreen(it) }
            if (!r.isEmpty && r.right in sectionRect.left..sectionRect.right) {
                slotLeft = r.right
            }
        }
        if (ttsBtn != null && (!refreshBounds || ttsBtn.refresh())) {
            val r = Rect().also { ttsBtn.getBoundsInScreen(it) }
            if (!r.isEmpty && r.left in sectionRect.left..sectionRect.right) {
                slotRight = r.left
            }
        }

        if (slotRight - slotLeft < 80) {
            slotLeft = (slotRight - 220).coerceAtLeast(sectionRect.left)
        }
        return Rect(slotLeft, sectionRect.top, slotRight, sectionRect.bottom)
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

    companion object {
        private const val NS = "com.google.android.googlequicksearchbox:id/"
        const val ID_CHAT_FRAGMENT = "${NS}assistant_robin_chat_fragment_container"
        const val ID_CHAT_HISTORY_LIST = "${NS}assistant_robin_chat_history_list"
        const val ID_CHAT_HEADER = "${NS}assistant_robin_chat_header_container"
        const val ID_CHAT_FOOTER = "${NS}assistant_chat_history_footer"
        const val ID_ACTIONS_SECTION = "${NS}assistant_robin_message_content_actions_section"
        const val ID_ACTIONS_ROW = "${NS}assistant_robin_message_content_actions"
        const val ID_ACTION_TTS_BTN = "${NS}assistant_robin_action_menu_tts_button"
        const val ID_AGENT_PROCESSING = "${NS}assistant_robin_agent_processing_view"
        const val ID_CONTENT_MESSAGE = "${NS}assistant_robin_content_message_container"
        const val ID_STREAMING_STATUS = "${NS}assistant_robin_response_streaming_status_a11y"
    }
}
