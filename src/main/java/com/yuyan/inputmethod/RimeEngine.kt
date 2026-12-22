package com.yuyan.inputmethod

import android.view.KeyEvent
import com.yuyan.imemodule.application.CustomConstant
import com.yuyan.imemodule.application.Launcher
import com.yuyan.imemodule.manager.InputModeSwitcher
import com.yuyan.imemodule.prefs.AppPrefs
import com.yuyan.imemodule.utils.StringUtils
import com.yuyan.inputmethod.core.CandidateListItem
import com.yuyan.inputmethod.core.Kernel
import com.yuyan.inputmethod.core.Rime
import com.yuyan.inputmethod.data.InputKey
import com.yuyan.inputmethod.data.KeyRecordStack
import com.yuyan.inputmethod.util.DoublePinYinUtils
import com.yuyan.inputmethod.util.ImeLog
import com.yuyan.inputmethod.util.LX17PinYinUtils
import com.yuyan.inputmethod.util.QwertyPinYinUtils
import com.yuyan.inputmethod.util.T9PinYinUtils
import java.io.File
import java.util.Locale

object RimeEngine {
    private val keyRecordStack = KeyRecordStack()
    private var pinyins: Array<String> = emptyArray() // 候选词界面的候选拼音列表
    @Volatile
    var showCandidates: List<CandidateListItem> = emptyList() // 所有待展示的候选词
    @Volatile
    var showComposition: String = "" // 候选词上方展示的拼音
    @Volatile
    var preCommitText: String = "" // 待提交的文字
    /** 引擎拒绝按键（ascii 直输模式 / 方案不认的键）时，该按键应原样上屏的字符。
     *  没有这个回退，英文模式下的按键会被静默丢弃 → 打不出字母。 */
    var pendingRawCommit: String = ""
    private var customPhraseSize: Int = 0 // 自定义引擎候选词长度
    const val MASK_CASE_LOWER = 0
    private var charCase = 0x0000
    /** 当前联想候选来自方案自身（万象「弹出预测」的空分段），而不是内置标点联想 */
    @Volatile
    private var schemaPrediction = false
    /** 最近一次引擎上屏的文本：判断光标是否还紧跟在这个词后面 */
    @Volatile
    private var lastCommitText = ""
    fun init() {
        Rime.getInstance(false)
    }

    fun selectSchema(mod: String): Boolean {
        keyRecordStack.clear()
        charCase = MASK_CASE_LOWER
        schemaPrediction = false
        lastCommitText = ""
        showCandidates = emptyList()
        showComposition = ""
        preCommitText = ""
        Rime.startup(Launcher.instance.context, false)
        return Rime.selectSchema(mod)
    }

    fun getCurrentRimeSchema(): String {
        return Rime.getCurrentRimeSchema()
    }

    /**
     * 是否输入完毕
     */
    fun isFinish(): Boolean {
        return keyRecordStack.isEmpty()
    }

    private val digitT9Cache = HashMap<String, Boolean>()

    /**
     * 方案是不是「数字型九键」—— 把字母折成数字的那类方案：
     *   · 万象九键 wanxiang_t9：xlit/A-Z/22233344455566677778889999/
     *   · 雾凇九键 t9        ：derive/[abc]/2/ … derive/[wxyz]/9/
     *   · 内置 t9_pinyin     ：xlit/A-Z/AAADDDGGGJJJMMMPPPPTTTWWWW/（字母型，不算）
     * 命中说明它要的是数字键位，九键键盘得发 2~9 而不是键位字母。
     */
    fun isDigitT9Schema(schemaId: String): Boolean {
        val f = File(CustomConstant.RIME_DICT_PATH, "$schemaId.schema.yaml")
        val key = "$schemaId:${if (f.exists()) f.lastModified() else 0}"
        digitT9Cache[key]?.let { return it }
        val result = runCatching {
            if (!f.exists()) return@runCatching false
            f.readText().lineSequence().any { line ->
                val t = line.trim().removePrefix("- ").trim()
                DIGIT_COLLAPSE.containsMatchIn(t) || DIGIT_DERIVE.containsMatchIn(t)
            }
        }.getOrDefault(false)
        digitT9Cache[key] = result
        return result
    }

    /** xlit/ABCDEF…/222333…/ —— 整表折成数字 */
    private val DIGIT_COLLAPSE = Regex("""^xlit/[A-Za-z]+/[0-9]{3,}""")
    /** derive/[abc]/2/ —— 字母类折成单个数字 */
    private val DIGIT_DERIVE = Regex("""^derive/\[[A-Za-z]+\]/[0-9]/""")

    /**
     * 键盘键位字母 → 方案的九键数字（A/D/G/J/M/P/T/W → 2~9）。
     * 只在「九键布局 + 数字型方案」时用；其余情况原样返回。
     */
    fun t9DigitFor(keyChar: Int): Int {
        if (InputModeSwitcher.skbLayout != InputModeSwitcher.MASK_SKB_LAYOUT_T9_PINYIN) return keyChar
        if (!isDigitT9Schema(Rime.getCurrentRimeSchema())) return keyChar
        return when (keyChar.toChar().uppercaseChar()) {
            'A' -> '2'.code
            'D' -> '3'.code
            'G' -> '4'.code
            'J' -> '5'.code
            'M' -> '6'.code
            'P' -> '7'.code
            'T' -> '8'.code
            'W' -> '9'.code
            else -> keyChar
        }
    }

    fun onNormalKey(event: KeyEvent) {
        val keyCode = event.keyCode
        val rawChar = if(keyCode == KeyEvent.KEYCODE_APOSTROPHE) if(isFinish()) '/'.code else '\''.code
            else if (event.unicodeChar != 0) event.unicodeChar
            else android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
                .get(keyCode, event.metaState)
        // 数字型九键（万象九键、雾凇九键…）：方案要的是 2~9，键盘发的是键位字母，这里换算
        val keyChar = t9DigitFor(rawChar)
        // mask 是 rime 修饰键掩码（Shift/Ctrl…），不是 KeyEvent.action；统一传 0
        val pushed = keyRecordStack.pushKey(event)
        val ret = if (pushed) Rime.processKey(keyChar, 0) else false
        ImeLog.d("[${Rime.getCurrentRimeSchema()}] key char=$keyChar('${keyChar.toChar()}') pushed=$pushed rimeRet=$ret")
        // 引擎没消费这个键（ascii 直输模式，或方案不认这个键）且当前没有组合：
        // 记下原样字符交给上层上屏。此前直接丢弃，表现为英文模式打不出字母。
        pendingRawCommit =
            if (!ret && keyChar > 0 && Rime.compositionText.isEmpty()) keyChar.toChar().toString() else ""
        updateCandidatesOrCommitText()
    }

    fun onDeleteKey() {
        processDelAction()
        updateCandidatesOrCommitText()
    }

    fun selectCandidate(index: Int): String? {
        val indexReal = index - customPhraseSize
        Rime.selectCandidate(indexReal)
        keyRecordStack.pushCandidateSelectAction()
        return updateCandidatesOrCommitText()
    }

    fun getNextPageCandidates(): Array<CandidateListItem> {
        return if (Rime.hasRight()) {
            Rime.processKey(getRimeKeycodeByName("Page_Down"), 0)
           val candidates = Rime.getRimeContext()!!.candidates
            when (charCase) {
                KeyEvent.META_SHIFT_ON -> {
                    for (item in candidates) {
                        item.text = item.text.lowercase().replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
                    }
                }
                KeyEvent.META_CAPS_LOCK_ON -> {
                    for (item in candidates) {
                        item.text = item.text.uppercase()
                    }
                }
                else -> {
                    for (item in candidates) {
                        item.text = item.text.lowercase()
                    }
                }
            }
            candidates
        } else emptyArray()
    }

    fun selectPinyin(index: Int) {
        val pinyinKey = keyRecordStack.pushPinyinSelectAction(pinyins[index]) ?: return
        Rime.replaceKey(pinyinKey.posInInput, pinyinKey.t9Keys().length, pinyinKey.pinyin())
        updateCandidatesOrCommitText()
    }

    fun predictAssociationWords(text: String) {
        pinyins = emptyArray()
        // 后台换方案中：新方案上下文未就绪，先不弹联想
        if (Kernel.isSchemaSwitchPending()) {
            schemaPrediction = false
            showCandidates = emptyList()
            showComposition = ""
            return
        }
        // 方案开了「弹出预测」（万象 v18.3+）：候选由方案的空分段给出，内置标点联想避让
        if (isSchemaPopupPredict()) {
            // onUpdateSelection 只取光标前 10 个字，长词取尾部比对
            val expected = lastCommitText.takeLast(10)
            if (expected.isEmpty() || !text.endsWith(expected)) {
                // 光标不紧跟刚上屏的词：收起方案的联想段
                schemaPrediction = false
                showCandidates = emptyList()
                showComposition = ""
                Rime.clearComposition()
                return
            }
            val cands = Rime.contextCandidates()
            schemaPrediction = cands.isNotEmpty()
            showCandidates = cands.map { CandidateListItem(it.comment, it.text) }
            showComposition = ""
            return
        }
        schemaPrediction = false
        // ★ 联想和组合是互斥的两个状态。用户移动光标（点别处/方向键）时，引擎里可能
        //   还留着上一次的组合串（preedit）。只把界面切到联想、不清引擎的话，下一键
        //   processKey 会在旧组合后面接着长 —— 用户实测：待编辑区消失、出现预测词，
        //   再打字母，旧的「播放器qwww」又整个冒回来，而不是从空开始。
        Rime.clearComposition()
        keyRecordStack.clear()
        if (text.isNotEmpty()) {
            showCandidates = buildList {
                val words = Rime.getAssociateList(text)
                val firstFive = words.take(5)
                addAll(firstFive.filterNotNull().map { CandidateListItem("", it) })
                addAll(CustomEngine.predictAssociationWordsChinese(text).map { CandidateListItem("", it) })
                val remaining = words.drop(5)
                addAll(remaining.filterNotNull().map { CandidateListItem("", it) })
            }
            showComposition = ""
        }
    }

    /** 方案是否处于「弹出预测」档（万象三态开关：关闭预测 / 上下文调频 / 弹出预测） */
    private var lastPopupPredictLogged = -1
    private fun isSchemaPopupPredict(): Boolean {
        val v = runCatching { Rime.getRimeOption("user_predict_post") }.getOrDefault(false)
        val iv = if (v) 1 else 0
        if (iv != lastPopupPredictLogged) {
            lastPopupPredictLogged = iv
            ImeLog.d("[predict] 弹出预测开关=$iv")
        }
        return v
    }

    fun selectAssociation(index: Int) {
        val indexReal = index - customPhraseSize
        if (schemaPrediction) {
            // 方案预测候选挂在空分段上：走引擎选词（提交并触发下一轮预测）
            Rime.selectCandidate(indexReal)
            val committed = updateCandidatesOrCommitText()
            preCommitText = committed ?: (showCandidates.getOrNull(indexReal)?.text ?: "")
            return
        }
        Rime.chooseAssociate(indexReal)
        updateCandidatesOrCommitText()
        preCommitText = showCandidates.getOrNull(indexReal)?.text?:""
    }

    fun reset() {
        showCandidates = emptyList()
        pinyins = emptyArray()
        showComposition = ""
        preCommitText = ""
        schemaPrediction = false
        lastCommitText = ""
        keyRecordStack.clear()
        // 后台换方案中别去抢引擎锁（主线程会等方案加载完）
        if (!Kernel.isSchemaSwitchPending()) Rime.clearComposition()
        if(charCase == KeyEvent.META_SHIFT_ON) charCase = MASK_CASE_LOWER
    }

    fun destroy() = Rime.destroy()

    fun processDelAction() {
        when (val lastKey = keyRecordStack.pop()) {
            is InputKey.PinyinKey -> {
                val pinyinKey = keyRecordStack.restorePinyinToT9Key(lastKey) ?: return
                replacePinyinWithT9Keys(pinyinKey)
            }
            InputKey.SelectPinyinAction -> {
                val pinyinKey = keyRecordStack.restorePinyinToT9Key() ?: return
                replacePinyinWithT9Keys(pinyinKey)
            }
            is InputKey.Apostrophe -> {
                if (!lastKey.dummy) {
                    Rime.processKey(getRimeKeycodeByName("BackSpace"), 0)
                }
            }
            else -> {
                Rime.processKey(getRimeKeycodeByName("BackSpace"), 0)
            }
        }
    }

    private fun replacePinyinWithT9Keys(pinyinKey: InputKey.PinyinKey) {
        /**
         * 当前输入状态是“你h”时，引擎默认删除行为是“ni”（删除h并且删除“你”的选中状态）
         * 可能存在引擎操作栈与记录的操作栈不一样的问题
         * 临时方案，尝试不同长度的替换，至少保证可以把拼音回退成9键
         */
        if (!Rime.replaceKey(pinyinKey.posInInput, pinyinKey.inputKeyLength, pinyinKey.t9Keys())) {
            Rime.replaceKey(pinyinKey.posInInput, pinyinKey.pinyinLength, pinyinKey.t9Keys())
        }
    }

    /** 光标在待编辑区里被移动后，按新位置重新向引擎取一次候选。
     *  引擎的候选菜单本来就随 caret 重算（librime ConcreteEngine::Compose 用
     *  input.substr(0, caret_pos) 重组），但 showCandidates 是按键时缓存下来的字段，
     *  不主动刷新的话候选区会停在旧光标位置的结果上，要再按一次键才更新。 */
    fun refreshCandidatesAfterCaretMove() {
        updateCandidatesOrCommitText()
    }

    internal fun updateCandidatesOrCommitText(): String? {
        val rimeCommit = Rime.getRimeCommit()
        if (rimeCommit != null) {
            ImeLog.d("commit='${rimeCommit.commitText}'")
            keyRecordStack.clear()
            preCommitText = rimeCommit.commitText
            preCommitText = if (charCase == KeyEvent.META_SHIFT_ON) {
                preCommitText.lowercase().replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
            } else if (charCase == KeyEvent.META_CAPS_LOCK_ON) {
                preCommitText.uppercase()
            } else {
                preCommitText.lowercase()
            }
            lastCommitText = preCommitText
            showComposition = ""
            showCandidates = emptyList()
            return preCommitText
        }
        val candidates = Rime.getRimeContext()?.candidates?.asList() ?: emptyList()
        customPhraseSize = 0
        val compositionText = Rime.compositionText
        ImeLog.d("[ctx] cand=${candidates.size} comp='${compositionText}' eng=${InputModeSwitcher.isEnglish}")
        showCandidates = when {
            compositionText.isNotBlank() -> {
                val phrase = CustomEngine.processPhrase(compositionText.replace("\'", ""))
                if(InputModeSwitcher.isEnglish && StringUtils.isLetter(compositionText) &&
                    !compositionText.equals(candidates.first().text, ignoreCase = true) ){
                    phrase.add(0, compositionText)
                }
                customPhraseSize = phrase.size
                phrase.map { content -> CandidateListItem("📋", content) }.toMutableList().plus(candidates)
            }
            else -> candidates
        }
        var count = Rime.compositionText.count { it in 'A'..'Z' }
        if (count > 0) {
            keyRecordStack.forEachReversed { inputKey ->
                if (inputKey is InputKey.T9Key) inputKey.consumed = count-- <= 0
            }
        }
        var composition = getCurrentComposition(candidates)
        when (charCase) {
            KeyEvent.META_SHIFT_ON -> {
                for (item in showCandidates) item.text = item.text.lowercase().replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
                composition = composition.lowercase().replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
            }
            KeyEvent.META_CAPS_LOCK_ON -> {
                for (item in showCandidates) item.text = item.text.uppercase()
                composition = composition.uppercase()
            }
            else -> {
                for (item in showCandidates) item.text = item.text.lowercase()
                composition = composition.lowercase()
            }
        }
        val rimeSchema = Rime.getCurrentRimeSchema()
        pinyins = when (rimeSchema) {
            CustomConstant.SCHEMA_ZH_T9 -> {
                T9PinYinUtils.t9KeyToPinyin(compositionText.split('\'').firstOrNull { part -> part.isNotEmpty() && part.all { it.isUpperCase() } } ?: "")
            }
            CustomConstant.SCHEMA_ZH_DOUBLE_LX17 -> {
                LX17PinYinUtils.lx17KeyToPinyin(compositionText.split('\'').firstOrNull { part -> part.isNotEmpty() && part.all { it.isUpperCase() } } ?: "")
            }
            else -> {
                emptyArray()
            }
        }
        showComposition = composition
        preCommitText = ""
        return null
    }

    /**
     * 拿到候选词拼音组合
     */
    fun getPrefixs(): Array<String> {
        return pinyins
    }

    private fun getCurrentComposition(candidates: List<CandidateListItem>): String {
        val composition = Rime.compositionText
        val rimeSchema = Rime.getCurrentRimeSchema()
        // 词库型英语方案（万象英语等）：引擎把 hikari 切成 "hike ari"，显示串会跟候选一模一样，
        // 待编辑区就看不出自己敲的是什么。这里直接显示原始输入串。
        if (rimeSchema != CustomConstant.SCHEMA_EN && InputModeSwitcher.isEnglish) {
            val raw = Rime.getRimeInput()
            if (raw.isNotEmpty()) return raw
        }
        if(rimeSchema == CustomConstant.SCHEMA_EN) return ""
        if(composition.isEmpty()) return ""
        if(candidates.isEmpty()) return composition
        val comment = candidates.first().comment
        val result =  when {
            comment.isNotBlank() && comment.startsWith("~") -> composition
            rimeSchema == CustomConstant.SCHEMA_ZH_T9 -> {
                T9PinYinUtils.getT9Composition(composition, comment)
            }
            rimeSchema.startsWith(CustomConstant.SCHEMA_ZH_DOUBLE_FLYPY) -> {
                if(!AppPrefs.getInstance().keyboardSetting.keyboardDoubleInputKey.getValue()) composition
                else DoublePinYinUtils.getDoublePinYinComposition(rimeSchema, composition, comment)
            }
            else -> {
                QwertyPinYinUtils.getQwertyComposition(composition, comment)
            }
        }
        val finalResult = if (!composition.endsWith("'") && result.endsWith("'")) result.dropLast(1) else result
        // ★ 兜底：双拼的显示串由 DoublePinYinUtils 从「输入码 + 候选注释」反推拼音，
        //   注释缺失或格式与预期不符时（comment.split("'").zip(compositionList) 只按较短的一方配对）
        //   会算出空串，待编辑区于是整条空掉 —— 用户实测：小鹤打 nihc 到第 4 个键「待编辑栏全没了」
        //   （此时引擎其实有 100 个候选、组合串就是 nihc，纯粹是显示串算没了）。
        //   上面已判过 composition 非空，算不出来就退回原始输入码，保证待编辑区永不为空。
        return finalResult.ifEmpty { composition }
    }

    /**
     * 设置输入法搜索参数
     */
    fun setImeOption(option: String, value: Boolean) {
        Rime.setOption(option, value)
    }

    /**
     * 获取Rime定义键值
     */
    private fun getRimeKeycodeByName(name: String) : Int {
        return Rime.getRimeKeycodeByName(name)
    }

    fun setCharCase(charCase: Int) {
        this.charCase = charCase
    }

}