package com.xposed.wetypehook.wetype.hook

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import com.xposed.wetypehook.wetype.composing.ComposingCursorEngine
import com.xposed.wetypehook.wetype.host.HostContractId
import com.xposed.wetypehook.wetype.host.HostDexKit
import com.xposed.wetypehook.wetype.host.pickHostField
import com.xposed.wetypehook.wetype.host.pickHostMethod
import com.xposed.wetypehook.wetype.host.requireClass
import com.xposed.wetypehook.wetype.settings.WeTypeSettings
import com.xposed.wetypehook.xposed.Log
import com.xposed.wetypehook.xposed.hookAfter
import com.xposed.wetypehook.xposed.hookBefore
import com.xposed.wetypehook.xposed.loadClassOrNull
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 输入框内拼音/候选组合串的光标移动与中间编辑 Hook（Issue #5）。
 *
 * 严格遵循三条交互边界：
 * 1. 不在键盘候选栏顶部（`ImeStrikeTextView`）绘制或交互光标；
 * 2. 仅当宿主处于「拼音/候选上屏到输入框」（`WxHldService.d2()`）激活状态时才接管；
 * 3. 仅支持两种定位光标手势：
 *    - 解锁微信输入法自带的键盘横向滑动光标监听器（`key.e`），并步进移动组词光标；
 *    - 直接点击宿主输入框内 `[candidatesStart, candidatesEnd]` 区间定位光标。
 * 4. 所有支持上屏的键盘模式（26 键全拼、双拼 26/9 键、九宫格 T9、五笔、笔画、英文）
 *    均在 `WxhldApi` 最底层统一录制原始按键 token 并重放，无需按拼写表硬编码逆映射。
 */
internal object WeTypeComposingCursorHooks {

    private const val TAG = "WeTypeComposingCursor"

    private const val WXHLD_API_CLASS = "com.tencent.wxhld.WxhldApi"
    private const val PENDING_INPUT_V2_CLASS = "com.tencent.wxhld.info.PendingInputV2"
    private const val PENDING_SELECTED_TEXT_CLASS = "com.tencent.wxhld.info.PendingSelectedText"
    private const val EMIT_INPUT_CLASS = "com.tencent.wxhld.info.EmitInput"
    private const val BATCH_EMIT_EVENT_CLASS = "com.tencent.wxhld.info.BatchEmitEvent"

    private const val KEY_MOVE_CURSOR_FALLBACK = "com.tencent.wetype.plugin.hld.key.e"
    private const val SERVICE_FALLBACK = "com.tencent.wetype.plugin.hld.WxHldService"
    private const val COMPOSING_HANDLER_FALLBACK = "com.tencent.wetype.plugin.hld.WxHldService\$n"
    private const val ENGINE_FALLBACK = "com.tencent.wetype.plugin.hld.model.i0"
    private const val FLOAT_POPUP_FALLBACK = "com.tencent.wetype.plugin.hld.floatview.w"

    private const val SWIPE_START_WIDTH_RATIO = 0.20f

    private val engine = ComposingCursorEngine()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var installed = false

    @Volatile
    private var activeService: InputMethodService? = null

    private var reentrantReplayDepth = 0
    private val suppressSelectionDepth = object : ThreadLocal<Int>() {
        override fun initialValue(): Int = 0
    }
    private val keyboardMoveCursorUpDepth = object : ThreadLocal<Int>() {
        override fun initialValue(): Int = 0
    }

    private data class PendingBatchCursorRestore(
        val inputConnection: InputConnection,
        val targetRelCursor: Int,
        val textLength: Int
    )

    private val pendingBatchRestore = ThreadLocal<PendingBatchCursorRestore?>()

    // WxhldApi 反射句柄（用于直接重放）
    private var processInputMethod: Method? = null
    private var resetSessionMethod: Method? = null

    // WxHldService 状态检查句柄
    private var complexHandlerField: Field? = null
    private var serviceIsComposingInInputBoxMethod: Method? = null

    // 浮窗上滑态 (`floatview.w`) 检查句柄
    private var floatPopupInstance: Any? = null
    private var floatPopupUpperSlidingMethod: Method? = null

    fun install(sourceDir: String?, classLoader: ClassLoader) {
        if (installed) return
        if (sourceDir.isNullOrEmpty()) {
            Log.e("[$TAG] Failed: Cannot install composing cursor hooks without sourceDir")
            return
        }

        runCatching {
            val bridge = HostDexKit.get(sourceDir, classLoader)
            hookWxhldApi(classLoader)
            hookEngineCallbacks(classLoader)
            val serviceClass = resolveServiceClass(classLoader)
            if (serviceClass != null) {
                hookServiceAndHandler(bridge, classLoader, serviceClass)
            } else {
                Log.e("[$TAG] Failed to resolve WxHldService")
            }
            hookKeyboardMoveCursor(bridge, classLoader)
            resolveFloatGuards(classLoader)
            installed = true
            Log.i("[$TAG] Success: composing cursor hooks installation completed")
        }.onFailure {
            Log.e("[$TAG] Failed installing composing cursor hooks: ${it.message}")
            Log.i(it)
        }
    }

    private fun isFeatureEnabled(): Boolean = WeTypeSettings.isComposingCursorEditEnabledXposed()

    private fun isComposingInInputBox(service: InputMethodService?): Boolean {
        val target = service ?: return false
        serviceIsComposingInInputBoxMethod?.let { method ->
            val result = runCatching { method.invoke(target) as? Boolean }.getOrNull()
            if (result != null) return result
        }
        val field = complexHandlerField ?: return false
        return runCatching { field.get(target) != null }.getOrDefault(false)
    }

    // region 1. WxhldApi 录制与重放

    private fun hookWxhldApi(classLoader: ClassLoader) {
        val apiClass = loadClassOrNull(WXHLD_API_CLASS, classLoader)
        if (apiClass == null) {
            Log.e("[$TAG] WxhldApi not found")
            return
        }

        val processMethod = apiClass.declaredMethods.firstOrNull {
            it.name == "process_input" &&
                it.parameterTypes.size == 3 &&
                it.parameterTypes[0] == Long::class.javaPrimitiveType &&
                it.parameterTypes[1] == String::class.java &&
                it.parameterTypes[2] == ByteArray::class.java
        }
        val dropMethod = apiClass.declaredMethods.firstOrNull {
            it.name == "drop_last" &&
                it.parameterTypes.size == 3 &&
                it.parameterTypes[0] == Long::class.javaPrimitiveType &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                it.parameterTypes[2] == ByteArray::class.java
        }
        val resetMethod = apiClass.declaredMethods.firstOrNull {
            it.name == "reset_session" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Long::class.javaPrimitiveType
        }
        val selectMethod = apiClass.declaredMethods.firstOrNull {
            it.name == "select_candidate" && it.parameterTypes.size == 7
        }

        processInputMethod = processMethod?.apply { isAccessible = true }
        resetSessionMethod = resetMethod?.apply { isAccessible = true }

        processMethod?.hookBefore { param ->
            if (reentrantReplayDepth > 0 || !isFeatureEnabled()) return@hookBefore
            val sessionId = param.args[0] as? Long ?: return@hookBefore
            val str = param.args[1] as? String ?: return@hookBefore
            val aux = param.args[2] as? ByteArray

            val service = activeService
            val shouldIntercept = isComposingInInputBox(service)
            val decision = engine.onProcessInput(
                sessionId = sessionId,
                str = str,
                aux = aux,
                nowMs = SystemClock.elapsedRealtime()
            )
            when (decision) {
                ComposingCursorEngine.InputEditDecision.Passthrough -> Unit
                ComposingCursorEngine.InputEditDecision.ConsumeNoOp -> {
                    param.result = null
                }
                is ComposingCursorEngine.InputEditDecision.Replay -> {
                    if (shouldIntercept) {
                        executeReplay(sessionId, decision, service)
                        param.result = null
                    }
                }
            }
        }

        dropMethod?.hookBefore { param ->
            if (reentrantReplayDepth > 0 || !isFeatureEnabled()) return@hookBefore
            val sessionId = param.args[0] as? Long ?: return@hookBefore
            val dropN = param.args[1] as? Int ?: 1
            val service = activeService
            if (!isComposingInInputBox(service)) {
                engine.onDropLast(sessionId, dropN, SystemClock.elapsedRealtime())
                return@hookBefore
            }

            val decision = engine.onDropLast(sessionId, dropN, SystemClock.elapsedRealtime())
            when (decision) {
                ComposingCursorEngine.InputEditDecision.Passthrough -> Unit
                ComposingCursorEngine.InputEditDecision.ConsumeNoOp -> {
                    param.result = false
                }
                is ComposingCursorEngine.InputEditDecision.Replay -> {
                    executeReplay(sessionId, decision, service)
                    param.result = true
                }
            }
        }

        resetMethod?.hookBefore {
            if (reentrantReplayDepth > 0) return@hookBefore
            engine.onResetSessionObserved()
        }

        selectMethod?.hookBefore {
            if (reentrantReplayDepth > 0 || !isFeatureEnabled()) return@hookBefore
            engine.onSelectCandidateStarted()
        }
    }

    private fun executeReplay(
        sessionId: Long,
        decision: ComposingCursorEngine.InputEditDecision.Replay,
        service: InputMethodService?
    ) {
        val reset = resetSessionMethod ?: return
        val process = processInputMethod ?: return

        val prefixToCommit = decision.commitSelectedPrefix
        if (!prefixToCommit.isNullOrEmpty() && service != null) {
            mainHandler.post {
                runCatching {
                    service.currentInputConnection?.commitText(prefixToCommit, 1)
                }
            }
        }

        reentrantReplayDepth++
        try {
            reset.invoke(null, sessionId)
            for (token in decision.tokens) {
                process.invoke(null, sessionId, token.str, token.aux)
            }
        } finally {
            reentrantReplayDepth--
        }
    }

    // endregion

    // region 2. 引擎事件回调（PendingInput / EmitInput 状态同步与重放中间态抑制）

    private fun hookEngineCallbacks(classLoader: ClassLoader) {
        val engineClass = runCatching { requireClass(HostContractId.CLIPBOARD_ENGINE) }.getOrNull()
            ?: loadClassOrNull(ENGINE_FALLBACK, classLoader)
        if (engineClass == null) {
            Log.e("[$TAG] Engine class not found")
            return
        }
        val batchEventArrayClass = loadClassOrNull(
            "[L${BATCH_EMIT_EVENT_CLASS};",
            classLoader
        )
        val onBatchMethod = engineClass.declaredMethods.firstOrNull { method ->
            method.name == "OnBatchEmitEventUpdate" &&
                method.parameterTypes.size == 2 &&
                method.parameterTypes[0] == Long::class.javaPrimitiveType &&
                (batchEventArrayClass == null || method.parameterTypes[1] == batchEventArrayClass)
        }

        val pendingV2Class = loadClassOrNull(PENDING_INPUT_V2_CLASS, classLoader)
        val pendingSelectedClass = loadClassOrNull(PENDING_SELECTED_TEXT_CLASS, classLoader)
        val emitInputClass = loadClassOrNull(EMIT_INPUT_CLASS, classLoader)
        val pendingInputsField = pendingV2Class?.let { cls ->
            pickHostField(cls, "pendingInputs") { it.type.isArray }
        }
        val selectedTextField = pendingSelectedClass?.let { cls ->
            pickHostField(cls, "text") { it.type == String::class.java }
        }

        val typeMethodCache = HashMap<Class<*>, Method?>()
        val strFieldCache = HashMap<Class<*>, Field?>()

        fun inspectPendingInputs(pendingInputs: Array<*>?): Pair<String, Int> {
            if (pendingInputs == null || pendingInputs.isEmpty()) return "" to 0
            val selectedBuilder = StringBuilder()
            var unSelectedChars = 0
            for (item in pendingInputs) {
                if (item == null) continue
                val cls = item.javaClass
                val typeMethod = typeMethodCache.getOrPut(cls) {
                    cls.methods.firstOrNull {
                        it.name == "type" &&
                            it.parameterTypes.isEmpty() &&
                            it.returnType == Int::class.javaPrimitiveType
                    }
                } ?: continue
                val itemType = runCatching { typeMethod.invoke(item) as? Int }.getOrNull() ?: continue
                when (itemType) {
                    0 -> {
                        val text = selectedTextField?.get(item) as? String ?: continue
                        selectedBuilder.append(text)
                    }
                    1, 2, 4, 5 -> {
                        val fieldName = when (itemType) {
                            1 -> "match"
                            2 -> "deleted"
                            4 -> "from"
                            else -> "left"
                        }
                        val strField = strFieldCache.getOrPut(cls) {
                            cls.fields.firstOrNull { it.name == fieldName && it.type == String::class.java }
                                ?: cls.fields.firstOrNull { it.type == String::class.java }
                        }
                        val s = strField?.get(item) as? String
                        if (s != null) unSelectedChars += s.length
                    }
                }
            }
            return selectedBuilder.toString() to unSelectedChars
        }

        onBatchMethod?.hookBefore { param ->
            val sessionId = param.args[0] as? Long ?: return@hookBefore
            val events = param.args[1] as? Array<*> ?: return@hookBefore

            var hasPendingV2 = false
            var hasEmitInput = false
            var selectedText = ""
            var unSelectedChars = 0

            for (event in events) {
                if (event == null) continue
                when {
                    pendingV2Class != null && pendingV2Class.isInstance(event) -> {
                        hasPendingV2 = true
                        val arr = pendingInputsField?.get(event) as? Array<*>
                        val parsed = inspectPendingInputs(arr)
                        selectedText = parsed.first
                        unSelectedChars = parsed.second
                    }
                    emitInputClass != null && emitInputClass.isInstance(event) -> {
                        hasEmitInput = true
                    }
                }
            }

            when (
                engine.onBatchEmitEvent(
                    sessionId = sessionId,
                    hasPendingInputEvent = hasPendingV2,
                    pendingMatchCharCount = unSelectedChars,
                    pendingSelectedText = selectedText,
                    hasEmitInputEvent = hasEmitInput,
                    nowMs = SystemClock.elapsedRealtime()
                )
            ) {
                ComposingCursorEngine.BatchEventFilterDecision.SUPPRESS_INTERMEDIATE -> {
                    param.result = null
                }
                ComposingCursorEngine.BatchEventFilterDecision.PASS_THROUGH,
                ComposingCursorEngine.BatchEventFilterDecision.REPLAY_SETTLED -> Unit
            }
        }
    }

    // endregion

    // region 3. WxHldService & C1783n（EditText 选区点击 + 组词更新光标恢复 + b0/j0/m）

    private fun resolveServiceClass(classLoader: ClassLoader): Class<*>? =
        runCatching { requireClass(HostContractId.CLIPBOARD_IME_SERVICE) }.getOrNull()
            ?: loadClassOrNull(SERVICE_FALLBACK, classLoader)

    private fun hookServiceAndHandler(
        bridge: DexKitBridge?,
        classLoader: ClassLoader,
        serviceClass: Class<*>
    ) {
        val handlerClass = bridge?.findClass {
            searchPackages("com.tencent.wetype.plugin.hld")
            matcher { usingStrings("onUpdateSelection oldSelStart:") }
        }?.asSequence()
            ?.mapNotNull { runCatching { it.getInstance(classLoader) }.getOrNull() }
            ?.firstOrNull { cls ->
                cls != serviceClass &&
                    cls.declaredMethods.any { m ->
                        m.parameterTypes.size == 6 &&
                            m.parameterTypes.all { p -> p == Int::class.javaPrimitiveType } &&
                            m.returnType == Void.TYPE
                    }
            }
            ?: loadClassOrNull(COMPOSING_HANDLER_FALLBACK, classLoader)

        val baseHandlerClass = handlerClass?.superclass
        complexHandlerField = if (baseHandlerClass != null && baseHandlerClass != Any::class.java) {
            pickHostField(serviceClass, "F") { it.type == baseHandlerClass }
        } else {
            null
        }

        // 解析 WxHldService.d2()：私有零参 boolean，检查 handler != null & from.c() & !isFinish
        serviceIsComposingInInputBoxMethod = resolveIsComposingInInputBoxMethod(
            bridge,
            serviceClass,
            baseHandlerClass
        )

        val moveCursorMethod = bridge?.findMethod {
            matcher {
                declaredClass(serviceClass.name)
                paramTypes("int")
                returnType("void")
                usingStrings("moveCursor cursorIndex=")
            }
        }?.asSequence()
            ?.mapNotNull { runCatching { it.getMethodInstance(classLoader) }.getOrNull() }
            ?.firstOrNull()
            ?: pickHostMethod(serviceClass, "b0") {
                it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.returnType == Void.TYPE
            }

        val moveLineMethod = bridge?.findMethod {
            matcher {
                declaredClass(serviceClass.name)
                paramTypes("int")
                returnType("void")
                usingStrings("moveLine lineNum=")
            }
        }?.asSequence()
            ?.mapNotNull { runCatching { it.getMethodInstance(classLoader) }.getOrNull() }
            ?.firstOrNull()
            ?: pickHostMethod(serviceClass, "j0") {
                it != moveCursorMethod &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.returnType == Void.TYPE
            }

        val updateAroundMethod = bridge?.findMethod {
            matcher {
                declaredClass(serviceClass.name)
                paramTypes("boolean", "boolean", "boolean")
                returnType("void")
                usingStrings("updateAroundText forceRefresh = ")
            }
        }?.asSequence()
            ?.mapNotNull { runCatching { it.getMethodInstance(classLoader) }.getOrNull() }
            ?.firstOrNull()
            ?: pickHostMethod(serviceClass, "m") {
                it.parameterTypes.size == 3 &&
                    it.parameterTypes.all { p -> p == Boolean::class.javaPrimitiveType } &&
                    it.returnType == Void.TYPE
            }

        serviceClass.declaredMethods.firstOrNull { it.name == "onCreate" }?.hookAfter { param ->
            (param.thisObject as? InputMethodService)?.let { activeService = it }
        }

        serviceClass.declaredMethods.firstOrNull {
            it.name == "onStartInput" && it.parameterTypes.size == 2
        }?.hookAfter { param ->
            (param.thisObject as? InputMethodService)?.let { activeService = it }
            engine.clear()
        }

        listOf("finishComposingText", "onFinishInput", "onFinishInputView", "onWindowHidden")
            .forEach { methodName ->
                serviceClass.declaredMethods
                    .filter { it.name == methodName }
                    .forEach { method ->
                        method.hookBefore {
                            if (reentrantReplayDepth == 0 && !engine.isExpectingReplaySettlement(SystemClock.elapsedRealtime())) {
                                engine.clear()
                            }
                        }
                    }
            }

        // Hook 1: WxHldService.onUpdateSelection（识别输入框点击光标 & 过滤内部 setSelection 回声）
        val onUpdateSelectionMethod = serviceClass.declaredMethods.firstOrNull {
            it.name == "onUpdateSelection" && it.parameterTypes.size == 6
        }
        val selectionSuppressPushed = object : ThreadLocal<Boolean>() {
            override fun initialValue(): Boolean = false
        }

        onUpdateSelectionMethod?.hookBefore { param ->
            val service = param.thisObject as? InputMethodService ?: return@hookBefore
            activeService = service
            if (!isFeatureEnabled()) return@hookBefore

            val newSelStart = param.args[2] as Int
            val newSelEnd = param.args[3] as Int
            val candStart = param.args[4] as Int
            val candEnd = param.args[5] as Int
            val now = SystemClock.elapsedRealtime()
            val isComposing = isComposingInInputBox(service)

            val decision = engine.onUpdateSelection(
                isComposingInInputBox = isComposing,
                newSelStart = newSelStart,
                newSelEnd = newSelEnd,
                reportedCandidatesStart = candStart,
                reportedCandidatesEnd = candEnd,
                nowMs = now
            )

            when (decision) {
                is ComposingCursorEngine.SelectionEventDecision.SuppressProgrammatic -> {
                    suppressSelectionDepth.set((suppressSelectionDepth.get() ?: 0) + 1)
                    selectionSuppressPushed.set(true)
                }
                is ComposingCursorEngine.SelectionEventDecision.MoveCursorInComposing -> {
                    suppressSelectionDepth.set((suppressSelectionDepth.get() ?: 0) + 1)
                    selectionSuppressPushed.set(true)
                    if (decision.needSnap) {
                        runCatching {
                            service.currentInputConnection?.setSelection(
                                decision.snapAbsPos,
                                decision.snapAbsPos
                            )
                        }
                    }
                }
                ComposingCursorEngine.SelectionEventDecision.Passthrough,
                ComposingCursorEngine.SelectionEventDecision.OutsideComposingReset -> {
                    selectionSuppressPushed.set(false)
                }
            }
        }

        onUpdateSelectionMethod?.hookAfter {
            if (selectionSuppressPushed.get() == true) {
                selectionSuppressPushed.set(false)
                suppressSelectionDepth.set(((suppressSelectionDepth.get() ?: 0) - 1).coerceAtLeast(0))
            }
        }

        // Hook 2: C1783n.C(oldStart, oldEnd, newStart, newEnd, candStart, candEnd) —— 屏蔽打断组词逻辑
        if (handlerClass != null) {
            val cancelEnableTaskMethod = if (bridge != null && baseHandlerClass != null) {
                bridge.findMethod {
                    matcher {
                        declaredClass(baseHandlerClass.name)
                        paramCount = 0
                        returnType = "void"
                        usingStrings("cancelCheckEnableInputTask")
                    }
                }.asSequence()
                    .mapNotNull { runCatching { it.getMethodInstance(classLoader) }.getOrNull() }
                    .firstOrNull()
                    ?.apply { isAccessible = true }
            } else {
                null
            } ?: baseHandlerClass?.declaredMethods?.firstOrNull {
                it.name == "g" && it.parameterTypes.isEmpty() && it.returnType == Void.TYPE
            }?.apply { isAccessible = true }

            val cancelLimitTaskMethod = if (bridge != null && baseHandlerClass != null) {
                bridge.findMethod {
                    matcher {
                        declaredClass(baseHandlerClass.name)
                        paramCount = 0
                        returnType = "void"
                        usingStrings("cancelCheckLimitInputLengthTask")
                    }
                }.asSequence()
                    .mapNotNull { runCatching { it.getMethodInstance(classLoader) }.getOrNull() }
                    .firstOrNull()
                    ?.apply { isAccessible = true }
            } else {
                null
            } ?: baseHandlerClass?.declaredMethods?.firstOrNull {
                it.name == "h" && it.parameterTypes.isEmpty() && it.returnType == Void.TYPE
            }?.apply { isAccessible = true }

            val handleSelMethod = pickHostMethod(handlerClass, "C") {
                it.parameterTypes.size == 6 &&
                    it.parameterTypes.all { p -> p == Int::class.javaPrimitiveType } &&
                    it.returnType == Void.TYPE
            }
            handleSelMethod?.hookBefore { param ->
                if (!isFeatureEnabled()) return@hookBefore
                if ((suppressSelectionDepth.get() ?: 0) > 0 ||
                    engine.isExpectingReplaySettlement(SystemClock.elapsedRealtime())
                ) {
                    runCatching { cancelLimitTaskMethod?.invoke(param.thisObject) }
                    runCatching { cancelEnableTaskMethod?.invoke(param.thisObject) }
                    param.result = null
                }
            }

            // Hook 3: C1783n.E(text, fromCursorMode, isFinish) —— 刷新 composing text 后保持中间光标
            val setComposingMethod = pickHostMethod(handlerClass, "E") {
                it.parameterTypes.size == 3 &&
                    it.parameterTypes[0] == CharSequence::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
                    it.returnType == Void.TYPE
            }
            setComposingMethod?.hookBefore { param ->
                pendingBatchRestore.set(null)
                if (!isFeatureEnabled()) return@hookBefore
                val text = param.args[0] as? CharSequence ?: return@hookBefore
                val isFinish = param.args[2] as? Boolean ?: false
                if (isFinish) {
                    engine.clear()
                    return@hookBefore
                }
                val service = activeService ?: return@hookBefore
                if (!isComposingInInputBox(service)) return@hookBefore

                val desiredRel = engine.onComposingTextDisplayed(text) ?: return@hookBefore
                val ic = service.currentInputConnection ?: return@hookBefore
                runCatching {
                    ic.beginBatchEdit()
                    pendingBatchRestore.set(
                        PendingBatchCursorRestore(
                            inputConnection = ic,
                            targetRelCursor = desiredRel,
                            textLength = text.length
                        )
                    )
                }
            }

            setComposingMethod?.hookAfter {
                val pending = pendingBatchRestore.get() ?: return@hookAfter
                pendingBatchRestore.set(null)
                val ic = pending.inputConnection
                try {
                    val extracted = runCatching {
                        ic.getExtractedText(ExtractedTextRequest(), 0)
                    }.getOrNull()
                    val selEnd = extracted?.selectionEnd ?: -1
                    val candStart = if (selEnd >= pending.textLength) {
                        selEnd - pending.textLength
                    } else {
                        -1
                    }
                    if (candStart >= 0) {
                        val absPos = candStart + pending.targetRelCursor.coerceIn(0, pending.textLength)
                        engine.recordProgrammaticSelection(absPos, absPos, SystemClock.elapsedRealtime())
                        ic.setSelection(absPos, absPos)
                    }
                } catch (t: Throwable) {
                    Log.e("[$TAG] Failed restoring composing cursor: ${t.message}")
                } finally {
                    runCatching { ic.endBatchEdit() }
                }
            }
        } else {
            Log.e("[$TAG] C1783n handler class not resolved; EditText composing cursor restore disabled")
        }

        // Hook 4: WxHldService.m(boolean, boolean, boolean) —— 选区拦截 / 滑动抬手时不触发 updateAroundText 打断组词
        updateAroundMethod?.hookBefore { param ->
            if (!isFeatureEnabled()) return@hookBefore
            if ((suppressSelectionDepth.get() ?: 0) > 0 || (keyboardMoveCursorUpDepth.get() ?: 0) > 0) {
                param.result = null
            }
        }

        // Hook 5: WxHldService.b0(int cursorIndex) —— 键盘左右滑光标步进（替代 DPAD 键）
        moveCursorMethod?.hookBefore { param ->
            if (!isFeatureEnabled()) return@hookBefore
            val service = param.thisObject as? InputMethodService ?: return@hookBefore
            if (!isComposingInInputBox(service) || !engine.hasActiveTokens()) return@hookBefore
            val delta = param.args[0] as? Int ?: return@hookBefore
            if (delta == 0) {
                param.result = null
                return@hookBefore
            }

            val stepOnMain = Runnable {
                val ic = service.currentInputConnection ?: return@Runnable
                val composingLen = engine.lastDisplayLength().coerceAtLeast(engine.tokenCount()).coerceAtLeast(1)
                val extracted = runCatching { ic.getExtractedText(ExtractedTextRequest(), 0) }.getOrNull()
                val guessCandStart = if (extracted != null && extracted.selectionEnd >= composingLen) {
                    extracted.selectionEnd - composingLen
                } else {
                    -1
                }
                val decision = engine.onKeyboardSwipeStep(
                    isComposingInInputBox = isComposingInInputBox(service),
                    deltaSteps = delta,
                    fallbackCandidatesStart = guessCandStart,
                    nowMs = SystemClock.elapsedRealtime()
                )
                if (decision is ComposingCursorEngine.SwipeCursorDecision.Stepped) {
                    runCatching {
                        ic.setSelection(decision.targetAbsPos, decision.targetAbsPos)
                    }
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                stepOnMain.run()
            } else {
                mainHandler.post(stepOnMain)
            }
            param.result = null
        }

        // Hook 6: WxHldService.j0(int lineNum) —— 组词滑动时禁止上下行 DPAD 跳转打断组词
        moveLineMethod?.hookBefore { param ->
            if (!isFeatureEnabled()) return@hookBefore
            val service = param.thisObject as? InputMethodService ?: return@hookBefore
            if (isComposingInInputBox(service) && engine.hasActiveTokens()) {
                param.result = null
            }
        }
    }

    private fun resolveIsComposingInInputBoxMethod(
        bridge: DexKitBridge?,
        serviceClass: Class<*>,
        baseHandlerClass: Class<*>?
    ): Method? {
        if (bridge != null && baseHandlerClass != null) {
            runCatching {
                val matched = bridge.findMethod {
                    matcher {
                        declaredClass(serviceClass.name)
                        paramCount = 0
                        returnType = "boolean"
                        usingFields {
                            add {
                                declaredClass(serviceClass.name)
                                type(baseHandlerClass.name)
                            }
                        }
                    }
                }.asSequence()
                    .mapNotNull { runCatching { it.getMethodInstance(serviceClass.classLoader!!) }.getOrNull() }
                    .firstOrNull { Modifier.isPrivate(it.modifiers) && it.name != "a2" && it.name != "b2" }
                if (matched != null) {
                    matched.isAccessible = true
                    return matched
                }
            }
        }
        return pickHostMethod(serviceClass, "d2") {
            it.parameterTypes.isEmpty() &&
                it.returnType == Boolean::class.javaPrimitiveType &&
                Modifier.isPrivate(it.modifiers) &&
                it.name != "a2" &&
                it.name != "b2"
        }
    }

    // endregion

    // region 4. 解锁键盘自带左右滑动移动光标 (com.tencent.wetype.plugin.hld.key.e)

    private fun hookKeyboardMoveCursor(bridge: DexKitBridge?, classLoader: ClassLoader) {
        val keyMoveClass = bridge?.findClass {
            searchPackages("com.tencent.wetype.plugin.hld.key")
            matcher { usingStrings("WxIme.ImeKeyboardMoveCursorListener") }
        }?.asSequence()
            ?.mapNotNull { runCatching { it.getInstance(classLoader) }.getOrNull() }
            ?.firstOrNull { cls ->
                cls.declaredMethods.any {
                    it.parameterTypes.size == 3 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                        !it.parameterTypes[2].isPrimitive &&
                        it.returnType == Boolean::class.javaPrimitiveType
                }
            }
            ?: loadClassOrNull(KEY_MOVE_CURSOR_FALLBACK, classLoader)

        if (keyMoveClass == null) {
            Log.e("[$TAG] ImeKeyboardMoveCursorListener (key.e) not resolved")
            return
        }

        val checkEnableMethod = pickHostMethod(keyMoveClass, "g") {
            it.parameterTypes.size == 3 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                !it.parameterTypes[2].isPrimitive &&
                it.returnType == Boolean::class.javaPrimitiveType
        }
        val handleUpMethod = bridge?.findMethod {
            matcher {
                declaredClass(keyMoveClass.name)
                paramCount = 0
                returnType = "void"
                usingStrings("handleUp")
            }
        }?.asSequence()
            ?.mapNotNull { runCatching { it.getMethodInstance(classLoader) }.getOrNull() }
            ?.firstOrNull()
            ?: pickHostMethod(keyMoveClass, "o") {
                it.parameterTypes.isEmpty() &&
                    it.returnType == Void.TYPE &&
                    Modifier.isPrivate(it.modifiers)
            }

        // 解锁仅针对：1）当前确在输入框显示拼音/候选（WxHldService.d2() == true）；
        // 2）横向拖动超过屏幕宽度 20% 门槛；3）非符号/上滑弹窗态。
        checkEnableMethod?.hookAfter { param ->
            if (param.result == true || !isFeatureEnabled()) return@hookAfter
            val service = activeService ?: return@hookAfter
            if (!isComposingInInputBox(service) || !engine.hasActiveTokens()) return@hookAfter

            val xDistance = param.args[0] as? Int ?: return@hookAfter
            val screenWidth = service.resources.displayMetrics.widthPixels
            val startThresholdPx = (screenWidth * SWIPE_START_WIDTH_RATIO).toInt()
            if (xDistance <= startThresholdPx) return@hookAfter

            if (isFloatPopupUpperSliding()) return@hookAfter
            param.result = true
        }

        // 抬手时保持 e.o() 清理触摸监听，但阻止其调用 updateAroundText 打断当前拼音组词。
        handleUpMethod?.hookBefore {
            if (!isFeatureEnabled()) return@hookBefore
            val service = activeService
            if (isComposingInInputBox(service) && engine.hasActiveTokens()) {
                keyboardMoveCursorUpDepth.set((keyboardMoveCursorUpDepth.get() ?: 0) + 1)
            }
        }
        handleUpMethod?.hookAfter {
            val depth = keyboardMoveCursorUpDepth.get() ?: 0
            if (depth > 0) {
                keyboardMoveCursorUpDepth.set((depth - 1).coerceAtLeast(0))
            }
        }
    }

    private fun resolveFloatGuards(classLoader: ClassLoader) {
        runCatching {
            val floatClass = loadClassOrNull(FLOAT_POPUP_FALLBACK, classLoader)
            if (floatClass != null) {
                floatPopupInstance = floatClass.declaredFields
                    .firstOrNull { Modifier.isStatic(it.modifiers) && it.type == floatClass }
                    ?.apply { isAccessible = true }
                    ?.get(null)
                floatPopupUpperSlidingMethod = floatClass.declaredMethods.firstOrNull {
                    it.name == "Z" &&
                        it.parameterTypes.isEmpty() &&
                        it.returnType == Boolean::class.javaPrimitiveType
                }?.apply { isAccessible = true }
            }
        }
    }

    private fun isFloatPopupUpperSliding(): Boolean {
        val inst = floatPopupInstance ?: return false
        val method = floatPopupUpperSlidingMethod ?: return false
        return runCatching { (method.invoke(inst) as? Boolean) ?: false }.getOrDefault(false)
    }

    // endregion
}
