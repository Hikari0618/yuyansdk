package com.yuyan.imemodule.view

import android.content.Context
import android.util.AttributeSet
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.RecyclerView.OnScrollListener
import com.yuyan.imemodule.R
import com.yuyan.imemodule.adapter.CandidatesBarAdapter
import com.yuyan.imemodule.adapter.CandidatesMenuAdapter
import com.yuyan.imemodule.callback.CandidateViewListener
import com.yuyan.imemodule.application.CustomConstant
import com.yuyan.imemodule.data.flower.FlowerTypefaceMode
import com.yuyan.imemodule.data.menuSkbFunsPreset
import com.yuyan.imemodule.data.theme.ThemeManager
import com.yuyan.imemodule.database.DataBaseKT
import com.yuyan.imemodule.entity.SkbFunItem
import com.yuyan.imemodule.prefs.AppPrefs
import com.yuyan.imemodule.prefs.behavior.KeyboardOneHandedMod
import com.yuyan.imemodule.prefs.behavior.SkbMenuMode
import com.yuyan.imemodule.service.DecodingInfo
import com.yuyan.imemodule.singleton.EnvironmentSingleton.Companion.instance
import com.yuyan.imemodule.keyboard.KeyboardManager
import com.yuyan.imemodule.keyboard.container.CandidatesContainer
import com.yuyan.imemodule.keyboard.container.ClipBoardContainer
import com.yuyan.imemodule.keyboard.container.InputBaseContainer
import com.yuyan.imemodule.manager.layout.CustomLinearLayoutManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import splitties.dimensions.dp
import kotlin.math.abs
import kotlin.math.ceil

/**
 * 候选词集装箱
 */
class CandidatesBar(context: Context?, attrs: AttributeSet?) : RelativeLayout(context, attrs) {

    private lateinit var mCvListener: CandidateViewListener // 候选词视图监听器
    private lateinit var mRightArrowBtn: ImageView // 右边箭头按钮
    private lateinit var mMenuRightArrowBtn: ImageView
    private lateinit var mCandidatesDataContainer: LinearLayout //候选词视图
    private lateinit var mCandidatesMenuContainer: LinearLayout //控制菜单视图
    private lateinit var mComposingView: TextView // 组成字符串的View，用于显示输入的拼音。
    private var mCaretPos = -1        // 组合区光标位置（去掉分隔符后的下标），-1 = 未设置
    private var mCaretAfterSep = false // 光标停在分隔符后面（刚按过分词键 / 点在分隔符右侧）
    private var mCaretBaseText = ""   // 设置光标时的组合串，串一变标记作废
    private var mComposingExpanded = false  // 待编辑区是否已放大（点击定位后放大，上屏恢复）
    // 待编辑区横向滚动：长串输入时点击定位后能拖动查看/修改后面的字母
    private var mComposingDownX = 0f
    private var mComposingDownScroll = 0
    private var mComposingDragging = false
    private val mTouchSlop by lazy { android.view.ViewConfiguration.get(context!!).scaledTouchSlop }
    private lateinit var mRVCandidates: RecyclerView    //候选词列表
    private lateinit var mIvMenuSetting: ImageView
    /** 悬浮模式下允许把左上角菜单键当拖动把手（底部小横条贴到屏幕最下会被系统手势条抢占，
     *  用户无法再拖回来）。返回 true 表示已消费本次触摸；为 null 时不拦截（单击照常）。 */
    var onMenuKeyTouch: ((View, MotionEvent) -> Boolean)? = null
    private lateinit var mLlContainer: LinearLayout
    private lateinit var mFlowerType: TextView
    private lateinit var mCandidatesAdapter: CandidatesBarAdapter
    private lateinit var mRVContainerMenu:RecyclerView   // 候选词栏菜单
    private lateinit var mCandidatesMenuAdapter: CandidatesMenuAdapter
    private lateinit var candidatesData: LinearLayout //候选词视图
    /** 候选栏内容变化（待编辑文字/候选词出现或消失）时的回调：
     *  让 Service 重算 insets，触摸区才能跟着可见内容走。 */
    var onContentChanged: (() -> Unit)? = null
    private var activeCandNo:Int = 0

    fun initialize(cvListener: CandidateViewListener) {
        mCvListener = cvListener
        initMenuView()
        initCandidateView()
    }

    // 初始化候选词界面
    private fun initCandidateView() {
        if(!::mCandidatesDataContainer.isInitialized) {
            mCandidatesDataContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = GONE
            }
            mComposingView = TextView(context).apply {
                includeFontPadding = false
                setPadding(dp(10), 0, dp(10), 0)
                // 长串输入时允许横向滚动：否则后面的字母被裁掉，点不到也改不了
                isSingleLine = true
                setHorizontallyScrolling(true)
                // 拖动 = 横向滚动；点按 = 把光标移到该字母后面
                setOnTouchListener { v, event -> onComposingTouch(v as TextView, event) }
            }
            candidatesData = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            mRightArrowBtn = ImageView(context).apply {
                isClickable = true
                isEnabled = true
                setImageResource(R.drawable.sdk_level_list_candidates_display)
            }
            mRVCandidates = RecyclerView(context).apply {
                setItemAnimator(null)
                layoutParams = LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
                layoutManager =
                    CustomLinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            }
            mCandidatesAdapter = CandidatesBarAdapter(context)
            mCandidatesAdapter.setOnItemClickLitener { _: RecyclerView.Adapter<*>?, _: View?, position: Int ->
                mCvListener.onClickChoice(position)
            }
            mRVCandidates.setAdapter(mCandidatesAdapter)
            // 候选之间的淡分割线（英文方案下尤其需要：候选自带空格，和候选间距分不清）
            mRVCandidates.addItemDecoration(CandidateDividerDecoration(context))
            // 长按候选 → 「忘记该词」（借鉴同文）
            installCandidateLongPress()
            mRVCandidates.addOnScrollListener(object : OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        val layoutManager = recyclerView.layoutManager as LinearLayoutManager
                        DecodingInfo.activeCandidateBar =
                            layoutManager.findLastVisibleItemPosition()
                        val itemCount = recyclerView.adapter?.itemCount
                        if (KeyboardManager.instance.currentContainer !is CandidatesContainer && itemCount != null && DecodingInfo.activeCandidateBar >= itemCount - 1) {
                            DecodingInfo.nextPageCandidates
                        }
                    }
                }
            })
            mCandidatesDataContainer.addView(mComposingView)
            mCandidatesDataContainer.addView(candidatesData)
            this.addView(mCandidatesDataContainer, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        } else {
            (mRightArrowBtn.parent as ViewGroup).removeView(mRightArrowBtn)
            (mRVCandidates.parent as ViewGroup).removeView(mRVCandidates)
        }
        var candidatesHeight = instance.heightForCandidates
        mComposingView.layoutParams = LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT,
            if (mComposingExpanded) instance.heightForcomposing * 2 else instance.heightForcomposing
        )
        mRightArrowBtn.layoutParams = LinearLayout.LayoutParams(candidatesHeight, candidatesHeight, 0f).apply { marginEnd = dp(10) }
        candidatesData.layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, candidatesHeight)
        mRightArrowBtn.setOnClickListener { view: View ->
            when (val level = (view as ImageView).drawable.level) {
                2 -> mCvListener.onClickClearCandidate()
                else -> {
                    mCvListener.onClickMore(level)
                    view.drawable.setLevel(1 - level)
                }
            }
        }
        val oneHandedModSwitch = AppPrefs.getInstance().keyboardSetting.oneHandedModSwitch.getValue()
        val oneHandedMod = AppPrefs.getInstance().keyboardSetting.oneHandedMod.getValue()
        if (oneHandedModSwitch && oneHandedMod == KeyboardOneHandedMod.LEFT) {
            candidatesData.addView(mRightArrowBtn)
            candidatesData.addView(mRVCandidates, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, candidatesHeight, 1f))
        } else {
            candidatesData.addView(mRVCandidates, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, candidatesHeight, 1f))
            candidatesData.addView(mRightArrowBtn)
        }
        mComposingView.setTextSize(
            TypedValue.COMPLEX_UNIT_DIP,
            if (mComposingExpanded) instance.composingTextSize * 1.6f else instance.composingTextSize
        )
        mCandidatesAdapter.notifyChanged()
    }

    //初始化标题栏
    fun initMenuView() {
        if(!::mCandidatesMenuContainer.isInitialized) {
            this.removeAllViews()
            mCandidatesMenuContainer = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            mIvMenuSetting = ImageView(context).apply {
                setImageResource(R.drawable.sdk_level_candidates_menu_left)
                isClickable = true
                isEnabled = true
                setOnClickListener { mCvListener.onClickMenu(SkbMenuMode.SettingsMenu) }
                setOnTouchListener { v, e -> onMenuKeyTouch?.invoke(v, e) ?: false }
            }
            mLlContainer = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            mFlowerType = TextView(context).apply {
                setTextColor(ThemeManager.activeTheme.keyTextColor)
                setPadding(dp(10), 0, 0, 0)
            }
            val flowerTypefaces = arrayOf(FlowerTypefaceMode.Mars, FlowerTypefaceMode.FlowerVine, FlowerTypefaceMode.Messy, FlowerTypefaceMode.Germinate,
                FlowerTypefaceMode.Fog,FlowerTypefaceMode.ProhibitAccess, FlowerTypefaceMode.Grass, FlowerTypefaceMode.Wind, FlowerTypefaceMode.Disabled)
            val flowerTypefacesName = resources.getStringArray(R.array.FlowerTypeface)
            if (CustomConstant.flowerTypeface == FlowerTypefaceMode.Disabled) {
                mLlContainer.visibility = GONE
            } else {
                mFlowerType.text =
                    flowerTypefacesName[flowerTypefaces.indexOf(CustomConstant.flowerTypeface)]
            }
            mFlowerType.setOnClickListener { _: View ->
                val popupMenu = PopupMenu(context, mLlContainer).apply {
                    menuInflater.inflate(R.menu.flower_typeface_menu, menu)
                    setOnMenuItemClickListener { menuItem ->
                        val ids = listOf(R.id.flower_type_mars, R.id.flower_type_flowervine, R.id.flower_type_messy, R.id.flower_type_grminate,
                            R.id.flower_type_fog, R.id.flower_type_prohibitaccess, R.id.flower_type_grass, R.id.flower_type_wind, R.id.flower_type_disabled
                        )
                        val position = ids.indexOf(menuItem.itemId)
                        val select = flowerTypefaces[position]
                        mFlowerType.text = flowerTypefacesName[position]
                        CustomConstant.flowerTypeface = select
                        if (select == FlowerTypefaceMode.Disabled) {
                            mLlContainer.visibility = GONE
                        }
                        mCandidatesMenuAdapter.notifyChanged()// 刷新菜单栏
                        false
                    }
                }
                popupMenu.show()
            }
            mLlContainer.addView(mFlowerType, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            mRVContainerMenu = RecyclerView(context).apply {
                setItemAnimator(null)
                layoutManager = CustomLinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, true)
            }
            mCandidatesMenuAdapter = CandidatesMenuAdapter(context)
            mCandidatesMenuAdapter.setOnItemClickLitener { _: RecyclerView.Adapter<*>?, view: View?, position: Int ->
                val skbMenuMode = mCandidatesMenuAdapter.getMenuMode(position)
                if (skbMenuMode != null) onClickMenu(skbMenuMode, view)
            }
            mRVContainerMenu.setAdapter(mCandidatesMenuAdapter)
            mMenuRightArrowBtn = ImageView(context).apply {
                isClickable = true
                isEnabled = true
                setImageResource(R.drawable.ic_menu_arrow_down)
            }
            mMenuRightArrowBtn.setOnClickListener { _: View ->
                mCvListener.onClickMenu(SkbMenuMode.CloseSKB)
            }
            mCandidatesMenuContainer.addView(mIvMenuSetting)
            mCandidatesMenuContainer.addView(mLlContainer)
            mCandidatesMenuContainer.addView(mRVContainerMenu)
            mCandidatesMenuContainer.addView(mMenuRightArrowBtn)
            this.addView(
                mCandidatesMenuContainer,
                // 高度必须填满候选栏：容器自带 CENTER_VERTICAL，内容（menuHeight = 栏高*0.8）
                // 会居中。原来是 WRAP_CONTENT，容器只有内容那么高、又顶对齐，
                // 菜单图标就整体偏上（日志：bar=176 而 menuH=140，差了 36px）。
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            )
        }
        // 工具栏高度恢复原值（heightForCandidatesArea*0.8）：加 minHeight 上限的
        // 两次尝试都会让图标被遮/变小（用户反馈「两个版本前还是好好的」），不再动它。
        var menuHeight = (instance.heightForCandidatesArea * 0.8).toInt()
        mFlowerType.textSize = instance.candidateTextSize
        mIvMenuSetting.layoutParams = LinearLayout.LayoutParams(menuHeight, menuHeight, 0f).apply { marginStart = dp(10) }
        mMenuRightArrowBtn.layoutParams = LinearLayout.LayoutParams(menuHeight, menuHeight, 0f).apply { marginEnd = dp(10) }
        mLlContainer.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, menuHeight,0f)
        mRVContainerMenu.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, menuHeight, 1f)
        mCandidatesMenuAdapter.notifyChanged()  // 点击下拉菜单后，需要刷新菜单栏
    }

    private fun onClickMenu(skbMenuMode: SkbMenuMode, view: View?) {
        if(skbMenuMode == SkbMenuMode.ClearClipBoard){
            val contextWrapper = ContextThemeWrapper(context, R.style.Theme_AppTheme)
            val popupMenu = PopupMenu(contextWrapper, view).apply {
                menuInflater.inflate(R.menu.clear_clipboard, menu)
                setOnMenuItemClickListener { menuItem ->
                    when (menuItem.itemId) {
                        R.id.clear -> {
                            mCvListener.onClickClearClipBoard()
                        }
                    }
                    false
                }
            }
            popupMenu.show()
        } else {
            mCvListener.onClickMenu(skbMenuMode)
        }
    }

    // 增加窗口防抖机制
    private var pendingMenuJob: Job? = null
    private val serviceScope = MainScope()
    private var mClipboardSuggestionView: LinearLayout? = null

    /** 点建议行里被复制的内容时的回调（由 InputView 接上「直接上屏」） */
    var onSuggestionClick: ((String) -> Unit)? = null

    /** 候选栏里放自定义内容的那一行（分词页工具栏等） */
    private var mCustomRow: LinearLayout? = null

    /** 候选栏内互斥内容当前该显示哪一块（候选行/待编辑行/建议行/自定义行）。
     *  由 setCustomRow / showClipboardSuggestion / hideClipboardSuggestion 统一登记，
     *  showCandidates() 里的 applyRowMode() 只认这一个状态决定谁显示谁藏。
     *  此前各调用点各看各的 visibility（hideClipboardSuggestion 只在没有自定义行时
     *  才恢复候选行，showCandidates 又按 mCustomRow==VISIBLE 早退）——两边一旦不同步
     *  就互相打架，叉掉建议行后候选行和菜单栏都回不来（用户反馈「叉掉建议后整条都没了」）。 */
    private enum class RowMode { Normal, Suggestion, Custom }
    private var rowMode = RowMode.Normal

    /**
     * 用候选栏这一行显示自定义内容（如分词页的工具栏）；传 null 恢复候选栏。
     * 直接占用候选栏那一行，就不用担心分词页「盖不住」候选栏/菜单栏的问题。
     */
    fun setCustomRow(row: View?) {
        if (!::mCandidatesDataContainer.isInitialized) return
        val holder = mCustomRow ?: LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, instance.heightForCandidates
            )
        }.also {
            mCustomRow = it
            mCandidatesDataContainer.addView(it)
        }
        holder.removeAllViews()
        if (row == null) {
            // 建议行还开着时保持 Suggestion 模式：否则候选行会被恢复出来、把建议行
            //（数据容器的第三个子视图）挤出栏外裁掉 —— 表现就是复制后唤起键盘，
            // 建议行没了、只剩候选行里的右侧下拉箭头。
            if (mClipboardSuggestionView?.visibility != VISIBLE) {
                rowMode = RowMode.Normal
            }
            // 候选行/待编辑行/自定义行到底谁显示，交给 showCandidates() 里的
            // applyRowMode() 按 rowMode 统一决定，这里不再各改一半。
            showCandidates()
        } else {
            rowMode = RowMode.Custom
            holder.addView(
                row,
                LinearLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT
                )
            )
            holder.visibility = VISIBLE
            candidatesData.visibility = GONE
            // 待编辑行也要藏掉：分词页选词会把组合区设上文字，那一行会跟着冒出来
            // （位置正好在工具栏行上面，显示的还是刚复制的内容，看着就像「建议行」）
            if (::mComposingView.isInitialized) mComposingView.visibility = GONE
            showViewVisibility(mCandidatesDataContainer)
            applyRowHeights()
            // 这一行的高度必须够放下自定义内容，否则文字会被裁掉一半
            holder.post {
                com.yuyan.inputmethod.util.ImeLog.d(
                    "[seg] 工具栏行 实际高=${holder.height} 期望高=${instance.heightForCandidates} 候选栏高=$height"
                )
            }
        }
    }

    /**
     * 剪贴板建议（照同文样式）：居中一行 —— 「分词」入口 + 图标 + 内容（小字、单行省略）+ 关闭。
     * 内容再长也不影响「分词」按钮：它在最前面，不会被顶到屏幕外。
     */
    fun showClipboardSuggestion(content: String) {
        if (!::mCandidatesDataContainer.isInitialized) return
        val row = mClipboardSuggestionView ?: LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(10), 0)
        }.also {
            mClipboardSuggestionView = it
            mCandidatesDataContainer.addView(
                it,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, instance.heightForCandidates)
            )
        }
        row.removeAllViews()
        // 剪刀用 emoji 变体（✂️ = U+2702 + U+FE0F），否则部分字体渲染成细线条
        row.addView(suggestionItem("✂️") {
            com.yuyan.imemodule.service.DecodingInfo.segmentClipboardSuggestion(
                com.yuyan.imemodule.prefs.AppPrefs.getInstance()
                    .internal.clipboardUpdateContent.getValue()
            )
        })
        row.addView(TextView(context).apply {
            // ★ 只把前 200 字交给 TextView ★
            // isSingleLine + maxWidth 220dp 一行只显示十几个字，但 TextView 仍会对【传入的整段文本】
            // 做 bidi / shaping。250KB 的长文本会把键盘进程主线程卡死几十秒 —— 表现为输入法唤不
            // 起来、系统侧滑手势也跟着失灵。完整内容保存在 content 里，点击上屏用的还是 content。
            text = if (content.length > 200) content.take(200) else content
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(220)
            setTextColor(com.yuyan.imemodule.data.theme.ThemeManager.activeTheme.keyTextColor)
            textSize = instance.candidateTextSize * 0.8f   // 比候选词小一号
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener { onSuggestionClick?.invoke(content) }
        })
        row.addView(suggestionItem("✕") { hideClipboardSuggestion() })
        rowMode = RowMode.Suggestion
        row.visibility = VISIBLE
        candidatesData.visibility = GONE
        // 走候选栏本身的显示路径：键盘刚弹起来时候选栏还是隐藏的，
        // 只 addView 不显示的话建议行根本看不到
        showViewVisibility(mCandidatesDataContainer)
        applyRowHeights()
    }

    private fun suggestionItem(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(com.yuyan.imemodule.data.theme.ThemeManager.activeTheme.keyTextColor)
        // 和候选词字号一致（原来用了 0.8 倍，显得偏小）
        textSize = instance.candidateTextSize
        setPadding(dp(8), 0, dp(8), 0)
        setOnClickListener { onClick() }
    }

    /** 收起剪贴板建议，恢复候选词列表 */
    fun hideClipboardSuggestion() {
        if (mClipboardSuggestionView?.visibility != VISIBLE) return
        // 收起建议行后回到「候选行」；具体显示候选行还是菜单栏，由 showCandidates()
        // 按当前状态统一决定（applyRowMode 会恢复候选行、并让残留的自定义行让位）。
        // 以前这里单独恢复候选行、showCandidates() 又按 mCustomRow==VISIBLE 早退，
        // 两边一旦不同步，叉掉建议后候选行和菜单栏都回不来。
        if (rowMode == RowMode.Suggestion) rowMode = RowMode.Normal
        showCandidates()
    }

    fun scheduleShowCandidates() {
        // 有候选词了就收起剪贴板建议（用户开始打字了）；建议期间候选为空，不会误收
        if (!DecodingInfo.isCandidatesEmpty) hideClipboardSuggestion()
        if (!DecodingInfo.isCandidatesEmpty) {
            pendingMenuJob?.cancel()
            pendingMenuJob = null
            showCandidates()
            return
        }
        if (pendingMenuJob?.isActive == true) return
        pendingMenuJob = serviceScope.launch {
            delay(100)
            showCandidates()
            pendingMenuJob = null
        }
    }

    /** 待编辑区文本（点击定位的光标用 | 标出来） */
    private fun refreshComposingText() {
        // 长按预览期间不要用引擎 preedit 顶掉「整句：…」（松手恢复由 hideCandidatePreview 负责）
        if (mPreviewBackup != null) return
        // 引擎已结束（没有活动组合）时必须清空待编辑区：万象的 wordsShowPinyin 会把
        // 已上屏的整句前缀一起返回，退格删的是编辑框里的字、组合串却不变 ——
        // 表现为「待编辑区字母不减少、继续打字还在变多」（用户实测）。
        val raw = if (DecodingInfo.isEngineFinish) "" else DecodingInfo.composingStrForDisplay
        // 组合串变了（又按了键）→ 光标要跟着走，而不是作废（否则一按键光标就消失）。
        // 位置优先取引擎的 cursor_pos（换算成字母数），取不到再按「新旧串差异」推算。
        if (mCaretPos >= 0 && raw != mCaretBaseText) {
            // 位置优先问引擎。composition.cursorPos 是「输入串下标」（含音节分隔符），
            // 以前直接拿它跟字母数比，于是被当成「不可靠」（setCaretPos(10) 读回 14 就是
            // 分隔符占了 4 个位置）；换算成字母数后它就是真实光标。
            // 引擎给不出（空串 / 越界，例如退格后返回 12）时，才退回「新旧串差异」推算。
            if (raw.isEmpty()) {
                mCaretPos = -1
                mCaretAfterSep = false
            } else {
                val (fromEngine, afterSep) = engineCaretState()
                val oldLetters = asciiLetters(mCaretBaseText)
                val newLetters = asciiLetters(raw)
                var common = 0
                val max = minOf(oldLetters.length, newLetters.length)
                while (common < max && oldLetters[common] == newLetters[common]) common++
                val guessed = when {
                    newLetters.length == oldLetters.length + 1 && common == mCaretPos -> mCaretPos + 1
                    newLetters.length == oldLetters.length - 1 && common == mCaretPos - 1 -> mCaretPos - 1
                    else -> mCaretPos.coerceIn(0, newLetters.length)
                }
                mCaretPos = if (fromEngine >= 0) fromEngine else guessed
                mCaretAfterSep = fromEngine >= 0 && afterSep
                com.yuyan.inputmethod.util.ImeLog.d(
                    "[caret] key old='$mCaretBaseText' new='$raw' engine=$fromEngine guess=$guessed " +
                        "afterSep=$mCaretAfterSep caret=$mCaretPos pos=${com.yuyan.inputmethod.core.Rime.composition?.cursorPos}"
                )
                mCaretBaseText = raw
            }
        }
        // 上屏了（组合清空）→ 待编辑区恢复原大小
        if (raw.isEmpty()) setComposingExpanded(false)
        if (mCaretPos < 0 || raw.isEmpty()) {
            mComposingView.text = raw
            // 没设光标时：长串自动滚到末尾（正在输入的字母才看得见），清空时回到开头
            if (raw.isEmpty()) mComposingView.scrollTo(0, 0)
            else mComposingView.post { mComposingView.scrollTo(maxComposingScroll(), 0) }
            return
        }
        // mCaretPos 是「ASCII 字母数」，映射回显示串：先跳过已上屏的中文前缀
        // （显示串可能是「播放器qwww」这种已选中文 + 残余字母），再数 ASCII 字母
        var idx = 0
        while (idx < raw.length && raw[idx].code > 0xFF) idx++
        var cnt = 0
        while (idx < raw.length && cnt < mCaretPos) {
            if (isAsciiLetter(raw[idx])) cnt++
            idx++
        }
        // 光标停在分隔符后面（刚按过分词键、或点在分隔符右侧）时，标记也要越过分隔符，
        // 否则显示成「if yk|'i」而引擎里其实是「if yk'|i」（用户实测：分隔符看着在光标后面）
        if (mCaretAfterSep) {
            while (idx < raw.length && raw[idx].code <= 0xFF && !isAsciiLetter(raw[idx])) idx++
        }
        mComposingView.text = raw.substring(0, idx) + "|" + raw.substring(idx)
        // 光标定位/文本变化后，把光标滚进可见区域
        scrollComposingToCaret()
    }

    /** 参与引擎输入串计数、也参与界面计数的字符：ASCII 且非音节分隔符 */
    private fun isAsciiLetter(c: Char) = c.code <= 0xFF && c != ' ' && c != '\''

    private fun asciiLetters(text: String) = text.filter { isAsciiLetter(it) }

    /** 引擎光标 → (ASCII 字母数, 是否停在分隔符后面)；引擎给不出时返回 (-1, false)。
     *
     *  注意两个方向的下标空间不一样（librime 的 C API 就是不对称的）：
     *   · 写：set_caret_pos() 收的是 composition.input 下标（音节分隔符占位）
     *   · 读：composition.cursor_pos = preedit.caret_pos（rime_api_impl.h:225），
     *         preedit 下标 —— 分隔符、软光标符、中文都占位
     *  只数字母会把「分隔符前后的两个位置」混成一个，分词符刚插入时光标就落到它前面，
     *  引擎重算时又被规范化掉（用户实测：分隔符“消失”）。所以要把 afterSep 一起带出来。
     */
    private fun engineCaretState(): Pair<Int, Boolean> {
        val composition = com.yuyan.inputmethod.core.Rime.composition ?: return -1 to false
        val preedit = composition.preedit ?: return -1 to false
        val pos = composition.cursorPos
        if (pos !in 0..preedit.length) return -1 to false
        val letters = asciiLetters(preedit.take(pos)).length
        val afterSep = pos > 0 && preedit[pos - 1].code <= 0xFF && !isAsciiLetter(preedit[pos - 1])
        return letters to afterSep
    }

    /** 「第 n 个字母之后」在引擎输入串里的下标 —— set_caret_pos 要的是这个下标。
     *  afterSeparator=true 表示光标落在分隔符【之后】，要把紧跟的符号一起越过，
     *  否则设进去的是「分隔符之前」那个位置，引擎重算时会把多余的分隔符规范化掉。 */
    private fun inputIndexOfLetter(n: Int, afterSeparator: Boolean = false): Int {
        val input = com.yuyan.inputmethod.core.Rime.getRimeInput()
        var idx = 0
        var cnt = 0
        while (idx < input.length && cnt < n) {
            if (isAsciiLetter(input[idx])) cnt++
            idx++
        }
        if (afterSeparator) {
            while (idx < input.length && input[idx].code <= 0xFF && !isAsciiLetter(input[idx])) idx++
        }
        return idx
    }

    /** 待编辑区触摸：拖动 = 横向滚动（跟候选栏一样），点按 = 光标移到该字母后面 */
    private fun onComposingTouch(tv: TextView, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mComposingDownX = event.x
                mComposingDownScroll = tv.scrollX
                mComposingDragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - mComposingDownX
                if (!mComposingDragging && abs(dx) > mTouchSlop) mComposingDragging = true
                if (mComposingDragging) {
                    tv.scrollTo((mComposingDownScroll - dx).toInt().coerceIn(0, maxComposingScroll()), 0)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (mComposingDragging) {
                    mComposingDragging = false
                } else {
                    moveCaretByTouch(event.x, event.y)
                    tv.performClick()
                }
            }
            MotionEvent.ACTION_CANCEL -> mComposingDragging = false
        }
        return true
    }

    /** 待编辑区可横向滚动的最大距离（文本宽度 - 可用宽度） */
    private fun maxComposingScroll(): Int {
        if (!::mComposingView.isInitialized) return 0
        val lay = mComposingView.layout ?: return 0
        val textW = ceil(lay.getLineWidth(0)).toInt()
        val avail = mComposingView.width - mComposingView.paddingLeft - mComposingView.paddingRight
        return (textW - avail).coerceAtLeast(0)
    }

    /** 把光标标记滚进可见区域（长串或放大后尤其需要，否则看不到正在改的位置） */
    private fun scrollComposingToCaret() {
        if (!::mComposingView.isInitialized) return
        mComposingView.post {
            val tv = mComposingView
            val lay = tv.layout ?: return@post
            val shown = tv.text?.toString() ?: return@post
            val marker = shown.indexOf('|')
            if (marker < 0) return@post
            val x = lay.getPrimaryHorizontal(marker)
            val avail = tv.width - tv.paddingLeft - tv.paddingRight
            if (avail <= 0) return@post
            val edge = dp(24).toFloat()
            val cur = tv.scrollX
            val target = when {
                x < cur + edge -> (x - edge).toInt()
                x > cur + avail - edge -> (x - avail + edge).toInt()
                else -> cur
            }
            tv.scrollTo(target.coerceIn(0, maxComposingScroll()), 0)
        }
    }

    /** 点击待编辑区某个字母：把组合区光标移到该字母后面 */
    private fun moveCaretByTouch(x: Float, y: Float) {
        val raw = DecodingInfo.composingStrForDisplay
        if (raw.isEmpty()) return
        val lay: android.text.Layout? = mComposingView.layout
        if (lay == null) return
        val shown = mComposingView.text?.toString() ?: return
        // Layout 不含 padding，坐标要先扣掉内边距；横向滚动后还要加回 scrollX
        val px = x - mComposingView.paddingLeft + mComposingView.scrollX
        val py = y - mComposingView.paddingTop
        var off = lay.getOffsetForHorizontal(lay.getLineForVertical(py.toInt()), px)
        // 减掉自己插的光标标记
        val marker = shown.indexOf('|')
        if (marker in 0 until off) off -= 1
        off = off.coerceIn(0, raw.length)
        // off 是显示串下标 → 先换算成「第几个 ASCII 字母」（前面挂着的已上屏中文不在
        // 引擎输入串里，不能算进去），再换算成输入串下标：librime 的 set_caret_pos
        // 要的是输入串下标，音节分隔符也占位。直接传字母数会整体偏左 —— 界面上就表现为
        // 「光标符号和真实光标位置对不上」（用户实测）。
        val letters = raw.substring(0, off).count { isAsciiLetter(it) }
        // 点在分隔符右侧 → 光标应落在分隔符【之后】（otherwise 设进引擎的是分隔符之前那个位置，
        // librime 重算时会把多余的分隔符规范化掉，看起来就是「分词符不见了」）
        val afterSep = off > 0 && raw[off - 1].code <= 0xFF && !isAsciiLetter(raw[off - 1])
        val target = inputIndexOfLetter(letters, afterSep)
        com.yuyan.inputmethod.util.ImeLog.d(
            "[caret] tap off=$off raw='$raw' -> letters=$letters afterSep=$afterSep inputPath=$target"
        )
        if (com.yuyan.inputmethod.core.Rime.setCaretPos(target)) {
            // 以引擎读回来的位置为准（换算成字母数 + 是否在分隔符后），不要再自己猜
            val (engineLetters, engineAfterSep) = engineCaretState()
            mCaretPos = if (engineLetters >= 0) engineLetters else letters
            mCaretAfterSep = if (engineLetters >= 0) engineAfterSep else afterSep
            com.yuyan.inputmethod.util.ImeLog.d(
                "[caret] setCaretPos($target) ok, engine=${com.yuyan.inputmethod.core.Rime.composition?.cursorPos} " +
                    "afterSep=$mCaretAfterSep preedit='${com.yuyan.inputmethod.core.Rime.compositionText}' caret=$mCaretPos"
            )
            // 点击定位后把待编辑区放大，方便继续精确修改（上屏后自动恢复）
            setComposingExpanded(true)
            // 引擎的候选菜单随 caret 重算，但 RimeEngine.showCandidates 是按键时缓存的，
            // 必须按新光标位置重新拉一次，否则候选区停在旧位置（要再按键才更新）。
            com.yuyan.inputmethod.RimeEngine.refreshCandidatesAfterCaretMove()
            // 刷新后引擎的 preedit 会带上光标提示，组合串和点击前不一样，
            // 基准串必须以刷新后的为准 —— 否则 refreshComposingText() 会认为
            // “组合串变了 = 又按键了”而把光标标记作废，表现就是第一次点击不出光标、
            // 要在同一位置点第二下才出。
            mCaretBaseText = DecodingInfo.composingStrForDisplay
            DecodingInfo.updateDecodingCandidate()
            showCandidates()
        }
    }

    /** 候选栏里当前真正有内容的起始偏移（相对候选栏顶部）：待编辑区和候选词都空着时，
     *  上方那部分是透明的（透出 App 内容），触摸区应当跳过它。
     *  注意工具栏（菜单/表情/剪贴板/收起）永远可见，所以最差也要从工具栏顶部开始，
     *  不能按 heightForcomposing+heightForCandidates 硬算 —— 那个和会超过候选栏实际高度，
     *  把工具栏一起切出触摸区（菜单键点了没反应）。 */
    fun contentTopOffset(): Int {
        val composingShown = mComposingView.visibility == View.VISIBLE &&
            !mComposingView.text.isNullOrEmpty()
        val target = when {
            composingShown -> mComposingView
            !DecodingInfo.isCandidatesEmpty -> mRVCandidates
            else -> mCandidatesMenuContainer   // 工具栏，永远可见
        }
        val t = IntArray(2)
        target.getLocationOnScreen(t)
        val s = IntArray(2)
        getLocationOnScreen(s)
        return (t[1] - s[1]).coerceAtLeast(0)
    }

    /** 点击定位后把待编辑区加高：候选行高度不变，候选栏 wrap_content 自然长高，
     *  键盘窗口跟着向上变高（上屏后恢复原高度） */
    private fun setComposingExpanded(expand: Boolean) {
        if (mComposingExpanded == expand) return
        mComposingExpanded = expand
        // 输入区总高度（inputAreaHeight = skbHeight + heightForCandidatesArea）是算死的，
        // 而且窗口已经占屏幕 91%，没有空间再长高 —— 只加高待编辑区就只会把候选行往下挤。
        // 所以：候选栏总高度保持不变，待编辑区加高多少，就从候选行和两行间距里让出多少，
        // 候选行仍完整可见、不会被键盘遮住。
        mComposingView.setTextSize(
            TypedValue.COMPLEX_UNIT_DIP,
            if (expand) instance.composingTextSize * 1.6f else instance.composingTextSize
        )
        // 行高交给 applyRowHeights()：放大状态在里面统一处理（待编辑行 +半行、
        // 候选行 -半行，总高度不变）。不能在这里单独设候选行，否则下一次
        // showCandidates 会把它覆盖回全高，候选又被挤下去。
        applyRowHeights()
        requestLayout()
        (parent as? View)?.requestLayout()
        onContentChanged?.invoke()
    }

    /**
     * 显示候选词
     */
    /** 按当前内容与放大状态重算两行高度（showCandidates 与 setComposingExpanded 共用）：
     *  空行收成 0（窗口里不留「认领了触摸却没内容」的空带）；放大时待编辑行 +半行、
     *  候选行 -半行，总高度不变，候选不会被挤下去。 */
    private fun applyRowHeights(): Boolean {
        // ★ 最前面必须挡一道：initialize() 之前的测量也会走到这里。
        //   最典型的是「主题界面里的键盘预览」—— 它复用了 CandidatesBar，但预览路径
        //   不会调 initialize()（那需要一个 CandidateViewListener，预览没有 Service）。
        //   onSizeChanged 里每处访问都做了 ::x.isInitialized 判断，这里当初漏了，
        //   于是 mComposingView / candidatesData 还是 lateinit 时被直接访问 →
        //   UninitializedPropertyAccessException 闪退（实测栈：onMeasure → applyRowHeights）。
        //   没准备好就返回 false，由调用方据此【不要】记下 lastPinnedH，
        //   这样 initialize() 之后的那次测量才会重新套行高。
        if (!::mComposingView.isInitialized || !::candidatesData.isInitialized) return false
        val grow = if (mComposingExpanded) instance.heightForcomposing / 2 else 0
        // 两行常显（主键盘）：高度恒为设计值，不再「有内容才占高度」。
        // 设计上 heightForcomposing + heightForCandidates == heightForCandidatesArea，
        // 所以两行合起来正好填满候选栏 —— 候选栏高度恒定、数据容器高度也恒等于栏高，
        // 「空闲（菜单栏）/打字」两种状态的布局完全一致。
        // 之前把空行收成 0：打字时待编辑行突然出现，整条输入视图被顶高 ——
        // 输入框上下抖、悬浮键盘位置偏高时底部被挤出屏幕（用户实测）。
        // 待编辑区放大（mComposingExpanded）时从候选行让出同样高度，总高度不变。
        mComposingView.layoutParams = LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT,
            instance.heightForcomposing + grow
        )
        candidatesData.layoutParams = LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT,
            instance.heightForCandidates - grow
        )
        // 复制建议行必须一起更新：它是缓存复用的（mClipboardSuggestionView 只建一次），
        // 高度在创建时按「当时的 heightForCandidates」设死 —— 悬浮↔非悬浮切换后
        // 该值会变（实测 133↔87），不同步的话行高之和超出栏高，
        // 建议行文字被顶下去、下沿被裁（用户实测「切一次模式后建议行被遮一半」）。
        mClipboardSuggestionView?.layoutParams = LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT,
            instance.heightForCandidates - grow
        )
        return true
    }

    /** 按当前 rowMode 统一设置四块互斥内容（候选行/待编辑行/建议行/自定义行）的可见性。
     *  以前这些可见性是各调用点各改一半（setCustomRow 改候选行和待编辑行、
     *  showClipboardSuggestion 改候选行、hideClipboardSuggestion 又回头看自定义行），
     *  状态一不同步就打架；现在只认 rowMode 这一个来源，谁该显示由它说了算。 */
    private fun applyRowMode() {
        if (!::candidatesData.isInitialized) return
        when (rowMode) {
            RowMode.Custom -> {
                candidatesData.visibility = GONE
                mClipboardSuggestionView?.visibility = GONE
                if (::mComposingView.isInitialized) mComposingView.visibility = GONE
                mCustomRow?.visibility = VISIBLE
            }
            RowMode.Suggestion -> {
                candidatesData.visibility = GONE
                mCustomRow?.visibility = GONE
                if (::mComposingView.isInitialized) mComposingView.visibility = VISIBLE
                mClipboardSuggestionView?.visibility = VISIBLE
            }
            RowMode.Normal -> {
                // 残留可见的自定义行/建议行必须一起收掉，否则它们会挤占候选行的高度
                mCustomRow?.visibility = GONE
                mClipboardSuggestionView?.visibility = GONE
                candidatesData.visibility = VISIBLE
                if (::mComposingView.isInitialized) mComposingView.visibility = VISIBLE
            }
        }
    }

    fun showCandidates() {
        refreshComposingText()
        // 行高按当前内容收放（必须放在 refreshComposingText() 之后——那里才写入
        // mComposingView.text；放到 initCandidateView()（只跑一次）会把高度永久钉成 0）
        applyRowHeights()
        // 先按 rowMode 统一四块互斥内容的可见性，后面各分支只决定容器显示数据行还是菜单行
        applyRowMode()
        // 高度链埋点：打字时「键盘整体变高、悬浮模式底部被挤出屏幕」时，
        // 用这行判断到底哪一层在涨（bar 已钉死 heightForCandidatesArea，理论上不该变）。
        com.yuyan.inputmethod.util.ImeLog.d(
            "[h] bar=$height barVis=$visibility compH=${mComposingView.height} candH=${candidatesData.height}" +
                " dataH=${mCandidatesDataContainer.height} dataVis=${mCandidatesDataContainer.visibility}" +
                " menuH=${mCandidatesMenuContainer.height} menuVis=${mCandidatesMenuContainer.visibility}" +
                " kbHolderH=${(parent as? View)?.height ?: -1}" +
                " skbRootH=${((parent as? View)?.parent as? View)?.height ?: -1}" +
                " candN=${DecodingInfo.candidateSize} keep=${DecodingInfo.keepCandidatesOnReset} rowMode=$rowMode" +
                " comp='${mComposingView.text}'"
        )
        // 自定义行（如分词页工具栏）占用候选栏这一行：容器必须保持数据容器可见，
        // 否则组合区为空时会切到菜单条、把自定义行一起顶掉。
        // 注意这里不再提前 return —— 之前 return 会跳过末尾的 notify 与 onContentChanged，
        // 导致分词页/建议行显示后 Service 的触摸区一直不重算（触摸区不对）。
        val container = KeyboardManager.instance.currentContainer
        mIvMenuSetting.drawable.setLevel( if(container is InputBaseContainer) 0 else 1)
        if (rowMode == RowMode.Custom) {
            showViewVisibility(mCandidatesDataContainer)
        } else if (container is ClipBoardContainer) {
            showViewVisibility(mCandidatesMenuContainer)
            mCandidatesMenuAdapter.items = if(container.getMenuMode() == SkbMenuMode.ClipBoard) {
                listOf(menuSkbFunsPreset[SkbMenuMode.ClearClipBoard]!!, menuSkbFunsPreset[SkbMenuMode.ClipBoard]!!, menuSkbFunsPreset[SkbMenuMode.Phrases]!!, menuSkbFunsPreset[SkbMenuMode.LockClipBoard]!!)
            } else {
                listOf(menuSkbFunsPreset[SkbMenuMode.AddPhrases]!!, menuSkbFunsPreset[SkbMenuMode.ClipBoard]!!, menuSkbFunsPreset[SkbMenuMode.Phrases]!!, menuSkbFunsPreset[SkbMenuMode.LockClipBoard]!!)
            }
        } else if (DecodingInfo.isCandidatesEmpty) {
            mRightArrowBtn.drawable.setLevel(0)
            // 引擎仍在组合（万象的 / 命令、未成词的拼音等）却没有候选时，必须继续显示组合串。
            // 组合串 mComposingView 是 mCandidatesDataContainer 的子视图，此前这里直接切到
            // 菜单条，把组合串一起藏掉了 → 表现为「打几个键待编辑区突然全部消失」。
            // 剪贴板建议行也在 mCandidatesDataContainer 里，同理不能切到菜单条。
            if (mClipboardSuggestionView?.visibility == VISIBLE) {
                showViewVisibility(mCandidatesDataContainer)
            } else if (DecodingInfo.composingStrForDisplay.isNotEmpty()) {
                showViewVisibility(mCandidatesDataContainer)
            } else {
                showViewVisibility(mCandidatesMenuContainer)
                val mFunItems: MutableList<SkbFunItem> = mutableListOf()
                val barMenus = DataBaseKT.instance.skbFunDao().getALlBarMenu()
                for (item in barMenus) {
                    val skbMenuMode = SkbMenuMode.decode(item.name)
                    val skbFunItem = menuSkbFunsPreset[skbMenuMode]
                    if (skbFunItem != null) {
                        mFunItems.add(skbFunItem)
                    }
                }
                mCandidatesMenuAdapter.items = mFunItems
            }
        } else {
            if (DecodingInfo.candidateSize > DecodingInfo.activeCandidateBar) mRVCandidates.layoutManager?.scrollToPosition(DecodingInfo.activeCandidateBar)
            showViewVisibility(mCandidatesDataContainer)
            mRightArrowBtn.drawable.setLevel(if (DecodingInfo.isAssociate) 2 else if (KeyboardManager.instance.currentContainer is CandidatesContainer) 1 else 0)
        }
        activeCandNo = 0
        mCandidatesAdapter.activeCandidates(activeCandNo)
        mCandidatesAdapter.notifyChanged()
        mCandidatesMenuAdapter.notifyChanged()
        // 内容变化后通知 Service 重算 insets：保证触摸区紧跟可见内容。
        onContentChanged?.invoke()
    }

    /**
     * 显示表情
     */
    fun showEmoji() {
        showViewVisibility(mCandidatesMenuContainer)
        mCandidatesMenuAdapter.items = listOf(menuSkbFunsPreset[SkbMenuMode.Emoticon]!!,menuSkbFunsPreset[SkbMenuMode.Emojicon]!!)
        activeCandNo = 0
        mCandidatesAdapter.activeCandidates(activeCandNo)
        mCandidatesAdapter.notifyChanged()
        mCandidatesMenuAdapter.notifyChanged()
    }

    /**
     * 更新激活的候选词
     */
    fun updateActiveCandidateNo(keyCode: Int) {
        if (!DecodingInfo.isCandidatesEmpty) {
            when(keyCode){
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if(--activeCandNo <= 0) activeCandNo = 0
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if(++activeCandNo > DecodingInfo.candidateSize) activeCandNo = DecodingInfo.candidateSize
                }
            }
            mCandidatesAdapter.activeCandidates(activeCandNo)
            mCandidatesAdapter.notifyChanged()
            mRVCandidates.layoutManager?.scrollToPosition(if(activeCandNo - 1 > 0) activeCandNo - 1 else 0 )
        }
    }

    /**
     * 获取激活的候选词
     */
    fun getActiveCandNo():Int {
        return if(activeCandNo > 0) activeCandNo -1 else 0
    }

    /**
     * 是否操作选词
     */
    fun isActiveCand():Boolean {
        return activeCandNo > 0
    }

    /**
     * 选择花漾字
     */
    fun showFlowerTypeface() {
        if(CustomConstant.flowerTypeface == FlowerTypefaceMode.Disabled) {
            mLlContainer.visibility = GONE
        } else {
            CustomConstant.flowerTypeface = FlowerTypefaceMode.Mars
            mFlowerType.text = "焱暒妏"
            mLlContainer.visibility = VISIBLE
        }
    }

    /**
     * 布局完成后的几何埋点。`[h]` 是 showCandidates() 里读的（布局之前），
     * 看不到「候选栏那一行的高度在布局里时有时无」——那正是悬浮键盘打字时
     * 上缘被压下/下缘被裁的来源（region 底边固定、顶边在跳，差值正好是栏高 133）。
     */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val holder = parent as? View
        val root = holder?.parent as? View
        val compH = if (::mComposingView.isInitialized) mComposingView.height else -1
        val candH = if (::candidatesData.isInitialized) candidatesData.height else -1
        val dataVis = if (::mCandidatesDataContainer.isInitialized) mCandidatesDataContainer.visibility else -1
        val dataH = if (::mCandidatesDataContainer.isInitialized) mCandidatesDataContainer.height else -1
        val menuVis = if (::mCandidatesMenuContainer.isInitialized) mCandidatesMenuContainer.visibility else -1
        val menuH = if (::mCandidatesMenuContainer.isInitialized) mCandidatesMenuContainer.height else -1
        com.yuyan.inputmethod.util.ImeLog.d(
            "[h2] bar=$h oldBar=$oldh holderH=${holder?.height} rootH=${root?.height}" +
                " dataVis=$dataVis dataH=$dataH menuVis=$menuVis menuH=$menuH" +
                " compH=$compH candH=$candH areaH=${instance.heightForCandidatesArea}"
        )
    }

    private var lastAreaH = 0

    /** 上一次钉住的栏高。悬浮↔非悬浮切换会让 heightForCandidatesArea 变（203↔133），
     *  用它检测变化后重套行高（见 onMeasure）。 */
    private var lastPinnedH = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 高度固定为设计高度（heightForCandidatesArea），待编辑行/候选行在栏「内部」收放。
        //
        // 曾经改成按内容测量（空行收成 0），目的是消掉窗口里那条空带 —— 但副作用是
        // 打字时待编辑行从 0 变成 heightForcomposing，整条栏跟着长高，输入视图高度随之变化：
        // 输入框被顶得上下抖；悬浮键盘位置偏高时窗口往上长，键盘底部直接被挤出屏幕。
        // 空带问题改用「触摸区精确圈 mSkbRoot（region 外的区域不认领触摸）」解决，
        // 不靠收缩栏高度，两者互不干扰。
        //
        // heightForCandidatesArea 在 EnvironmentSingleton 初始化完成前是 0：那时既不能钉 0
        // （栏被压成 0 高、键盘矮一截），也不能退回「按内容测量」——内容此刻往往还是空的，
        // 量出来同样是 0，于是布局里这一行时有时无（region 底边固定、顶边在 200/333 之间跳，
        // 差值正好是栏高）。退回「上一次有效值」，没有有效值时才按内容测量。
        val areaH = instance.heightForCandidatesArea
        if (areaH > 0) lastAreaH = areaH
        val pin = if (areaH > 0) areaH else lastAreaH
        // 悬浮↔非悬浮切换时 heightForCandidatesArea 会变（实测 203↔133）：
        // 栏高在这里按新值钉死，但两行的高度是 applyRowHeights() 从 heightForcomposing /
        // heightForCandidates 设的 —— 那两个值可能还停在旧模式，于是「行高之和 ≠ 栏高」，
        // 内容比栏高出一截，建议行文字被顶下去、下沿被裁（实测 bar=133 而 dataH=203）。
        // 检测到钉住的高度变了就重套一次行高，保证栏高与行高永远一致。
        if (pin > 0 && pin != lastPinnedH) {
            // 只有真的套上了行高才记下 pin —— 未初始化时 applyRowHeights 会早退返回 false，
            // 此时若就把 lastPinnedH 设掉，等 initialize() 之后 pin == lastPinnedH
            // 就再也不会重套行高（主题界面预览那条路径正是这样，会一直量错）。
            if (applyRowHeights()) lastPinnedH = pin
        }
        val widthMeasure = MeasureSpec.makeMeasureSpec(instance.skbWidth, MeasureSpec.EXACTLY)
        super.onMeasure(
            widthMeasure,
            if (pin > 0) MeasureSpec.makeMeasureSpec(pin, MeasureSpec.EXACTLY)
            else MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
    }

    /** 触摸区/死区排查用：候选栏与两个容器的实际几何。 */
    fun debugSize(): String =
        "bar=$height dataVis=${mCandidatesDataContainer.visibility} dataH=${mCandidatesDataContainer.height}" +
            " menuVis=${mCandidatesMenuContainer.visibility} menuH=${mCandidatesMenuContainer.height}"

    private fun showViewVisibility(candidatesContainer: View) {
        if(candidatesContainer === mCandidatesMenuContainer){
            mCandidatesMenuContainer.visibility = VISIBLE
            mCandidatesDataContainer.visibility = GONE
        } else {
            mCandidatesMenuContainer.visibility = GONE
            mCandidatesDataContainer.visibility = VISIBLE
        }
    }

    // 刷新主题
    fun updateTheme(textColor: Int) {
        initMenuView()
        initCandidateView()
        mIvMenuSetting.setImageResource(R.drawable.sdk_level_candidates_menu_left)
        mComposingView.setTextColor(textColor)
        mRightArrowBtn.drawable.setTint(textColor)
        mMenuRightArrowBtn.drawable.setTint(textColor)
        mIvMenuSetting.drawable.setTint(textColor)
        mCandidatesAdapter.notifyChanged()
        mCandidatesMenuAdapter.notifyChanged()
        mFlowerType.setTextColor(textColor)
        // 建议行/自定义行里的 TextView 是「创建时」用当时的 activeTheme.keyTextColor
        // 上的色，它们不在 initMenuView/initCandidateView 的重建范围内，不在这里补刷
        // 就会一直停在旧主题的颜色（用户反馈「换主题后建议行文字不变色」）。
        mClipboardSuggestionView?.let { refreshTextColors(it, textColor) }
        mCustomRow?.let { refreshTextColors(it, textColor) }
    }

    /** 递归把容器里所有 TextView 的文字颜色刷成 color（建议行/自定义行的子视图用：
     *  它们是按需创建、缓存的，不会随 initMenuView/initCandidateView 一起重建）。 */
    private fun refreshTextColors(container: ViewGroup, color: Int) {
        for (i in 0 until container.childCount) {
            when (val child = container.getChildAt(i)) {
                is TextView -> child.setTextColor(color)
                is ViewGroup -> refreshTextColors(child, color)
            }
        }
    }

    /**
     * 长按候选 → 「忘记该词」（借鉴同文 BaseInputView.showCandidateActionMenu）：
     * 弹一个菜单，第一行是要删的词（禁用 = 纯展示），第二行「忘记该词」执行删除。
     * 删的是用户词库里的该词（librime delete_candidate），删完候选列表原地刷新。
     */
    private fun onCandidateLongClick(anchor: View?, position: Int) {
        // 与下拉候选界面共用同一份菜单（CandidateForgetMenu.kt）。
        // 删完用 scheduleShowCandidates() 重画 —— 它读的是刚被刷新过的 DecodingInfo；
        // 只 notifyChanged() 只是拿【旧数据】重新绑定，界面不会跟着变（用户反馈过）。
        // token：上个菜单的 onDismiss 是延后回调的，会跑到这次预览后面把它清掉
        // （用户实测「第一次能预览，第二次不触发」），所以过期的回调直接丢掉。
        val token = ++mPreviewToken
        showCandidateForgetMenu(
            context, anchor, position,
            onDeleted = { scheduleShowCandidates() },
            onPreviewStart = { showCandidatePreview(it) },
            onPreviewEnd = { if (token == mPreviewToken) hideCandidatePreview() }
        )
    }

    // ── 长按候选：自己计时，不依赖 item 的 setOnLongClickListener ──
    // 候选栏每次输入都会 notifyDataSetChanged 重建 item，正按着的那个 View 一被复用，
    // View 自带的长按检测就断了（用户反馈「有时候长按不触发」）。这里自己按 ACTION_DOWN 计时。
    private var mLongPressPos = -1
    private var mLongPressFired = false
    private var mPreviewToken = 0
    private var mDownX = 0f
    private var mDownY = 0f
    private val mLongPressRunnable = Runnable {
        if (mLongPressPos < 0) return@Runnable
        mLongPressFired = true
        val pos = mLongPressPos
        mLongPressPos = -1
        val anchor = mRVCandidates.findViewHolderForAdapterPosition(pos)?.itemView ?: mRVCandidates
        com.yuyan.inputmethod.util.ImeLog.d("[lp] fire pos=$pos anchor=${anchor::class.simpleName}")
        onCandidateLongClick(anchor, pos)
    }

    private fun installCandidateLongPress() {
        val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
        mRVCandidates.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        mLongPressFired = false
                        mDownX = e.x
                        mDownY = e.y
                        val child = rv.findChildViewUnder(e.x, e.y)
                        mLongPressPos = if (child == null) -1 else rv.getChildAdapterPosition(child)
                        rv.removeCallbacks(mLongPressRunnable)
                        if (mLongPressPos >= 0) rv.postDelayed(mLongPressRunnable, 400)
                        com.yuyan.inputmethod.util.ImeLog.d("[lp] down pos=$mLongPressPos")
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (kotlin.math.abs(e.x - mDownX) > slop || kotlin.math.abs(e.y - mDownY) > slop) {
                            if (mLongPressPos >= 0) {
                                com.yuyan.inputmethod.util.ImeLog.d("[lp] cancel(move) pos=$mLongPressPos")
                            }
                            rv.removeCallbacks(mLongPressRunnable)
                            mLongPressPos = -1
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        rv.removeCallbacks(mLongPressRunnable)
                        mLongPressPos = -1
                        com.yuyan.inputmethod.util.ImeLog.d("[lp] up fired=$mLongPressFired")
                        // 长按已弹菜单：吃掉这次 UP，别让它再当点击把候选上屏
                        if (mLongPressFired) {
                            mLongPressFired = false
                            return true
                        }
                    }
                }
                return false
            }
        })
    }

    // ── 长按候选：整句预览（librime 1.18 的 get_candidate_preview）──
    private var mPreviewBackup: CharSequence? = null
    private var mPreviewBackupScroll = 0

    /** 长按候选时，在待编辑区显示「选它之后的整句」；菜单关闭后恢复原内容 */
    private fun showCandidatePreview(position: Int) {
        if (!::mComposingView.isInitialized) return
        if (position < 0 || position >= DecodingInfo.candidates.size) return
        val want = DecodingInfo.candidates[position].text
        // 用候选文字在引擎当前页里定位下标：
        // 1) 语燕候选是跨页累计列表，下标和引擎页内下标不是一回事；
        // 2) librime 的 Context::Highlight 在「选中项没变」时返回 false（源码 context.cc:140），
        //    同一个候选连按两次第二次必失败 —— 之前把 false 当错误直接 return，所以预览不出来。
        val engineIdx = com.yuyan.inputmethod.core.Rime.getRimeContext()
            ?.candidates?.indexOfFirst { it.text == want } ?: -1
        val ok = if (engineIdx >= 0) {
            com.yuyan.inputmethod.core.Rime.highlightRimeCandidate(engineIdx)
        } else false
        // hl=false 只代表「选中项没变」，不代表预览不可用 —— 照样取一次
        val raw = if (engineIdx >= 0) {
            com.yuyan.inputmethod.core.Rime.getRimeCandidatePreview()
        } else ""
        com.yuyan.inputmethod.util.ImeLog.d(
            "[preview] pos=$position engineIdx=$engineIdx hl=$ok raw='${raw.replace('\u0001', '|')}'"
        )
        if (raw.isEmpty()) return
        val parts = raw.split('\u0001')
        if (parts.size != 3) return
        val sentence = parts[0] + parts[1] + parts[2]
        if (sentence.isEmpty()) return
        if (mPreviewBackup == null) {
            mPreviewBackup = mComposingView.text
            mPreviewBackupScroll = mComposingView.scrollX
        }
        mComposingView.text = "整句：$sentence"
        mComposingView.scrollTo(0, 0)
    }

    private fun hideCandidatePreview() {
        val backup = mPreviewBackup
        com.yuyan.inputmethod.util.ImeLog.d("[preview] end backup=${backup != null}")
        if (backup == null) return
        mPreviewBackup = null
        mComposingView.text = backup
        mComposingView.scrollTo(mPreviewBackupScroll, 0)
    }
}

/**
 * 候选之间的淡分割线（借鉴同文：分隔线用 RecyclerView.ItemDecoration 画，
 * 而不是给每个 item 加边框）。
 *
 * 为什么需要：英文方案的候选本身就是「带空格的词组」，而候选与候选之间的间距又差不多，
 * 光看间距分不清「一个候选内部的空格」和「两个候选之间的边界」。一条淡竖线就一眼能分。
 * 颜色取主题文字色的低透明度，跟着深浅色主题走（同文也是用主题的 candidateSeparatorColor）。
 */
private class CandidateDividerDecoration(context: Context) : RecyclerView.ItemDecoration() {
    private val paint = android.graphics.Paint().apply {
        strokeWidth = context.resources.displayMetrics.density * 1f
    }
    private val vInset = (context.resources.displayMetrics.density * 8).toInt()

    override fun onDraw(c: android.graphics.Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val color = ThemeManager.activeTheme.keyTextColor
        paint.color = android.graphics.Color.argb(
            60, android.graphics.Color.red(color),
            android.graphics.Color.green(color), android.graphics.Color.blue(color)
        )
        for (i in 0 until parent.childCount - 1) {
            val v = parent.getChildAt(i)
            val x = v.right.toFloat()
            c.drawLine(x, (v.top + vInset).toFloat(), x, (v.bottom - vInset).toFloat(), paint)
        }
    }
}
