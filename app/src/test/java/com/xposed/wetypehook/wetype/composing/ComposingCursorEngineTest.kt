package com.xposed.wetypehook.wetype.composing

import com.xposed.wetypehook.wetype.composing.ComposingCursorEngine.BatchEventFilterDecision
import com.xposed.wetypehook.wetype.composing.ComposingCursorEngine.InputEditDecision
import com.xposed.wetypehook.wetype.composing.ComposingCursorEngine.SelectionEventDecision
import com.xposed.wetypehook.wetype.composing.ComposingCursorEngine.SwipeCursorDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposingCursorEngineTest {

    private val sessionId = 1001L

    private fun typeTokens(engine: ComposingCursorEngine, vararg inputs: Pair<String, String>) {
        inputs.forEachIndexed { idx, (tok, displayAfter) ->
            val decision = engine.onProcessInput(sessionId, tok, null, nowMs = (idx + 1) * 10L)
            assertEquals(InputEditDecision.Passthrough, decision)
            assertNull(engine.onComposingTextDisplayed(displayAfter))
        }
    }

    @Test
    fun qwertyMidStringInsertAndDeleteProducesOrderedReplayAndCursorRestore() {
        val engine = ComposingCursorEngine()
        typeTokens(
            engine,
            "n" to "n",
            "i" to "ni",
            "h" to "ni h",
            "a" to "ni ha",
            "o" to "ni hao"
        )

        // 原正文 "今天" 占前 2 字符，candidates=[2, 8)，用户点击 "ni h|ao" 即 abs=6 (rel=4)
        val selDecision = engine.onUpdateSelection(
            isComposingInInputBox = true,
            newSelStart = 6,
            newSelEnd = 6,
            reportedCandidatesStart = 2,
            reportedCandidatesEnd = 8,
            nowMs = 100L
        )
        assertEquals(
            SelectionEventDecision.MoveCursorInComposing(
                newTokenCursor = 3,
                snapAbsPos = 6,
                needSnap = false
            ),
            selDecision
        )
        assertTrue(engine.isMidStringCursor())

        // 在 'h' 后插入 'u' -> tokens 变成 n,i,h,u,a,o，游标在 4
        val insertDecision = engine.onProcessInput(sessionId, "u", null, nowMs = 120L)
        assertTrue(insertDecision is InputEditDecision.Replay)
        val replay = insertDecision as InputEditDecision.Replay
        assertEquals(listOf("n", "i", "h", "u", "a", "o"), replay.tokens.map { it.str })
        assertNull(replay.commitSelectedPrefix)
        assertEquals(6, replay.expectedMinMatchChars)

        // 重放中间态 reset_session(0) 与未完成态(4)被抑制，直到 6 字符落地才放行
        assertEquals(
            BatchEventFilterDecision.SUPPRESS_INTERMEDIATE,
            engine.onBatchEmitEvent(sessionId, true, 0, "", false, nowMs = 121L)
        )
        assertEquals(
            BatchEventFilterDecision.SUPPRESS_INTERMEDIATE,
            engine.onBatchEmitEvent(sessionId, true, 4, "", false, nowMs = 122L)
        )
        assertEquals(
            BatchEventFilterDecision.REPLAY_SETTLED,
            engine.onBatchEmitEvent(sessionId, true, 6, "", false, nowMs = 123L)
        )

        // 新上屏 "ni hu ao" 时，相对光标应恢复在 "ni hu|" = 5（跳过 "ni " 的空格并停在 'u' 后）
        val restoreRel = engine.onComposingTextDisplayed("ni hu ao")
        assertEquals(5, restoreRel)

        // 按退格删除刚刚插入的 'u' -> 回到 n,i,h,a,o，游标回到 3
        val dropDecision = engine.onDropLast(sessionId, 1, nowMs = 150L)
        assertTrue(dropDecision is InputEditDecision.Replay)
        assertEquals(
            listOf("n", "i", "h", "a", "o"),
            (dropDecision as InputEditDecision.Replay).tokens.map { it.str }
        )
        assertEquals(3, engine.tokenCursor())
    }

    @Test
    fun keyboardHorizontalSwipeStepsCleanlyAcrossSyllableSpacesAndFiltersEcho() {
        val engine = ComposingCursorEngine()
        typeTokens(
            engine,
            "n" to "n",
            "i" to "ni",
            "h" to "ni h",
            "a" to "ni ha",
            "o" to "ni hao"
        )
        engine.onUpdateSelection(true, 4, 4, 0, 6, nowMs = 60L) // tokenCursor=3 ("ni h|ao")

        // 向左滑 1 步：跳过 "ni " 的空格，直接从 pos 4 跳到 token 2 = pos 2 ("ni| hao")
        val leftStep = engine.onKeyboardSwipeStep(true, -1, 0, nowMs = 80L)
        assertEquals(SwipeCursorDecision.Stepped(newTokenCursor = 2, targetAbsPos = 2), leftStep)

        // 该 programmatic setSelection 触发的系统 onUpdateSelection 回声应被识别抑制
        assertEquals(
            SelectionEventDecision.SuppressProgrammatic(0, 6),
            engine.onUpdateSelection(true, 2, 2, 0, 6, nowMs = 90L)
        )

        // 再向右滑 1 步（此时若调用方传入基于当前 selectionEnd 的 fallback=2-6=-4，也不能覆盖已精确锁定的 candidatesStart=0）：跳回 "ni h|ao" (pos 4)
        val rightStep = engine.onKeyboardSwipeStep(true, +1, -1, nowMs = 110L)
        assertEquals(SwipeCursorDecision.Stepped(newTokenCursor = 3, targetAbsPos = 4), rightStep)
        // 即使 fallbackCandidatesStart 为 >=0 的错误偏移，只要 candidatesStart>=0 就应优先使用后者
        val leftAgain = engine.onKeyboardSwipeStep(true, -1, 99, nowMs = 115L)
        assertEquals(SwipeCursorDecision.Stepped(newTokenCursor = 2, targetAbsPos = 2), leftAgain)
        engine.onKeyboardSwipeStep(true, +1, 99, nowMs = 118L)

        // 点在分隔空格右边 ("ni |hao", rel=3) 应映射为 token 2（紧挨 'h' 左侧插入）
        val tapBeforeH = engine.onUpdateSelection(true, 3, 3, 0, 6, nowMs = 130L)
        assertEquals(
            SelectionEventDecision.MoveCursorInComposing(newTokenCursor = 2, snapAbsPos = 3, needSnap = false),
            tapBeforeH
        )
    }

    @Test
    fun supportsT9DoublePinyinWubiStrokeAndEnglishTokens() {
        // 九宫格 T9（数字按键 -> 展示拼音/字母）
        val t9 = ComposingCursorEngine()
        typeTokens(
            t9,
            "6" to "m",
            "4" to "mi",
            "4" to "mi h",
            "2" to "mi ha",
            "6" to "ni hao"
        )
        t9.onUpdateSelection(true, 2, 2, 0, 6, nowMs = 80L) // cursor=2 ("ni| hao")
        val t9Insert = t9.onProcessInput(sessionId, "4", null, nowMs = 90L) as InputEditDecision.Replay
        assertEquals(listOf("6", "4", "4", "4", "2", "6"), t9Insert.tokens.map { it.str })

        // 笔画（Stroke：1..5 -> 一丨丿丶乙）
        val stroke = ComposingCursorEngine()
        typeTokens(stroke, "1" to "一", "2" to "一丨", "3" to "一丨丿")
        stroke.onUpdateSelection(true, 1, 1, 0, 3, nowMs = 80L)
        val strokeDrop = stroke.onDropLast(sessionId, 1, nowMs = 90L) as InputEditDecision.Replay
        assertEquals(listOf("2", "3"), strokeDrop.tokens.map { it.str })

        // 双拼含分号移位符 / 五笔 / 英文
        val doublePin = ComposingCursorEngine()
        typeTokens(doublePin, "n" to "n", "i" to "ni", ";" to "ni;", "o" to "ni;o")
        doublePin.onUpdateSelection(true, 2, 2, 0, 4, nowMs = 80L)
        val dpInsert = doublePin.onProcessInput(sessionId, "k", null, nowMs = 90L) as InputEditDecision.Replay
        assertEquals(listOf("n", "i", "k", ";", "o"), dpInsert.tokens.map { it.str })
    }

    @Test
    fun partialSelectedPrefixIsProtectedDuringCursorMoveAndCommittedBeforeMiddleEdit() {
        val engine = ComposingCursorEngine()
        typeTokens(
            engine,
            "n" to "n",
            "i" to "ni",
            "h" to "ni h",
            "a" to "ni ha",
            "o" to "ni hao",
            "s" to "ni hao s",
            "h" to "ni hao sh",
            "i" to "ni hao shi"
        )

        // 用户在候选栏点选“你好”，引擎进入 PendingSelectedText("你好") + "shi"
        engine.onSelectCandidateStarted()
        engine.onBatchEmitEvent(
            sessionId = sessionId,
            hasPendingInputEvent = true,
            pendingMatchCharCount = 3,
            pendingSelectedText = "你好",
            hasEmitInputEvent = false,
            nowMs = 100L
        )
        assertNull(engine.onComposingTextDisplayed("你好shi"))
        assertEquals("你好", engine.pendingSelectedPrefix())
        assertEquals(3, engine.tokenCount())

        // 用户误点“你好”内部 (pos 1)，应弹回前缀末尾 pos 2 (tokenCursor=0) 且不提交/不破坏选词
        val tapLocked = engine.onUpdateSelection(true, 1, 1, 0, 5, nowMs = 120L)
        assertEquals(
            SelectionEventDecision.MoveCursorInComposing(newTokenCursor = 0, snapAbsPos = 2, needSnap = true),
            tapLocked
        )
        assertEquals("你好", engine.pendingSelectedPrefix())

        // 用户移动光标到 "你好s|hi" (pos 3 -> tokenCursor=1) 并插入 'u'
        engine.onUpdateSelection(true, 3, 3, 0, 5, nowMs = 140L)
        val editDecision = engine.onProcessInput(sessionId, "u", null, nowMs = 160L)
        assertTrue(editDecision is InputEditDecision.Replay)
        val replay = editDecision as InputEditDecision.Replay
        assertEquals("你好", replay.commitSelectedPrefix)
        assertEquals(listOf("s", "u", "h", "i"), replay.tokens.map { it.str })
        assertEquals("", engine.pendingSelectedPrefix())
    }

    @Test
    fun inactiveKeyboardBarOnlyAndOutsideSelectionDoNotIntercept() {
        val engine = ComposingCursorEngine()
        typeTokens(engine, "w" to "w", "o" to "wo")

        // 非输入框上屏模式（仅键盘候选条显示拼音）时，滑动步进与选区移动均不介入
        assertEquals(SwipeCursorDecision.NotActive, engine.onKeyboardSwipeStep(false, -1, 0, nowMs = 50L))
        assertEquals(
            SelectionEventDecision.Passthrough,
            engine.onUpdateSelection(false, 1, 1, -1, -1, nowMs = 60L)
        )

        // 当输入框模式开启，点击组词区间之外应复位状态并让宿主完成上屏
        assertEquals(
            SelectionEventDecision.OutsideComposingReset,
            engine.onUpdateSelection(true, 0, 0, 2, 4, nowMs = 70L)
        )
        assertFalse(engine.hasActiveTokens())
    }

    @Test
    fun dropLastAtBeginningWithoutSelectedPrefixIsConsumeNoOp() {
        val engine = ComposingCursorEngine()
        typeTokens(engine, "a" to "a", "b" to "ab")
        engine.onUpdateSelection(true, 0, 0, 0, 2, nowMs = 50L)
        assertEquals(0, engine.tokenCursor())
        assertEquals(InputEditDecision.ConsumeNoOp, engine.onDropLast(sessionId, 1, nowMs = 60L))
        assertEquals(listOf("x", "a", "b"), engine.let {
            val replay = it.onProcessInput(sessionId, "x", null, nowMs = 70L) as InputEditDecision.Replay
            replay.tokens.map { t -> t.str }
        })
    }

    @Test
    fun tailSelectionEventPassesThroughWithoutSuppressingHostHandler() {
        val engine = ComposingCursorEngine()
        typeTokens(engine, "n" to "n", "i" to "ni")
        val tailSel = engine.onUpdateSelection(
            isComposingInInputBox = true,
            newSelStart = 5,
            newSelEnd = 5,
            reportedCandidatesStart = 3,
            reportedCandidatesEnd = 5,
            nowMs = 40L
        )
        assertEquals(SelectionEventDecision.Passthrough, tailSel)
    }

    @Test
    fun downUpCancelAndT9GroupTokensReplayCleanly() {
        val engine = ComposingCursorEngine()

        // 按下 j 随后滑动取消 (c j) 不应留下活跃 token
        assertEquals(InputEditDecision.Passthrough, engine.onProcessInput(sessionId, "d j", null, 10L))
        assertEquals(InputEditDecision.Passthrough, engine.onProcessInput(sessionId, "c j", null, 20L))
        assertFalse(engine.hasActiveTokens())

        // 九宫格 T9 成对 d/u 输入："mno"+"ghi"+"abc" -> "ni h" (或 "644")
        val pairs = listOf(
            "d mno" to "u mno" to "n",
            "d ghi" to "u ghi" to "ni",
            "d abc" to "u abc" to "ni a"
        )
        pairs.forEachIndexed { idx, (du, display) ->
            assertEquals(InputEditDecision.Passthrough, engine.onProcessInput(sessionId, du.first, null, 30L + idx * 10L))
            assertEquals(InputEditDecision.Passthrough, engine.onProcessInput(sessionId, du.second, null, 35L + idx * 10L))
            assertNull(engine.onComposingTextDisplayed(display))
        }
        assertEquals(3, engine.tokenCount())

        // 点到中间 "n|i a" (rel=1 -> tokenCursor=1)
        val sel = engine.onUpdateSelection(true, 1, 1, 0, 4, 90L)
        assertEquals(SelectionEventDecision.MoveCursorInComposing(1, 1, false), sel)

        // 中间按下 g -> ConsumeNoOp；取消 g -> ConsumeNoOp（无闪烁）
        assertEquals(InputEditDecision.ConsumeNoOp, engine.onProcessInput(sessionId, "d ghi", null, 100L))
        assertEquals(InputEditDecision.ConsumeNoOp, engine.onProcessInput(sessionId, "c ghi", null, 110L))
        assertEquals(3, engine.tokenCount())

        // 真正按下并抬起 def -> Replay 成 (mno, def, ghi, abc)，且每个 T9 组占 1 matchChar (共 4)
        assertEquals(InputEditDecision.ConsumeNoOp, engine.onProcessInput(sessionId, "d def", null, 120L))
        val replay = engine.onProcessInput(sessionId, "u def", null, 130L) as InputEditDecision.Replay
        assertEquals(4, replay.expectedMinMatchChars)
        assertEquals(
            listOf("d mno", "u mno", "d def", "u def", "d ghi", "u ghi", "d abc", "u abc"),
            replay.tokens.map { it.str }
        )
    }
}
