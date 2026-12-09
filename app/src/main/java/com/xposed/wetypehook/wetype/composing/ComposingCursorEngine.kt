package com.xposed.wetypehook.wetype.composing

/**
 * 输入框内组词光标编辑的纯 Kotlin 状态机（零 Android/Xposed 依赖，便于全覆盖单测）。
 *
 * 职责：
 * 1. 记录每次送入宿主引擎 `WxhldApi.process_input` 的原始按键 token 序列（全拼、双拼、九宫格、五笔、笔画、英文通用）；
 * 2. 维护 EditText 内展示文本（含音节空格 `'`/` ` 及其它展示偏移）与原始 token 游标 [tokenCursor] 的双向映射；
 * 3. 在光标位于组词串中间时，把新增按键或删除转为「`reset_session` + 重放修改后 token 列表」决策，
 *    并在必要时抑制重放期间空串/中间态回调造成的界面闪烁；
 * 4. 在选词部分上屏（`PendingSelectedText` 前缀存在）后，冻结已选中文前缀；用户移动光标不打断选词，
 *    真正编辑剩余未选码时先将已选前缀 `commitText` 上屏再重放剩余码元。
 */
internal class ComposingCursorEngine {

    internal data class RawInputToken(
        val str: String,
        val aux: ByteArray? = null,
        val downStr: String? = null,
        val downAux: ByteArray? = null
    ) {
        fun copyToken(): RawInputToken = RawInputToken(
            str = str,
            aux = aux?.copyOf(),
            downStr = downStr,
            downAux = downAux?.copyOf()
        )

        fun payload(): String = extractKeyPayload(str)

        fun toReplayTokens(): List<RawInputToken> {
            val result = ArrayList<RawInputToken>(2)
            if (downStr != null) {
                result.add(RawInputToken(str = downStr, aux = downAux?.copyOf()))
            }
            result.add(RawInputToken(str = str, aux = aux?.copyOf()))
            return result
        }
    }

    private data class PendingDownToken(
        val str: String,
        val aux: ByteArray?,
        val payload: String,
        val passedThrough: Boolean
    )

    internal sealed interface InputEditDecision {
        data object Passthrough : InputEditDecision
        data object ConsumeNoOp : InputEditDecision
        data class Replay(
            val tokens: List<RawInputToken>,
            val commitSelectedPrefix: String?,
            val expectedMinMatchChars: Int
        ) : InputEditDecision
    }

    internal sealed interface SelectionEventDecision {
        data object Passthrough : SelectionEventDecision
        data class SuppressProgrammatic(
            val candidatesStart: Int,
            val candidatesEnd: Int
        ) : SelectionEventDecision

        data class MoveCursorInComposing(
            val newTokenCursor: Int,
            val snapAbsPos: Int,
            val needSnap: Boolean
        ) : SelectionEventDecision

        data object OutsideComposingReset : SelectionEventDecision
    }

    internal sealed interface SwipeCursorDecision {
        data object NotActive : SwipeCursorDecision
        data class Stepped(
            val newTokenCursor: Int,
            val targetAbsPos: Int
        ) : SwipeCursorDecision
    }

    internal enum class BatchEventFilterDecision {
        PASS_THROUGH,
        SUPPRESS_INTERMEDIATE,
        REPLAY_SETTLED
    }

    private data class ReplayExpectation(
        val sessionId: Long,
        val expectedMinMatchChars: Int,
        val expectEmpty: Boolean,
        val deadlineMs: Long
    )

    private val lock = Any()

    private var activeSessionId: Long = 0L
    private val tokens = mutableListOf<RawInputToken>()
    private val pendingDowns = mutableListOf<PendingDownToken>()
    private var tokenCursor: Int = 0
    private var pendingSelectedPrefix: String = ""
    private var lastDisplayText: String = ""
    private val boundaryOffsets = mutableListOf<Int>()

    private var candidatesStart: Int = -1
    private var candidatesEnd: Int = -1

    private var awaitingSelectSettlement: Boolean = false
    private var preSelectTokensSnapshot: List<RawInputToken> = emptyList()

    private var replayExpectation: ReplayExpectation? = null
    private var expectedEchoStart: Int = -1
    private var expectedEchoEnd: Int = -1
    private var expectedEchoDeadlineMs: Long = 0L

    fun hasActiveTokens(): Boolean = synchronized(lock) { tokens.isNotEmpty() }

    fun tokenCursor(): Int = synchronized(lock) { tokenCursor }

    fun tokenCount(): Int = synchronized(lock) { tokens.size }

    fun lastDisplayLength(): Int = synchronized(lock) { lastDisplayText.length }

    fun pendingSelectedPrefix(): String = synchronized(lock) { pendingSelectedPrefix }

    fun isMidStringCursor(): Boolean = synchronized(lock) {
        tokens.isNotEmpty() && tokenCursor < tokens.size
    }

    fun isExpectingReplaySettlement(nowMs: Long): Boolean = synchronized(lock) {
        val exp = replayExpectation ?: return@synchronized false
        if (nowMs > exp.deadlineMs) {
            replayExpectation = null
            false
        } else {
            true
        }
    }

    fun clear() = synchronized(lock) {
        clearLocked()
    }

    fun onProcessInput(
        sessionId: Long,
        str: String,
        aux: ByteArray?,
        nowMs: Long
    ): InputEditDecision = synchronized(lock) {
        if (sessionId != 0L && activeSessionId != 0L && activeSessionId != sessionId) {
            clearLocked()
        }
        if (sessionId != 0L) {
            activeSessionId = sessionId
        }

        if (str.startsWith("d ")) {
            val atTail = tokenCursor >= tokens.size && pendingSelectedPrefix.isEmpty()
            pendingDowns.add(
                PendingDownToken(
                    str = str,
                    aux = aux?.copyOf(),
                    payload = extractKeyPayload(str),
                    passedThrough = atTail
                )
            )
            return@synchronized if (atTail) {
                InputEditDecision.Passthrough
            } else {
                InputEditDecision.ConsumeNoOp
            }
        }

        if (str.startsWith("c ")) {
            val payload = extractKeyPayload(str)
            val idx = pendingDowns.indexOfLast { it.payload == payload }
                .takeIf { it >= 0 } ?: pendingDowns.lastIndex
            val matched = if (idx >= 0) pendingDowns.removeAt(idx) else null
            return@synchronized if (matched == null || matched.passedThrough) {
                InputEditDecision.Passthrough
            } else {
                InputEditDecision.ConsumeNoOp
            }
        }

        val matchedDown = if (str.startsWith("u ")) {
            val payload = extractKeyPayload(str)
            val idx = pendingDowns.indexOfLast { it.payload == payload }
                .takeIf { it >= 0 } ?: pendingDowns.lastIndex
            if (idx >= 0) pendingDowns.removeAt(idx) else null
        } else {
            null
        }

        val incoming = RawInputToken(
            str = str,
            aux = aux?.copyOf(),
            downStr = matchedDown?.str,
            downAux = matchedDown?.aux
        )

        if (tokenCursor >= tokens.size && (matchedDown == null || matchedDown.passedThrough)) {
            tokens.add(incoming)
            tokenCursor = tokens.size
            return@synchronized InputEditDecision.Passthrough
        }

        val prefixToCommit = pendingSelectedPrefix.takeIf { it.isNotEmpty() }
        if (prefixToCommit != null) {
            pendingSelectedPrefix = ""
            // 旧 candidatesStart 前移到已提交前缀之后
            if (candidatesStart >= 0) {
                candidatesStart += prefixToCommit.length
            }
            boundaryOffsets.clear()
        }

        tokens.add(tokenCursor.coerceIn(0, tokens.size), incoming)
        tokenCursor += 1
        // 光标之后及当前步的旧边界失效，重放稳定后重建
        truncateBoundariesAfterLocked(tokenCursor - 1)
        val minChars = countExpectedMatchChars(tokens)
        val replayTokens = buildReplaySequence(tokens)
        replayExpectation = ReplayExpectation(
            sessionId = activeSessionId,
            expectedMinMatchChars = minChars,
            expectEmpty = replayTokens.isEmpty(),
            deadlineMs = nowMs + REPLAY_TIMEOUT_MS
        )
        InputEditDecision.Replay(
            tokens = replayTokens,
            commitSelectedPrefix = prefixToCommit,
            expectedMinMatchChars = minChars
        )
    }

    fun onDropLast(
        sessionId: Long,
        dropN: Int,
        nowMs: Long
    ): InputEditDecision = synchronized(lock) {
        if (sessionId != 0L) {
            activeSessionId = sessionId
        }
        val count = dropN.coerceAtLeast(1)
        if (tokenCursor >= tokens.size) {
            if (tokens.isEmpty()) {
                return@synchronized InputEditDecision.Passthrough
            }
            val removeCount = count.coerceAtMost(tokens.size)
            repeat(removeCount) { tokens.removeAt(tokens.lastIndex) }
            tokenCursor = tokens.size
            truncateBoundariesAfterLocked(tokenCursor)
            return@synchronized InputEditDecision.Passthrough
        }

        if (tokenCursor <= 0) {
            // 光标已经在未选码最左侧，不误删后面的码元或无关正文
            return@synchronized if (pendingSelectedPrefix.isEmpty()) {
                InputEditDecision.ConsumeNoOp
            } else {
                InputEditDecision.Passthrough
            }
        }

        val prefixToCommit = pendingSelectedPrefix.takeIf { it.isNotEmpty() }
        if (prefixToCommit != null) {
            pendingSelectedPrefix = ""
            if (candidatesStart >= 0) {
                candidatesStart += prefixToCommit.length
            }
            boundaryOffsets.clear()
        }

        val removeCount = count.coerceAtMost(tokenCursor)
        val startIndex = tokenCursor - removeCount
        repeat(removeCount) { tokens.removeAt(startIndex) }
        tokenCursor = startIndex
        truncateBoundariesAfterLocked(tokenCursor)

        val minChars = countExpectedMatchChars(tokens)
        val replayTokens = buildReplaySequence(tokens)
        replayExpectation = ReplayExpectation(
            sessionId = activeSessionId,
            expectedMinMatchChars = minChars,
            expectEmpty = replayTokens.isEmpty(),
            deadlineMs = nowMs + REPLAY_TIMEOUT_MS
        )
        InputEditDecision.Replay(
            tokens = replayTokens,
            commitSelectedPrefix = prefixToCommit,
            expectedMinMatchChars = minChars
        )
    }

    fun onSelectCandidateStarted() = synchronized(lock) {
        preSelectTokensSnapshot = tokens.map { it.copyToken() }
        awaitingSelectSettlement = true
    }

    fun onPendingInputObserved(
        selectedPrefixText: String,
        unSelectedMatchCharCount: Int
    ) = synchronized(lock) {
        if (!awaitingSelectSettlement) return@synchronized
        awaitingSelectSettlement = false
        if (selectedPrefixText.isEmpty() && unSelectedMatchCharCount == 0) {
            clearLocked()
            return@synchronized
        }
        pendingSelectedPrefix = selectedPrefixText
        if (unSelectedMatchCharCount >= 0 && preSelectTokensSnapshot.isNotEmpty()) {
            val remaining = takeSuffixMatchingChars(preSelectTokensSnapshot, unSelectedMatchCharCount)
            tokens.clear()
            tokens.addAll(remaining)
            tokenCursor = tokens.size
            boundaryOffsets.clear()
        }
        preSelectTokensSnapshot = emptyList()
    }

    fun onResetSessionObserved() = synchronized(lock) {
        clearLocked()
    }

    fun onBatchEmitEvent(
        sessionId: Long,
        hasPendingInputEvent: Boolean,
        pendingMatchCharCount: Int,
        pendingSelectedText: String,
        hasEmitInputEvent: Boolean,
        nowMs: Long
    ): BatchEventFilterDecision = synchronized(lock) {
        val exp = replayExpectation
        if (exp != null) {
            if (nowMs > exp.deadlineMs) {
                replayExpectation = null
                return@synchronized BatchEventFilterDecision.REPLAY_SETTLED
            }
            if (exp.sessionId != 0L && sessionId != 0L && exp.sessionId != sessionId) {
                return@synchronized BatchEventFilterDecision.PASS_THROUGH
            }
            if (!hasPendingInputEvent) {
                return@synchronized BatchEventFilterDecision.SUPPRESS_INTERMEDIATE
            }
            if (exp.expectEmpty) {
                if (pendingMatchCharCount == 0 && pendingSelectedText.isEmpty()) {
                    replayExpectation = null
                    return@synchronized BatchEventFilterDecision.REPLAY_SETTLED
                }
                return@synchronized BatchEventFilterDecision.SUPPRESS_INTERMEDIATE
            }
            if (pendingMatchCharCount < exp.expectedMinMatchChars) {
                if (pendingMatchCharCount in 0..tokens.size &&
                    pendingSelectedText == pendingSelectedPrefix
                ) {
                    ensureBoundarySizeLocked()
                }
                return@synchronized BatchEventFilterDecision.SUPPRESS_INTERMEDIATE
            }
            replayExpectation = null
            if (awaitingSelectSettlement) {
                onPendingInputObserved(pendingSelectedText, pendingMatchCharCount)
            }
            return@synchronized BatchEventFilterDecision.REPLAY_SETTLED
        }

        if (hasEmitInputEvent) {
            clearLocked()
            return@synchronized BatchEventFilterDecision.PASS_THROUGH
        }

        if (hasPendingInputEvent) {
            if (awaitingSelectSettlement) {
                if (pendingMatchCharCount == 0 && pendingSelectedText.isEmpty()) {
                    clearLocked()
                    return@synchronized BatchEventFilterDecision.PASS_THROUGH
                }
                pendingSelectedPrefix = pendingSelectedText
                if (preSelectTokensSnapshot.isNotEmpty()) {
                    val remaining = takeSuffixMatchingChars(preSelectTokensSnapshot, pendingMatchCharCount)
                    tokens.clear()
                    tokens.addAll(remaining)
                    tokenCursor = tokens.size
                    boundaryOffsets.clear()
                }
                awaitingSelectSettlement = false
                preSelectTokensSnapshot = emptyList()
            } else if (pendingMatchCharCount == 0 && pendingSelectedText.isEmpty()) {
                clearLocked()
            }
        }
        BatchEventFilterDecision.PASS_THROUGH
    }

    /**
     * 当宿主将候选/拼音更新到 EditText（`setComplexComposingText`）时同步展示串与游标位置。
     * 返回应设置的相对光标偏移；返回 null 表示光标应在末尾（宿主默认行为即可）。
     */
    fun onComposingTextDisplayed(displayText: CharSequence): Int? = synchronized(lock) {
        val textStr = displayText.toString()
        if (textStr.isEmpty()) {
            lastDisplayText = ""
            boundaryOffsets.clear()
            boundaryOffsets.add(0)
            return@synchronized null
        }

        lastDisplayText = textStr
        val prefixLen = pendingSelectedPrefix.length.coerceAtMost(textStr.length)

        // 若正处于末尾顺次输入且之前境界数恰好只差 1，直接追加最新观测长度以保留全模式准确度
        if (tokens.isNotEmpty() &&
            tokenCursor == tokens.size &&
            boundaryOffsets.size == tokens.size &&
            boundaryOffsets.firstOrNull() == prefixLen &&
            (boundaryOffsets.lastOrNull() ?: 0) <= textStr.length
        ) {
            boundaryOffsets.add(textStr.length)
        } else {
            val rebuilt = buildBoundariesFromDisplay(
                displayText = textStr,
                lockedPrefixLen = prefixLen,
                tokens = tokens
            )
            boundaryOffsets.clear()
            boundaryOffsets.addAll(rebuilt)
        }

        if (tokenCursor >= tokens.size) {
            return@synchronized null
        }
        relCursorForTokenIndexLocked(tokenCursor)
    }

    fun recordProgrammaticSelection(start: Int, end: Int, nowMs: Long) = synchronized(lock) {
        expectedEchoStart = start
        expectedEchoEnd = end
        expectedEchoDeadlineMs = nowMs + SELECTION_ECHO_WINDOW_MS
    }

    fun onUpdateSelection(
        isComposingInInputBox: Boolean,
        newSelStart: Int,
        newSelEnd: Int,
        reportedCandidatesStart: Int,
        reportedCandidatesEnd: Int,
        nowMs: Long
    ): SelectionEventDecision = synchronized(lock) {
        if (reportedCandidatesStart >= 0 && reportedCandidatesEnd >= reportedCandidatesStart) {
            candidatesStart = reportedCandidatesStart
            candidatesEnd = reportedCandidatesEnd
        }

        if (expectedEchoDeadlineMs > 0L &&
            nowMs <= expectedEchoDeadlineMs &&
            newSelStart == expectedEchoStart &&
            newSelEnd == expectedEchoEnd
        ) {
            expectedEchoDeadlineMs = 0L
            return@synchronized SelectionEventDecision.SuppressProgrammatic(
                reportedCandidatesStart,
                reportedCandidatesEnd
            )
        }

        if (isExpectingReplaySettlementLocked(nowMs)) {
            return@synchronized SelectionEventDecision.SuppressProgrammatic(
                reportedCandidatesStart,
                reportedCandidatesEnd
            )
        }

        if (!isComposingInInputBox || tokens.isEmpty()) {
            return@synchronized SelectionEventDecision.Passthrough
        }

        if (newSelStart != newSelEnd ||
            reportedCandidatesStart < 0 ||
            reportedCandidatesEnd < reportedCandidatesStart
        ) {
            clearLocked()
            return@synchronized SelectionEventDecision.OutsideComposingReset
        }

        if (newSelStart !in reportedCandidatesStart..reportedCandidatesEnd) {
            clearLocked()
            return@synchronized SelectionEventDecision.OutsideComposingReset
        }

        val composingLen = reportedCandidatesEnd - reportedCandidatesStart
        val currentDisplay = lastDisplayText
        if (currentDisplay.length != composingLen) {
            // 如果宿主候选串长度与记录一致则精确映射；若暂未观测到最新文本也做安全重建
            if (currentDisplay.isEmpty()) {
                return@synchronized SelectionEventDecision.Passthrough
            }
        }
        val prefixLen = pendingSelectedPrefix.length.coerceAtMost(currentDisplay.length)
        ensureValidBoundariesLocked(currentDisplay, prefixLen)

        val relPos = (newSelStart - reportedCandidatesStart).coerceIn(0, currentDisplay.length)
        val mapped = mapDisplayPosToTokenCursor(
            relPos = relPos,
            lockedPrefixLen = prefixLen,
            boundaries = boundaryOffsets
        )
        tokenCursor = mapped

        if (relPos < prefixLen) {
            val snapAbs = reportedCandidatesStart + prefixLen
            recordProgrammaticSelectionLocked(snapAbs, snapAbs, nowMs)
            return@synchronized SelectionEventDecision.MoveCursorInComposing(
                newTokenCursor = 0,
                snapAbsPos = snapAbs,
                needSnap = true
            )
        }

        if (mapped >= tokens.size && newSelStart == reportedCandidatesEnd) {
            return@synchronized SelectionEventDecision.Passthrough
        }

        SelectionEventDecision.MoveCursorInComposing(
            newTokenCursor = mapped,
            snapAbsPos = newSelStart,
            needSnap = false
        )
    }

    fun onKeyboardSwipeStep(
        isComposingInInputBox: Boolean,
        deltaSteps: Int,
        fallbackCandidatesStart: Int,
        nowMs: Long
    ): SwipeCursorDecision = synchronized(lock) {
        if (!isComposingInInputBox || tokens.isEmpty() || deltaSteps == 0) {
            return@synchronized SwipeCursorDecision.NotActive
        }
        val candStart = if (candidatesStart >= 0) {
            candidatesStart
        } else if (fallbackCandidatesStart >= 0) {
            candidatesStart = fallbackCandidatesStart
            fallbackCandidatesStart
        } else {
            -1
        }
        if (candStart < 0) {
            return@synchronized SwipeCursorDecision.NotActive
        }

        val currentDisplay = lastDisplayText
        val prefixLen = pendingSelectedPrefix.length.coerceAtMost(currentDisplay.length)
        ensureValidBoundariesLocked(currentDisplay, prefixLen)

        val nextCursor = (tokenCursor + deltaSteps).coerceIn(0, tokens.size)
        tokenCursor = nextCursor
        val targetRel = relCursorForTokenIndexLocked(nextCursor)
        val targetAbs = candStart + targetRel
        recordProgrammaticSelectionLocked(targetAbs, targetAbs, nowMs)
        SwipeCursorDecision.Stepped(
            newTokenCursor = nextCursor,
            targetAbsPos = targetAbs
        )
    }

    private fun isExpectingReplaySettlementLocked(nowMs: Long): Boolean {
        val exp = replayExpectation ?: return false
        if (nowMs > exp.deadlineMs) {
            replayExpectation = null
            return false
        }
        return true
    }

    private fun recordProgrammaticSelectionLocked(start: Int, end: Int, nowMs: Long) {
        expectedEchoStart = start
        expectedEchoEnd = end
        expectedEchoDeadlineMs = nowMs + SELECTION_ECHO_WINDOW_MS
    }

    private fun clearLocked() {
        tokens.clear()
        pendingDowns.clear()
        tokenCursor = 0
        pendingSelectedPrefix = ""
        lastDisplayText = ""
        boundaryOffsets.clear()
        boundaryOffsets.add(0)
        candidatesStart = -1
        candidatesEnd = -1
        awaitingSelectSettlement = false
        preSelectTokensSnapshot = emptyList()
        replayExpectation = null
        expectedEchoStart = -1
        expectedEchoEnd = -1
        expectedEchoDeadlineMs = 0L
    }

    private fun truncateBoundariesAfterLocked(tokenIndex: Int) {
        val keepCount = (tokenIndex + 1).coerceIn(0, boundaryOffsets.size)
        while (boundaryOffsets.size > keepCount) {
            boundaryOffsets.removeAt(boundaryOffsets.lastIndex)
        }
    }

    private fun ensureBoundarySizeLocked() {
        if (boundaryOffsets.isEmpty()) {
            boundaryOffsets.add(pendingSelectedPrefix.length)
        }
    }

    private fun ensureValidBoundariesLocked(displayText: String, lockedPrefixLen: Int) {
        if (boundaryOffsets.size == tokens.size + 1 &&
            boundaryOffsets.firstOrNull() == lockedPrefixLen &&
            boundaryOffsets.lastOrNull() == displayText.length
        ) {
            return
        }
        val rebuilt = buildBoundariesFromDisplay(
            displayText = displayText,
            lockedPrefixLen = lockedPrefixLen,
            tokens = tokens
        )
        boundaryOffsets.clear()
        boundaryOffsets.addAll(rebuilt)
    }

    private fun relCursorForTokenIndexLocked(index: Int): Int {
        if (boundaryOffsets.size == tokens.size + 1) {
            return boundaryOffsets[index.coerceIn(0, tokens.size)]
        }
        val prefixLen = pendingSelectedPrefix.length.coerceAtMost(lastDisplayText.length)
        return (prefixLen + index).coerceIn(prefixLen, lastDisplayText.length)
    }

    internal companion object {
        private const val REPLAY_TIMEOUT_MS = 220L
        private const val SELECTION_ECHO_WINDOW_MS = 280L

        private val T9_KEY_GROUPS = setOf(
            "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz",
            "sp1", "sp2", "sp3", "sp4", "sp5"
        )

        internal fun extractKeyPayload(str: String): String =
            if (str.length >= 2 && (str.startsWith("d ") || str.startsWith("u ") || str.startsWith("c "))) {
                str.substring(2)
            } else {
                str
            }

        internal fun tokenMatchWeight(token: RawInputToken): Int {
            val payload = token.payload()
            if (isSeparatorOnlyToken(payload)) return 0
            if (payload.length <= 1 || payload.lowercase() in T9_KEY_GROUPS) return 1
            return payload.length
        }

        internal fun buildReplaySequence(tokens: List<RawInputToken>): List<RawInputToken> {
            val result = ArrayList<RawInputToken>(tokens.size * 2)
            for (token in tokens) {
                result.addAll(token.toReplayTokens())
            }
            return result
        }

        internal fun countExpectedMatchChars(tokens: List<RawInputToken>): Int =
            tokens.sumOf { tokenMatchWeight(it) }

        private fun isSeparatorOnlyToken(token: String): Boolean =
            token == "'" || token == "\"" || token == " "

        internal fun takeSuffixMatchingChars(
            previousTokens: List<RawInputToken>,
            remainingMatchChars: Int
        ): List<RawInputToken> {
            if (remainingMatchChars <= 0 || previousTokens.isEmpty()) return emptyList()
            var accumulated = 0
            var splitIndex = previousTokens.size
            for (i in previousTokens.lastIndex downTo 0) {
                val weight = tokenMatchWeight(previousTokens[i])
                if (accumulated >= remainingMatchChars && weight > 0) {
                    break
                }
                accumulated += weight
                splitIndex = i
                if (accumulated == remainingMatchChars) {
                    // 若前面紧挨一个独立分隔符 token，不应留在剩余后缀最开头
                    break
                }
            }
            return previousTokens.subList(splitIndex, previousTokens.size).map { it.copyToken() }
        }

        internal fun buildBoundariesFromDisplay(
            displayText: String,
            lockedPrefixLen: Int,
            tokens: List<RawInputToken>
        ): List<Int> {
            val prefixLen = lockedPrefixLen.coerceIn(0, displayText.length)
            val result = ArrayList<Int>(tokens.size + 1)
            result.add(prefixLen)
            if (tokens.isEmpty()) {
                return result
            }
            var sIdx = prefixLen
            for (i in tokens.indices) {
                val tok = tokens[i].payload()
                if (isSeparatorOnlyToken(tok)) {
                    if (sIdx < displayText.length && isDisplaySeparatorChar(displayText[sIdx])) {
                        sIdx++
                    }
                    result.add(sIdx.coerceIn(prefixLen, displayText.length))
                    continue
                }
                while (sIdx < displayText.length && isDisplaySeparatorChar(displayText[sIdx])) {
                    sIdx++
                }
                val step = tokenMatchWeight(tokens[i]).coerceAtLeast(1)
                sIdx = (sIdx + step).coerceAtMost(displayText.length)
                result.add(sIdx)
            }
            result[result.lastIndex] = displayText.length
            // 保证单调非降
            for (i in 1 until result.size) {
                if (result[i] < result[i - 1]) {
                    result[i] = result[i - 1]
                }
            }
            return result
        }

        internal fun mapDisplayPosToTokenCursor(
            relPos: Int,
            lockedPrefixLen: Int,
            boundaries: List<Int>
        ): Int {
            if (boundaries.size <= 1) return 0
            val clamped = relPos.coerceAtLeast(lockedPrefixLen)
            if (clamped <= boundaries.first()) return 0
            if (clamped >= boundaries.last()) return boundaries.lastIndex

            for (i in 0 until boundaries.lastIndex) {
                val start = boundaries[i]
                val end = boundaries[i + 1]
                if (clamped == start) return i
                if (clamped < end) {
                    // 例："ni |hao" 中 start=2, end=4（跳过空格 2->3 再吃掉 'h' 3->4）：
                    // 若用户点在空格后面紧邻 'h' 左侧（end - 1 = 3），对应 token 游标正是 i（'i' 后、'h' 前）
                    return if (end - start >= 2 && clamped <= end - 1) i else i + 1
                }
            }
            return boundaries.lastIndex
        }

        private fun isDisplaySeparatorChar(c: Char): Boolean =
            c == ' ' || c == '\'' || c == '"'
    }
}
