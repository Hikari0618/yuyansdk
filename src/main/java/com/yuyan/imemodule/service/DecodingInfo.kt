package com.yuyan.imemodule.service

import android.view.KeyEvent
import androidx.lifecycle.MutableLiveData
import com.yuyan.imemodule.application.CustomConstant
import com.yuyan.imemodule.manager.InputModeSwitcher
import com.yuyan.inputmethod.core.CandidateListItem
import com.yuyan.inputmethod.core.Kernel
import com.yuyan.inputmethod.core.Rime

/**
 * 词库解码操作对象
 */
object DecodingInfo {

    var activeCandidate = 0  //当前显示候选词位置
    var activeCandidateBar = 0  //当前显示候选词位置
    // 候选词列表
    val candidatesLiveData = MutableLiveData<List<CandidateListItem>>()
    // 是否是联想词
    var isAssociate = false

    /**
     * 重置
     */
    fun reset() {
        // @ 邮箱联想期间：任何 reset 都不真的清空候选。
        // 松手/光标回调会顺手 reset，之前邮箱列表就是被这一下清掉的（用户实测「一松手就消失」）。
        if (keepCandidatesOnReset) return
        isAssociate = false
        activeCandidate = 0
        activeCandidateBar = 0
        candidatesLiveData.value = emptyList()
        Kernel.reset()
    }

    /** true 时 reset() 不清候选（@ 邮箱联想用，真正打字/选词前会关掉） */
    var keepCandidatesOnReset = false

    val isCandidatesEmpty: Boolean
        // 候选词列表是否为空
        get() = candidatesLiveData.value.isNullOrEmpty()

    val candidateSize: Int
        // 候选词列表是否为空
        get() = if(isCandidatesEmpty) 0 else candidatesLiveData.value!!.size


    val candidates: List<CandidateListItem>
        // 候选词列表是否为空
        get() = candidatesLiveData.value?:emptyList()

    // 增加拼写字符
    fun inputAction(event: KeyEvent) {
        activeCandidate = 0
        activeCandidateBar = 0
        Kernel.inputKeyCode(event)
        isAssociate = false
    }

    /**
     * 选择拼音
     * @param position 选择的position
     */
    fun selectPrefix(position: Int) {
        activeCandidate = 0
        activeCandidateBar = 0
        Kernel.selectPrefix(position)
    }

    val prefixs: Array<String>  //获取拼音组合
        get() = Kernel.prefixs

    /**
     * 删除
     */
    fun deleteAction() {
        activeCandidate = 0
        activeCandidateBar = 0
        if(!isEngineFinish)Kernel.deleteAction()
        else reset()
    }


    val isEngineFinish: Boolean
        get() = Kernel.isFinish

    /**
     * 词库型英语方案（万象英语等）下的「原始输入串」。
     *
     * 这类方案在引擎里会把输入重新分词、并做拼写提示：敲 hikari，引擎的 preedit 是
     * "hike ari"（hike + ari 两段）。待编辑区和回车都直接取 preedit，于是：
     *   · 待编辑区显示成 "hike ari"（和候选一模一样，看不出自己敲的是什么）
     *   · 回车提交 "hike ari" 去掉分隔符 = "hikeari"（用户实测，想要的 hikari 打不出来）
     * 这里改用引擎的原始输入（Rime.getRimeInput()，即用户实际敲的按键串）。
     *
     * 只对「词库型英语方案」生效：自带 english 方案走 ascii 直输，本来就不该有组合串；
     * 中文方案（含双拼）的显示串要按音节/双拼规则重排，不能用原始输入。
     */
    private fun rawInputForDictEnglish(): String {
        if (!InputModeSwitcher.isEnglish) return ""
        if (Rime.getCurrentRimeSchema() == CustomConstant.SCHEMA_EN) return ""
        return Rime.getRimeInput()
    }

    val composingStrForDisplay: String   //获取显示的拼音字符串/
        get() = Kernel.wordsShowPinyin

    /**
     * librime 把「反查：拆分|笔画」这类提示也渲染进 preedit，用 〔〕 包着。
     * 它是引擎的注释、不是输入内容，上屏前统一剔掉 —— 按分隔符剔，不去认具体文案。
     */
    private val rimeCommentRegex = Regex("〔[^〕]*〕")

    private fun stripRimeComments(text: String) = text.replace(rimeCommentRegex, "")

    /** 引擎当前是否还在组合（preedit 非空；可能只剩注释） */
    val hasComposition: Boolean
        get() = Rime.compositionText.isNotEmpty()

    val composingStrForCommit: String   // 获取输入的拼音字符串（用于回车/上屏）
        get() {
            // 必须用「引擎原始输入」而不是显示串：显示串里的空格/撇号只是音节分隔符，
            // 而且显示串可能已被换成全拼或带声调注释。直接提交显示串会把分隔符一起上屏
            // （用户实测：输入 iiii 回车得到 "ii ii"）。
            val dictEnglishRaw = rawInputForDictEnglish()
            if (dictEnglishRaw.isNotEmpty()) return dictEnglishRaw
            val raw = stripRimeComments(Rime.compositionText)
                .filter { it.code <= 0xFF }      // 去掉引擎插入的提示字符（如 U+2038 光标符）
                .replace("'", "")
                .replace(" ", "")
            if (raw.isNotEmpty()) return raw
            // 引擎没有 preedit（例如英文模式）时退回显示串，同样去掉分隔符
            return stripRimeComments(Kernel.wordsShowPinyin).replace("'", "").replace(" ", "")
                .ifEmpty { getCandidate(0)?.text ?: "" }
        }

    /**
     * 「原样上屏」用的组合串：preedit 里已选定的中文 + 还没消化的残余字母。
     *
     * [composingStrForCommit] 会把所有非 ASCII 字符滤掉（它是给英文组合区 / 纯字母上屏用的）。
     * 但「选过词、后面的输入又拼不出音节」时，preedit 是「播放器qwww」这种形态，
     * 用 composingStrForCommit 上屏就只剩 qwww，已选的中文被丢掉 —— 用户实测。
     */
    val composingStrForRawCommit: String
        get() {
            val dictEnglishRaw = rawInputForDictEnglish()
            if (dictEnglishRaw.isNotEmpty()) return dictEnglishRaw
            val preedit = Rime.compositionText
            val stripped = stripRimeComments(preedit)
            // preedit 整段就是引擎注释（反查提示之类）→ 没有可上屏的内容
            if (stripped != preedit && stripped.isBlank()) return ""
            val text = stripped
                // 去掉 U+2038 之类的提示/光标符，保留 ASCII 与 CJK（≥ 0x2E80）
                .filter { it.code <= 0xFF || it.code >= 0x2E80 }
                .replace("'", "")
                .replace(" ", "")
            if (text.isNotEmpty()) return text
            return composingStrForCommit
        }

    val nextPageCandidates: Int   // 获取下一页的候选词
        get() {
            val cands = Kernel.nextPageCandidates
            if (cands.isNotEmpty()) {
                candidatesLiveData.postValue(candidatesLiveData.value?.plus(cands))
                return cands.size
            }
            return 0
        }

    /**
     * 选择一个候选词，且重新获取候选词列表
     */
    fun chooseDecodingCandidate(candId: Int): String {
        activeCandidate = 0
        activeCandidateBar = 0
        var candidate: String
        if(!isEngineFinish || isAssociate) { // Rime和联想
            if (candId >= 0) Kernel.getWordSelectedWord(candId)
            val newCandidates = Kernel.candidates
            candidate = if (newCandidates.isNotEmpty()) Kernel.commitText
            else if (candId in 0..<candidateSize) Kernel.commitText.ifEmpty { candidatesLiveData.value!![candId].text }
            else ""
            candidatesLiveData.value = newCandidates
        } else {  // 手写
            candidate = if (candId in 0..<candidateSize) candidatesLiveData.value!![candId].text  else ""
            reset()
        }
        return candidate
    }

    /**
     * 对输入的拼音进行查询。
     */
    fun updateDecodingCandidate() {
        // @ 邮箱联想期间，引擎的空候选不要覆盖我们的域名列表
        if (keepCandidatesOnReset && !candidatesLiveData.value.isNullOrEmpty()) {
            com.yuyan.inputmethod.util.ImeLog.d("[email] updateDecodingCandidate 被挡住(keep)")
            return
        }
        activeCandidate = 0
        activeCandidateBar = 0
        candidatesLiveData.value = Kernel.candidates
    }

    /**
     * 获得指定的候选词
     */
    fun getCandidate(candId: Int): CandidateListItem? {
        return candidatesLiveData.value?.getOrNull(candId)
    }

    // 更新候选词
    fun cacheCandidates(words: Array<CandidateListItem>, associate: Boolean = false) {
        com.yuyan.inputmethod.util.ImeLog.d("[ui] cacheCand n=${words.size} assoc=$associate first='${words.firstOrNull()?.text ?: ""}'")
        isAssociate = associate
        activeCandidate = 0
        activeCandidateBar = 0
        candidatesLiveData.value = words.asList()
    }

    /**
     * 打开分词页面（照同文 Trime 的 SegmentsWindow）。
     * 切词结果不塞进候选区，而是新开一个页面：可多选、可按住滑行选择，再一起上屏。
     */
    fun segmentClipboardSuggestion(content: String): Boolean {
        com.yuyan.inputmethod.util.ImeLog.d("[seg] 请求分词 len=${content.length} content='${content.take(20)}'")
        if (content.isBlank()) {
            com.yuyan.inputmethod.util.ImeLog.d("[seg] 内容为空，返回")
            return false
        }
        // 分词只切前 20000 字：ICU BreakIterator 在主线程上是 O(n)，25 万字要卡好几秒
        // （配合剪贴板已不再截断入库，长文本很容易走到这里）。分词页正文仍显示完整 content，
        // 超出部分只是不参与切词。
        val tokenizeSrc = if (content.length > 20000) content.take(20000) else content
        val wordCount = com.yuyan.imemodule.utils.WordTokenizer.tokenize(tokenizeSrc).size
        com.yuyan.inputmethod.util.ImeLog.d("[seg] 切词结果 words=$wordCount")
        if (wordCount == 0) {
            com.yuyan.inputmethod.util.ImeLog.d("[seg] 切不出词，返回")
            return false
        }
        com.yuyan.imemodule.keyboard.container.SegmentsContainer.sourceText = content
        com.yuyan.imemodule.keyboard.container.SegmentsContainer.pendingReset = true
        val km = com.yuyan.imemodule.keyboard.KeyboardManager.instance
        com.yuyan.inputmethod.util.ImeLog.d("[seg] 切换前 current=${km.currentContainer?.javaClass?.simpleName}")
        km.switchKeyboard(com.yuyan.imemodule.keyboard.KeyboardManager.KeyboardType.SEGMENTS)
        com.yuyan.inputmethod.util.ImeLog.d("[seg] 切换后 current=${km.currentContainer?.javaClass?.simpleName}")
        return true
    }

    /**
     * 根据输入的字符查询候选词
     */
    fun getAssociateWord(words: String) {
        isAssociate = true
        Kernel.getAssociateWord(words)
    }
}