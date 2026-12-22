package com.yuyan.inputmethod.core

import android.os.SystemClock
import android.view.KeyEvent
import com.yuyan.imemodule.prefs.AppPrefs
import com.yuyan.imemodule.service.DecodingInfo
import com.yuyan.inputmethod.RimeEngine
import com.yuyan.inputmethod.util.ImeLog
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

object Kernel {

    // 中英/方案切换：方案加载丢后台线程，键盘布局先切（见 initImeSchemaAsync）
    private val schemaSwitchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "yuyan-schema-switch").apply { isDaemon = true }
    }
    private val schemaSwitchGen = AtomicInteger(0)
    @Volatile
    private var pendingSchemaSwitch: Future<*>? = null
    @Volatile
    private var requestedSchema: String = ""

    /** 后台换方案还在跑？（主线程碰引擎前据此决定等还是跳过） */
    fun isSchemaSwitchPending(): Boolean = pendingSchemaSwitch?.isDone == false

    /** 等后台换方案完成；没在换方案时立即返回。 */
    fun awaitSchemaSwitch() {
        val f = pendingSchemaSwitch ?: return
        pendingSchemaSwitch = null
        try {
            f.get()
        } catch (_: Throwable) {
        }
    }

    /** 中英/方案切换：调用方立刻返回，方案后台加载（键盘布局不等方案加载完） */
    fun initImeSchemaAsync(schema: String, tag: String) {
        requestedSchema = schema
        val gen = schemaSwitchGen.incrementAndGet()
        pendingSchemaSwitch = schemaSwitchExecutor.submit {
            // 连续切换时只跑最后一次：已经被新请求取代就跳过这次加载
            if (gen != schemaSwitchGen.get()) return@submit
            try {
                val t0 = SystemClock.elapsedRealtime()
                RimeEngine.selectSchema(schema)
                val t1 = SystemClock.elapsedRealtime()
                nativeUpdateImeOption()
                val t2 = SystemClock.elapsedRealtime()
                ImeLog.d("[switch] $tag $schema selectSchema=${t1 - t0}ms updateOption=${t2 - t1}ms（后台）")
            } catch (t: Throwable) {
                ImeLog.d("[switch] $tag $schema 后台换方案失败: ${t.message}")
            }
        }
    }

    // 初始化输入法
    @Synchronized
    fun initImeSchema(schema: String) {
        awaitSchemaSwitch()
        requestedSchema = schema
        RimeEngine.selectSchema(schema)
        nativeUpdateImeOption()
    }

    fun getCurrentRimeSchema(): String {
        // 后台换方案还没完成：返回目标方案名，不去抢引擎锁（否则主线程要等方案加载完）
        if (isSchemaSwitchPending()) return requestedSchema
        return RimeEngine.getCurrentRimeSchema()
    }

    // 传入一个键码
    fun inputKeyCode(event: KeyEvent) {
        // 方案切换还没落地就先等它（键盘布局早已切好，只有真要打字时才等）
        awaitSchemaSwitch()
        RimeEngine.onNormalKey(event)
    }

    // 是否输入完毕，等待上屏。
    val isFinish: Boolean
        get() = RimeEngine.isFinish()

    val candidates: List<CandidateListItem>
        get() = RimeEngine.showCandidates

    val nextPageCandidates: Array<CandidateListItem>
        get() = RimeEngine.getNextPageCandidates()

    // 拿到候选词拼音
    val prefixs: Array<String>
        get() = RimeEngine.getPrefixs()

    // 选择某个候选拼音
    fun selectPrefix(index: Int) {
        RimeEngine.selectPinyin(index)
    }

    // 执行选择动作，选择了index指向的词语
    fun getWordSelectedWord(index: Int) {
        if (DecodingInfo.isAssociate) RimeEngine.selectAssociation(index)
        else if(!isFinish)RimeEngine.selectCandidate(index)
    }

    // 最上端拼音行
    val wordsShowPinyin: String
        get() = RimeEngine.showComposition

    // 得到即将上屏的候选词
    val commitText: String
        get() = RimeEngine.preCommitText

    // 删除操作
    fun deleteAction() {
        RimeEngine.onDeleteKey()
    }

    // 重置输入状态
    fun reset() {
        RimeEngine.reset()
    }

    // 释放内存
    fun resetIme() {
        awaitSchemaSwitch()
        RimeEngine.destroy()
        initImeSchema(AppPrefs.getInstance().internal.pinyinModeRime.getValue())
    }

    // 根据输入的字符查询候选词
    fun getAssociateWord(words: String) {
        RimeEngine.predictAssociationWords(words)
    }

    // 刷新引擎配置
    fun nativeUpdateImeOption() {
        val chineseFanTi = AppPrefs.getInstance().input.chineseFanTi.getValue()
        RimeEngine.setImeOption("traditionalization", chineseFanTi)
        val emojiInput = AppPrefs.getInstance().input.emojiInput.getValue()
        RimeEngine.setImeOption("emoji", emojiInput)
    }

    fun setCharCase(charCase: Int) {
        RimeEngine.setCharCase(charCase)
    }
}