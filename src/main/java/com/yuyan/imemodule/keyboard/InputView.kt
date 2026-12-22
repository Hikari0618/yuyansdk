package com.yuyan.imemodule.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.scale
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.get
import androidx.core.view.postDelayed
import com.yuyan.imemodule.R
import com.yuyan.imemodule.application.CustomConstant
import com.yuyan.imemodule.callback.CandidateViewListener
import com.yuyan.imemodule.callback.IResponseKeyEvent
import com.yuyan.imemodule.data.emojicon.EmojiconData.SymbolPreset
import com.yuyan.imemodule.data.theme.ThemeManager
import com.yuyan.imemodule.database.DataBaseKT
import com.yuyan.imemodule.database.entry.Phrase
import com.yuyan.imemodule.entity.StringQueue
import com.yuyan.imemodule.entity.keyboard.SoftKey
import com.yuyan.imemodule.keyboard.container.CandidatesContainer
import com.yuyan.imemodule.keyboard.container.ClipBoardContainer
import com.yuyan.imemodule.keyboard.container.SymbolContainer
import com.yuyan.imemodule.keyboard.container.T9TextContainer
import com.yuyan.imemodule.manager.InputModeSwitcher
import com.yuyan.imemodule.prefs.AppPrefs.Companion.getInstance
import com.yuyan.imemodule.prefs.behavior.KeyboardOneHandedMod
import com.yuyan.imemodule.prefs.behavior.PopupMenuMode
import com.yuyan.imemodule.prefs.behavior.SkbMenuMode
import com.yuyan.imemodule.service.DecodingInfo
import com.yuyan.imemodule.service.ImeService
import com.yuyan.imemodule.singleton.EnvironmentSingleton
import com.yuyan.imemodule.utils.DevicesUtils
import com.yuyan.imemodule.utils.InputMethodUtil
import com.yuyan.imemodule.utils.KeyboardLoaderUtil
import com.yuyan.imemodule.utils.LogUtil
import com.yuyan.imemodule.utils.StringUtils
import com.yuyan.imemodule.view.CandidatesBar
import com.yuyan.imemodule.view.EditPhrasesView
import com.yuyan.imemodule.view.FullDisplayKeyboardBar
import com.yuyan.imemodule.view.popup.PopupComponent
import com.yuyan.imemodule.view.preference.ManagedPreference
import com.yuyan.imemodule.view.widget.LifecycleRelativeLayout
import com.yuyan.inputmethod.CustomEngine
import com.yuyan.inputmethod.core.CandidateListItem
import com.yuyan.inputmethod.core.Kernel
import splitties.views.bottomPadding
import splitties.views.rightPadding
import kotlin.math.absoluteValue

/**
 * 输入法主界面。
 * 包含拼音显示、候选词栏、键盘界面等。
 */
@SuppressLint("ViewConstructor")
class InputView(context: Context, private val service: ImeService) : LifecycleRelativeLayout(context), IResponseKeyEvent {
    private val appPrefs = getInstance()
    private val clipboardItemTimeout = appPrefs.clipboard.clipboardItemTimeout.getValue()
    private var chinesePrediction = true
    var isAddPhrases = false
    private val mChoiceNotifier = ChoiceNotifier()
    var mSkbRoot: RelativeLayout
    /**
     * 最近一次 initView 采用的悬浮模式 —— 布局是照这个模式建出来的。
     *
     * 拖动（onMoveKeyboardEvent）和窗口高度（ImeService.applyInputViewHeight）都必须以它为准。
     * 之前这两处各自读 env.keyboardModeFloat：env 一旦在会话中途被重算成另一种模式，
     * 就会出现「布局是悬浮、拖动走非悬浮」—— 两套 padding 同时生效，
     * 症状：贴右下角、拖动时键盘变大而不是移动、内容被裁切、菜单键消失、无法恢复。
     */
    var isFloatLayout: Boolean = false
        private set

    /** 悬浮键盘尺寸拖拽的虚线预览框（输入视图坐标）；null = 不画。 */
    var floatScalePreview: Rect? = null
        set(value) {
            field = value
            postInvalidateOnAnimation()
        }

    private val mPreviewDensity = resources.displayMetrics.density
    private val mPreviewStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * mPreviewDensity
        color = 0xCC33B5E5.toInt()
        pathEffect = DashPathEffect(floatArrayOf(6f * mPreviewDensity, 4f * mPreviewDensity), 0f)
    }
    private val mPreviewFill = Paint().apply { color = 0x1A33B5E5 }

    /** 拖动中由 dispatchDraw 绘制的把手（输入视图坐标）；null = 不画。 */
    private var mScaleHandleRect: Rect? = null
    private val mScaleHandleBg by lazy { ContextCompat.getDrawable(context, R.drawable.float_scale_handle_bg) }
    private val mScaleHandleIcon by lazy { ContextCompat.getDrawable(context, R.drawable.ic_float_scale) }

    fun setFloatScaleHandle(rect: Rect?) {
        mScaleHandleRect = rect
        postInvalidateOnAnimation()
    }

    /**
     * 预览框画在「所有子 View 之后」：作为子 View 加进来的话会被 InputView 的
     * clipToPadding / clipChildren 裁在键盘的右缘、下缘（用户实测只能往左/上扩）。
     * 拖动中的把手同理，也用自绘。
     */
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val r = floatScalePreview
        if (r != null) {
            canvas.drawRect(r, mPreviewFill)
            canvas.drawRect(r, mPreviewStroke)
        }
        val hr = mScaleHandleRect ?: return
        mScaleHandleBg?.let {
            it.alpha = 178
            it.bounds = hr
            it.draw(canvas)
        }
        mScaleHandleIcon?.let {
            val pad = (8 * mPreviewDensity).toInt()
            it.alpha = 178
            it.bounds = Rect(hr.left + pad, hr.top + pad, hr.right - pad, hr.bottom - pad)
            it.draw(canvas)
        }
    }
    var mSkbCandidatesBarView: CandidatesBar
    private var mHoderLayoutLeft: LinearLayout
    private var mHoderLayoutRight: LinearLayout
    private lateinit var mOnehandHoderLayout: LinearLayout
    var mAddPhrasesLayout: EditPhrasesView
    private var mLlKeyboardBottomHolder: LinearLayout
    private var mInputKeyboardContainer: RelativeLayout
    private lateinit var mRightPaddingKey: ManagedPreference.PInt
    private lateinit var mBottomPaddingKey: ManagedPreference.PInt
    private var mFullDisplayKeyboardBar: FullDisplayKeyboardBar? = null
    var hasSelection = false
    var hasSelectionAll = false
    /** 输入 @ 后弹出的邮箱域名联想（点候选直接补全域名） */
    private var mEmailDomainsActive = false
    private val EMAIL_DOMAINS = listOf(
        "qq.com", "163.com", "126.com", "gmail.com",
        "outlook.com", "foxmail.com", "sina.com", "icloud.com"
    )
    // 记录删除内容
    private val textBeforeCursors = StringQueue(50)

    init {
        LogUtil.d("1111111111111", "InputView init")
        initNavbarBackground(service)
        InputModeSwitcher.reset()
        mSkbRoot = LayoutInflater.from(context).inflate(R.layout.sdk_skb_container, this, false) as RelativeLayout
        addView(mSkbRoot)
        mSkbCandidatesBarView = mSkbRoot.findViewById(R.id.candidates_bar)
        mHoderLayoutLeft = mSkbRoot.findViewById(R.id.ll_skb_holder_layout_left)
        mHoderLayoutRight = mSkbRoot.findViewById(R.id.ll_skb_holder_layout_right)
        mInputKeyboardContainer = mSkbRoot.findViewById(R.id.ll_input_keyboard_container)
        mAddPhrasesLayout = EditPhrasesView(context)
        mLlKeyboardBottomHolder = mSkbRoot.findViewById(R.id.iv_keyboard_holder)
        KeyboardManager.instance.setData(mSkbRoot.findViewById(R.id.skb_input_keyboard_view), this)
        PopupComponent.get().root.let { root ->
            root.parent?.let { (it as ViewGroup).removeView(root) }
            addView(root, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                addRule(ALIGN_BOTTOM, mSkbRoot.id)
                addRule(ALIGN_LEFT, mSkbRoot.id)
            })
        }
        DecodingInfo.candidatesLiveData.observe(this) {
            updateCandidateBar()
            (KeyboardManager.instance.currentContainer as? CandidatesContainer)?.showCandidatesView()
        }
        initView(context)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun initView(context: Context) {
        LogUtil.d("1111111111111", "InputView initView")
        if (isAddPhrases) {
            if (mAddPhrasesLayout.parent == null) {
                addView(mAddPhrasesLayout, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    addRule(ABOVE, mSkbRoot.id)
                    addRule(ALIGN_LEFT, mSkbRoot.id)
                })
                mAddPhrasesLayout.handleAddPhrasesView()
            }
        } else {
            removeView(mAddPhrasesLayout)
        }
        mSkbCandidatesBarView.initialize(mChoiceNotifier)
        // 点建议行里被复制的内容 = 直接上屏（原来它是候选词，改成自定义行后丢了点击）
        mSkbCandidatesBarView.onSuggestionClick = { content ->
            service.currentInputConnection?.commitText(content, 1)
        }
        // 候选栏内容变化时让 Service 重算 insets（触摸区跟随可见内容）
        mSkbCandidatesBarView.onContentChanged = { service.updateInputViewShown() }
        val env = EnvironmentSingleton.instance
        val keyboardSetting = appPrefs.keyboardSetting
        val oneHandedModSwitch = keyboardSetting.oneHandedModSwitch.getValue()
        val oneHandedMod = keyboardSetting.oneHandedMod.getValue()
        if (::mOnehandHoderLayout.isInitialized) mOnehandHoderLayout.visibility = GONE
        if (oneHandedModSwitch) {
            mOnehandHoderLayout = if (oneHandedMod == KeyboardOneHandedMod.LEFT) mHoderLayoutRight else mHoderLayoutLeft
            mOnehandHoderLayout.apply {
                visibility = VISIBLE
                get(0).setOnClickListener { onClick(it) }
                get(1).setOnClickListener { onClick(it) }
                (get(1) as ImageButton).setImageResource(
                    if (oneHandedMod == KeyboardOneHandedMod.LEFT) R.drawable.ic_menu_one_hand_right else R.drawable.ic_menu_one_hand
                )
                layoutParams = layoutParams.apply {
                    width = env.holderWidth
                    height = env.skbHeight
                }
            }
        }
        mLlKeyboardBottomHolder.removeAllViews()
        mLlKeyboardBottomHolder.layoutParams.width = env.skbWidth
        mInputKeyboardContainer.layoutParams.width = env.inputAreaWidth
        isFloatLayout = env.floatModeNow
        // 悬浮模式下左上角菜单键也当拖动把手：底部小横条贴到屏幕最下时会被系统手势条抢占
        // （用户拖不上来）。单击行为不受影响（见 CandidatesBar 的触摸处理）。
        mSkbCandidatesBarView.onMenuKeyTouch =
            if (isFloatLayout) { _, e -> onFloatHandleTouch(e) } else null
        if (isFloatLayout) {
            val isLand = env.isLandscape
            val internal = appPrefs.internal
            mBottomPaddingKey = if (isLand) internal.keyboardBottomPaddingLandscapeFloat else internal.keyboardBottomPaddingFloat
            mRightPaddingKey = if (isLand) internal.keyboardRightPaddingLandscapeFloat else internal.keyboardRightPaddingFloat

            // 应用存储位移时只在「视图真正布局完成」后才 clamp：
            // 布局过程中的瞬时 height 偏小会把位移压小（症状：打字时键盘被往下压、下缘被裁）。
            // 拖动路径已经保证写入值合法，这里的 clamp 只是兜底。
            val kbH = maxOf(mSkbRoot.height, designKeyboardHeight())
            val kbW = mSkbRoot.width
            val canClamp = isLaidOut && kbH > 0 && kbH < height
            val maxBottom = if (canClamp) height - kbH else Int.MAX_VALUE
            val maxRight = if (isLaidOut && kbW > 0 && kbW < width) width - kbW else Int.MAX_VALUE
            val storedBottom = mBottomPaddingKey.getValue()
            val storedRight = mRightPaddingKey.getValue()
            bottomPadding = storedBottom.coerceIn(0, maxBottom)
            rightPadding = storedRight.coerceIn(0, maxRight)
            com.yuyan.inputmethod.util.ImeLog.d(
                "[pad] 应用存储位移 stored=$storedBottom→$bottomPadding storedR=$storedRight→$rightPadding" +
                    " laidOut=$isLaidOut thisH=$height rootH=$kbH maxB=$maxBottom"
            )
            mSkbRoot.bottomPadding = 0
            mSkbRoot.rightPadding = 0

            // 键盘根不再钉死高度（曾经钉过，是为了治「打字时根被压到 786」——
            // 那个的真正原因是框架给「系统级独立候选视图」预留了上方 133，
            // 已由 ImeService.onCreateCandidatesView 返回 null 根治）。
            //
            // 钉死的副作用：这里算 rootH 时 systemNavbarWindowsBottom 还是 0（insets 尚未回调），
            // 于是根被钉成 720+133+26+0 = 879，比自然高度 891 少 12 ——
            // 而底部移动条（iv_keyboard_holder）的高度 = 根高 − 按键容器高 = 891−853 = 38，
            // 被挤成 879−853 = 26，用户实测「小横条比以前小」。
            // 根改回 wrap_content 后：853（容器）+ 38（移动条）= 891，小横条恢复原样。
            refreshKeyboardWrapperHeight()

            mLlKeyboardBottomHolder.minimumHeight = env.heightForKeyboardMove
            val mIvKeyboardMove = ImageView(context).apply {
                setImageResource(R.drawable.ic_horizontal_line)
                isClickable = true
                isEnabled = true
            }
            mLlKeyboardBottomHolder.addView(mIvKeyboardMove)
            mIvKeyboardMove.setOnTouchListener { _, event -> onMoveKeyboardEvent(event) }
        } else {
            val fullDisplayEnable = appPrefs.internal.fullDisplayKeyboardEnable.getValue()
            // 全屏键盘条只在【竖屏】才建（横屏没有它）；占位条高度统一交给
            // refreshBottomHolderHeight() 算，避免这里和 windowInsets 监听各写一份条件再分歧
            if (fullDisplayEnable && !env.isLandscape) {
                mFullDisplayKeyboardBar = FullDisplayKeyboardBar(context, this)
                mLlKeyboardBottomHolder.addView(mFullDisplayKeyboardBar)
            }
            refreshBottomHolderHeight()
            bottomPadding = 0
            rightPadding = 0
            mBottomPaddingKey = appPrefs.internal.keyboardBottomPadding
            mRightPaddingKey = appPrefs.internal.keyboardRightPadding
            mSkbRoot.bottomPadding = mBottomPaddingKey.getValue()
            mSkbRoot.rightPadding = mRightPaddingKey.getValue()
        }
        // 键盘根尺寸变化埋点：悬浮键盘打字时 region 顶边在 100/233 之间跳（差 133），
        // 而候选栏自己的高度是稳定的（[h2] 只触发一次且 bar=133），所以要逐层打出
        // 根 / 容器 / 候选栏 / 按键区 / 底部 holder 的高度，定位是哪一层在变。
        if (!rootLayoutLogged) {
            rootLayoutLogged = true
            mSkbRoot.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or2, ob ->
                if (b - t != ob - ot || r - l != or2 - ol) {
                    // 键盘根高度/位置变了 → App 的可用区要跟着变。窗口尺寸没变时框架不会
                    // 主动重算 insets，这里补一次（放到下一帧，别在布局途中 requestLayout）。
                    post { service.requestInsetsUpdate() }
                    val ivP = IntArray(2).also { (parent as? View)?.getLocationInWindow(it) }
                    val rP = IntArray(2).also { mSkbRoot.getLocationInWindow(it) }
                    val cC = IntArray(2).also { mInputKeyboardContainer.getLocationInWindow(it) }
                    val bC = IntArray(2).also { mSkbCandidatesBarView.getLocationInWindow(it) }
                    com.yuyan.inputmethod.util.ImeLog.d(
                        "[root] h=${b - t} (old=${ob - ot})" +
                            " kbContainer=${mInputKeyboardContainer.height}" +
                            " bar=${mSkbCandidatesBarView.height}/${mSkbCandidatesBarView.visibility}" +
                            " keys=${mInputKeyboardContainer.findViewById<View>(R.id.skb_input_keyboard_view)?.height}" +
                            " bottomHolder=${mLlKeyboardBottomHolder.height}" +
                            // ivY/ivH = 输入视图在窗口里的 Y 和高度；rootY/rootH = 键盘根在窗口里的 Y 和高度。
                            // 判据：rootY + h 应当 ≤ ivY + ivH，否则键盘下缘被裁。
                            " ivY=${ivP[1]} ivH=${(parent as? View)?.height}" +
                            " ivPad=${(parent as? View)?.paddingBottom} ownPadB=$bottomPadding" +
                            " rootY=${rP[1]} rootPadB=${mSkbRoot.paddingBottom}" +
                            " contY=${cC[1]} barY=${bC[1]}" +
                            " holderMin=${mLlKeyboardBottomHolder.minimumHeight}" +
                            " holderVis=${mLlKeyboardBottomHolder.visibility}" +
                            " holderKids=${mLlKeyboardBottomHolder.childCount}" +
                            " parentLp=${(mInputKeyboardContainer.findViewById<View>(R.id.skb_input_keyboard_view)?.layoutParams)?.height}" +
                            " parentMeas=${(mInputKeyboardContainer.findViewById<View>(R.id.skb_input_keyboard_view) as? View)?.measuredHeight}" +
                            " container=${KeyboardManager.instance.currentContainer?.javaClass?.simpleName}" +
                            " contH=${KeyboardManager.instance.currentContainer?.height}" +
                            " contLp=${KeyboardManager.instance.currentContainer?.layoutParams?.height}" +
                            " skbW=${EnvironmentSingleton.instance.skbWidth} rootW=${mSkbRoot.width}" +
                            " keysW=${mInputKeyboardContainer.findViewById<View>(R.id.skb_input_keyboard_view)?.width}" +
                            " skbH=${EnvironmentSingleton.instance.skbHeight}" +
                            " areaH=${EnvironmentSingleton.instance.heightForCandidatesArea}"
                    )
                }
            }
        }
        updateTheme()
    }

    private var initialTouchX = 0f
    private var initialTouchY = 0f
    private var rightPaddingValue = 0
    private var bottomPaddingValue = 0
    private var mLastAlignFloat: Boolean? = null

    // 窗口高度恢复「原行为」：保持 wrap_content、mSkbRoot 仍底对齐 XML（含全面屏
    // 优化底部条）。之前在 onMeasure 里按 mSkbRoot.bottom 强行收缩窗口高度，导致
    // 窗口高度随候选栏内容变化 → 键盘上下跳，且底部全面屏条被切掉（失效）。
    // 死区问题改由 ImeService 的 touchableRegion 精确圈「候选栏+键盘」解决：
    // 窗口里 region 之外的区域不认领触摸，同样没有死区。

    /**
     * 键盘「应有的」完整高度（设计高度，不受父容器挤压影响）。
     *
     * 悬浮模式下键盘根是 wrap + 底部对齐，可用高度 = 输入视图高度 − 位移：
     * 位移越大 → 可用空间越小 → 键盘被父容器压扁（日志实测按键区 720↔625）。
     * 而拖动上限如果拿「被压扁后的实测高度」来算，会得到更大的上限，于是
     * 「位移越大 → 越扁 → 上限越大」形成自洽循环，两个状态互相喂。
     * 上限必须用这个常量，循环才能断开。
     */
    private fun designKeyboardHeight(): Int {
        val env = EnvironmentSingleton.instance
        return env.skbHeight + env.heightForCandidatesArea +
            env.heightForKeyboardMove + env.systemNavbarWindowsBottom
    }

    /**
     * 按键容器（包裹层）高度 = 按键区 + 候选区，必须跟着 EnvironmentSingleton 一起变。
     *
     * 原来只在 initView 里设一次。拖动「调整键盘高度」时 skbHeight 变了但没重设这层，
     * 于是键盘根的总高度不变 —— 表现是**上界钉住不动、只有按键区下沿跟着变**
     * （用户实测「拖上面的把手时是键盘下界在变」）。
     *
     * 实测证据（非悬浮模式，skbH=640 areaH=203 应为 843）：
     *   [root] kbContainer=853 bar=203 keys=576 skbH=576 areaH=203
     * 853 = 720+133 是**悬浮模式**的值 —— 这层停留在上一次悬浮会话算出的尺寸。
     *
     * 同时同步按键区容器（keyboardRootView = skb_input_keyboard_view）的 layoutParams.height：
     * KeyboardManager.setData 只在 init 调一次，之后尺寸变化不再同步（详见函数内注释）。
     */
    /**
     * 几何 / 悬浮模式变化后的统一重建入口（旋转、切悬浮、改键盘高度、清除数据后首次唤起都走这里）。
     *
     * 为什么必须「重建」而不是只改尺寸：键位矩形是创建时按 skbWidth/skbHeight 算好的
     * （SoftKey.setSkbCoreSize），只改窗口/容器尺寸就是「内容按旧尺寸画、窗口按新尺寸裁」——
     * 表现就是底部一行（空格/回车）或右侧一列被裁掉，只有「重置键盘高度」才会恢复。
     */
    fun rebuildForGeometryChange() {
        // 未 attach 时重建没有意义：initView 里所有 clamp/测量都拿不到有效宽高，
        // 会把布局建坏（贴角 / 无移动条 / 内容按旧宽度画）。交给 service 的 pending 机制，
        // 等键盘真正显示（onStartInputView）时再来。
        if (!isAttachedToWindow) {
            com.yuyan.inputmethod.util.ImeLog.d("[geom] 视图未 attach，跳过重建，等显示时再重建")
            service.requestGeometryRebuild()
            return
        }
        EnvironmentSingleton.instance.initData(context)
        KeyboardLoaderUtil.instance.clearKeyboardMap()
        KeyboardManager.instance.clearKeyboard()   // → initView：重建布局/移动条/内边距（isFloatLayout 随之刷新）
        KeyboardManager.instance.switchKeyboard()
        refreshKeyboardWrapperHeight()
        service.onGeometryApplied()
    }

    /** 键盘高度变化（拖动/重置）后的收尾：包裹层、窗口高度、App 的 insets 都要跟着走，
     *  否则非悬浮时输入框不随实际高度上移、悬浮时又被错误顶起。 */
    fun onKeyboardHeightChanged() {
        refreshKeyboardWrapperHeight()
        service.onGeometryApplied()
    }

    fun refreshKeyboardWrapperHeight() {
        val env = EnvironmentSingleton.instance
        mInputKeyboardContainer.layoutParams?.let {
            val want = env.skbHeight + env.heightForCandidatesArea
            // 只在真的不同时才写，避免 onSizeChanged 里反复触发布局
            if (want > 0 && it.height != want) {
                it.height = want
                mInputKeyboardContainer.layoutParams = it
            }
        }
        // 按键区容器的高度也要一起同步：KeyboardManager.setData 只在 init 调一次，
        // 把它钉成当时的 env.skbHeight；之后悬浮↔非悬浮切换 / 调整键盘高度都不会再改它，
        // 导致 layoutParams 与实测高度长期不一致（目前靠 InputViewParent.onMeasure 的
        // EXACTLY 兜住，但 layoutParams 一直是陈旧值）。同样幂等：值不同才写。
        if (env.skbHeight > 0) {
            mSkbRoot.findViewById<View>(R.id.skb_input_keyboard_view)?.let { keyboardRootView ->
                keyboardRootView.layoutParams?.let {
                    if (it.height != env.skbHeight) {
                        it.height = env.skbHeight
                        keyboardRootView.layoutParams = it
                    }
                }
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // [iv] 埋点留在 post 外，用「进入本次回调时」的当前值打印，方便与 post 里改后的值对比。
        com.yuyan.inputmethod.util.ImeLog.d(
            "[iv] h=$h old=$oldh pad=$bottomPadding rootH=${mSkbRoot.height}" +
                " insetT=${rootWindowInsets?.systemWindowInsetTop}" +
                " insetB=${rootWindowInsets?.systemWindowInsetBottom}"
        )
        // onSizeChanged 是布局回调，在里面 setLayoutParams（refreshKeyboardWrapperHeight）
        // 或直接改 this.bottomPadding 会再次 requestLayout，造成布局抖动/反复重排
        //（悬浮键盘打字时尤其明显）。挪到 post：等这一轮布局收尾后再改尺寸。
        post {
            // 输入视图高度变化（窗口内容区/系统栏变化，实测打字时会在 1954/1821 之间跳，
            // 差值 133）→ 位移必须按新的可用高度重新收一遍：
            // 否则「位移 + 键盘高 > 输入视图高」会把键盘挤出可视区（表现为下缘被裁）。
            if (EnvironmentSingleton.instance.keyboardModeFloat) {
                val maxPad = (h - designKeyboardHeight()).coerceAtLeast(0)
                if (bottomPadding > maxPad) bottomPadding = maxPad
            }
            // 窗口尺寸变化时包裹层也要按当前 env 重算（悬浮↔非悬浮切换后 initView 里那次
            // 可能用的是切换前的值，实测非悬浮模式残留悬浮的 853 而非 843）。
            refreshKeyboardWrapperHeight()
        }
    }

    private var rootLayoutLogged = false
    private var mSkbRootHeight = 0
    private var mSkbRootWidth = 0

    // 菜单键拖动：超过阈值才“接管”，否则把事件留给点击（返回 false = 不消费）
    private var mHandleDownX = 0f
    private var mHandleDownY = 0f
    private var mHandleDragging = false

    /**
     * 悬浮模式下把左上角菜单键当作第二个拖动把手。
     *
     * 为什么需要：键盘被拖到屏幕最下方时，底部那条小横条正好落在系统手势导航条上，
     * 触摸被系统抢占 → 只能看到键盘却拖不回来（用户实测）。菜单键在左上角，永远可及。
     *
     * 规则：DOWN 只记录起点并交给原点击流程（不消费）；位移超过 8dp 才接管并开始拖动；
     * 一旦接管，本次手势的 UP 也吞掉，避免拖完又触发一次点击。
     */
    private fun onFloatHandleTouch(event: MotionEvent): Boolean {
        if (!isFloatLayout) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mHandleDownX = event.rawX
                mHandleDownY = event.rawY
                mHandleDragging = false
                onMoveKeyboardEvent(event)   // 记录初始位移基准
                return false                 // 不消费：单击仍然有效
            }
            MotionEvent.ACTION_MOVE -> {
                if (!mHandleDragging) {
                    val slop = (8 * resources.displayMetrics.density)
                    if ((event.rawX - mHandleDownX).absoluteValue > slop ||
                        (event.rawY - mHandleDownY).absoluteValue > slop) {
                        mHandleDragging = true
                        com.yuyan.inputmethod.util.ImeLog.d("[move] 菜单键接管拖动")
                    }
                }
                if (mHandleDragging) {
                    onMoveKeyboardEvent(event)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDragging = mHandleDragging
                if (wasDragging) onMoveKeyboardEvent(event)
                mHandleDragging = false
                return wasDragging
            }
        }
        return false
    }

    private fun onMoveKeyboardEvent(event: MotionEvent?): Boolean {
        // 【基准一致性】本方法与 BaseContainer.onMoveKeyboardEvent 写的是同一组位移 prefs，
        // 但 clamp 上限的基准不同：这里用 mSkbRootHeight = maxOf(mSkbRoot.height, designKeyboardHeight())，
        // 是正确基准 —— 用实测高会形成「越扁→上限越大」的自洽循环（见 designKeyboardHeight 注释）；
        // 而 BaseContainer 版用的是 mSkbRoot.height（实测高）。两者行为会分叉，
        // 若修改任一处的 clamp 逻辑，务必同步另一处。
        when (event?.action) {
            MotionEvent.ACTION_DOWN -> {
                bottomPaddingValue = mBottomPaddingKey.getValue()
                rightPaddingValue = mRightPaddingKey.getValue()
                initialTouchX = event.rawX
                initialTouchY = event.rawY
                mSkbRootHeight = maxOf(mSkbRoot.height, designKeyboardHeight())
                mSkbRootWidth = mSkbRoot.width
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - initialTouchX
                val dy = event.rawY - initialTouchY
                val env = EnvironmentSingleton.instance

                if (dx.absoluteValue > 10) {
                    // coerceIn 在 min>max 时会抛 IllegalArgumentException：窗口处于 wrap 瞬时态、
                    // 或 mSkbRoot 被 padding 撑大时 this.width < mSkbRootWidth，上限会变成负数。
                    // 用 maxOf(0, ...) 把上限兜到 0（等价于 BaseContainer 里的 if/else 写法），
                    // 拖动时不会崩，最坏只是暂时夹到 0。
                    rightPaddingValue = (rightPaddingValue - dx.toInt()).coerceIn(0, maxOf(0, this.width - mSkbRootWidth))
                    initialTouchX = event.rawX
                    if (isFloatLayout) rightPadding = rightPaddingValue else mSkbRoot.rightPadding = rightPaddingValue
                }
                if (dy.absoluteValue > 10) {
                    // 上限用 this.height：窗口高度已在 applyInputViewHeight 里设成
                    // MATCH_PARENT（日志 winH=-1），this.height 是稳定的窗口高度
                    //（= 屏幕高 - 状态栏/导航栏），不是当初那个「键盘高 + 位移」的 wrap 值。
                    // 用 mScreenHeight 会偏大（超出窗口可见范围），把键盘顶出窗口顶边。
                    // 同上：this.height < mSkbRootHeight 时上限为负，coerceIn 会抛异常
                    bottomPaddingValue = (bottomPaddingValue - dy.toInt()).coerceIn(0, maxOf(0, this.height - mSkbRootHeight))
                    com.yuyan.inputmethod.util.ImeLog.d(
                        "[move] dy=$dy pad=$bottomPaddingValue thisH=$height rootH=$mSkbRootHeight"
                    )
                    initialTouchY = event.rawY
                    if (isFloatLayout) bottomPadding = bottomPaddingValue else mSkbRoot.bottomPadding = bottomPaddingValue
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mRightPaddingKey.setValue(rightPaddingValue)
                mBottomPaddingKey.setValue(bottomPaddingValue)
            }
        }
        return false
    }

    // 皮肤背景「缩放」结果缓存：scale 一张整屏位图要新建 w*h 的 bitmap（十几 MB），
    // 同主题同尺寸直接复用，避免每次 updateTheme 都重新分配
    private var bgScaleKey: String? = null
    private var bgScaledBitmap: android.graphics.Bitmap? = null

    fun updateTheme() {
        val perfT0 = android.os.SystemClock.elapsedRealtime()
        setBackgroundResource(android.R.color.transparent)
        val activeTheme = ThemeManager.activeTheme
        val keyTextColor = activeTheme.keyTextColor
        val env = EnvironmentSingleton.instance

        val background = activeTheme.backgroundDrawable(ThemeManager.prefs.keyBorder.getValue())
        if (background is BitmapDrawable) {
            val w = env.skbWidth
            val h = env.inputAreaHeight
            val key = "${activeTheme.name}|$w|$h"
            val scaledBitmap = if (key == bgScaleKey && bgScaledBitmap != null) {
                bgScaledBitmap!!
            } else {
                background.bitmap.scale(w, h).also {
                    bgScaleKey = key
                    bgScaledBitmap = it
                }
            }
            mSkbRoot.background = scaledBitmap.toDrawable(context.resources).apply {
                colorFilter = background.colorFilter
            }
        } else {
            mSkbRoot.background = background
        }
        mSkbCandidatesBarView.updateTheme(keyTextColor)
        if (::mOnehandHoderLayout.isInitialized) {
            (mOnehandHoderLayout[0] as ImageButton).drawable?.setTint(keyTextColor)
            (mOnehandHoderLayout[1] as ImageButton).drawable?.setTint(keyTextColor)
        }
        mFullDisplayKeyboardBar?.updateTheme(keyTextColor)
        mAddPhrasesLayout.updateTheme(activeTheme)
        com.yuyan.inputmethod.util.ImeLog.d(
            "[perf] updateTheme ${android.os.SystemClock.elapsedRealtime() - perfT0}ms " +
                "bg=${if (background is BitmapDrawable) "bitmap" else "color"}"
        )
    }

    private fun onClick(view: View) {
        val keyboardSetting = appPrefs.keyboardSetting
        if (view.id == R.id.ib_holder_one_hand_none) {
            keyboardSetting.oneHandedModSwitch.setValue(!keyboardSetting.oneHandedModSwitch.getValue())
        } else {
            val currentMod = keyboardSetting.oneHandedMod.getValue()
            keyboardSetting.oneHandedMod.setValue(if (currentMod == KeyboardOneHandedMod.LEFT) KeyboardOneHandedMod.RIGHT else KeyboardOneHandedMod.LEFT)
        }
        EnvironmentSingleton.instance.initData()
        KeyboardLoaderUtil.instance.clearKeyboardMap()
        KeyboardManager.instance.apply {
            clearKeyboard()
            switchKeyboard()
        }
    }

    override fun responseLongKeyEvent(result: Pair<PopupMenuMode, String>) {
        val (mode, value) = result
        // 松手时 dismissPreview 会补发一次空事件（triggerFocused 已没有内容），
        // 那不是按键 —— 之前它把刚弹出的 @ 邮箱联想顺手清掉了（用户：一松手就消失）
        if (mode == PopupMenuMode.None && value.isEmpty()) return
        cancelEmailSuggestion()
        // "/" 和 "`" 在中文模式下要送进引擎（万象命令前缀 / 输入中反查引导符），
        // 此时绝不能先自动选词：否则「lk 上滑 /」会先把 lk 的候选上屏，
        // 用户就打不出 lk/mm 这类间接辅助（同文输入法下正常，差别就在这里）
        val isRimeFuncKey = InputModeSwitcher.isChinese && (value == "/" || value == "`")
        if (!isRimeFuncKey && mode != PopupMenuMode.None && !DecodingInfo.isAssociate && !DecodingInfo.isCandidatesEmpty) {
            if (InputModeSwitcher.isChinese || InputModeSwitcher.isEnglish) chooseAndUpdate()
        }

        when (mode) {
            PopupMenuMode.Text -> {
                // 上滑/长按打出的符号：中文模式下 "/" 交给引擎（万象命令模式），
                // 否则直接上屏（此前所有来源的 "/" 都是直接上屏，命令永远触发不了）
                if (!inputRimeFuncKeyIfChinese(value)) {
                    if (SymbolPreset.containsKey(value)) commitPairSymbol(value) else commitText(value)
                }
            }
            PopupMenuMode.SwitchIME -> InputMethodUtil.showPicker()
            PopupMenuMode.EMOJI -> onSettingsMenuClick(SkbMenuMode.Emojicon)
            PopupMenuMode.EnglishCell -> {
                val pref = appPrefs.input.abcSearchEnglishCell
                pref.setValue(!pref.getValue())
                KeyboardManager.instance.switchKeyboard()
            }
            PopupMenuMode.Clear -> {
                if (isAddPhrases) mAddPhrasesLayout.clearPhrasesContent()
                else service.getTextBeforeCursor(1000).takeIf { it.isNotEmpty() }?.let {
                    textBeforeCursors.push(it)
                    service.deleteSurroundingText(1000)
                }
            }
            PopupMenuMode.Revertl -> textBeforeCursors.popInReverseOrder()?.takeIf { it.isNotEmpty() }?.let { commitText(it) }
            PopupMenuMode.Enter -> commitText("\n")
            else -> {}
        }
        if (mode == PopupMenuMode.Clear) resetToIdleState()
    }

    override fun responseHandwritingResultEvent(words: Array<CandidateListItem>) {
        DecodingInfo.cacheCandidates(words)
    }

    override fun responseKeyEvent(sKey: SoftKey) {
        cancelEmailSuggestion()
        val keyCode = sKey.code
        if(sKey.isUserDefKey)processUserDefKey(keyCode, sKey.keyLabel)
        else if(sKey.isUniStrKey){
            // 中文模式下符号页的 "/" 是 rime 的功能键（万象用它进入命令模式），
            // 必须送进引擎进组合区（待编辑区），否则会被当普通符号直接上屏。
            if (inputRimeFuncKeyIfChinese(sKey.label)) return
            if (!DecodingInfo.isAssociate && !DecodingInfo.isCandidatesEmpty) chooseAndUpdate()
            sKey.label.takeIf(String::isNotEmpty)?.let {
                if (SymbolPreset.containsKey(it)) commitPairSymbol(it) else commitText(it)
            }
        } else if (InputModeSwitcher.isNumberSkb &&
            (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ||
                keyCode == KeyEvent.KEYCODE_AT || keyCode == KeyEvent.KEYCODE_PERIOD) &&
            sKey.keyLabel.isNotEmpty()) {
            // 数字键盘：数字/小数点/@ 用文本提交（远控类应用只转发文本，sendKeyEvent 会被丢掉）。
            // 只对数字键盘生效 —— 九键的 1~9 是拼音键位，必须继续走引擎。
            commitText(sKey.keyLabel)
        } else {
            // 九键/笔画：内置方案是「大写键位码」，强制大写。
            // 乱序17 要看绑的是不是内置方案：内置 double_pinyin_ls17 的 prism 是大写，
            // 但第三方方案（如万象 /lxsq 切出来的乱序17）prism 是小写 —— 硬加大写会永久查不到。
            val layout = InputModeSwitcher.skbLayout
            val metaState = when {
                layout == InputModeSwitcher.MASK_SKB_LAYOUT_T9_PINYIN ||
                    layout == InputModeSwitcher.MASK_SKB_LAYOUT_STROKE -> KeyEvent.META_CAPS_LOCK_ON
                layout == InputModeSwitcher.MASK_SKB_LAYOUT_LX17 &&
                    Kernel.getCurrentRimeSchema() == CustomConstant.SCHEMA_ZH_DOUBLE_LX17 -> KeyEvent.META_CAPS_LOCK_ON
                else -> InputModeSwitcher.mToggleStates.modifiers
            }
            processKeyUp(KeyEvent(0, 0, KeyEvent.ACTION_UP, keyCode, 0, metaState, 0, 0, KeyEvent.FLAG_SOFT_KEYBOARD))
        }
    }


    fun processKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) return true
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_APOSTROPHE, KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DEL -> return true
            // 返回键只在键盘显示时消费（此时用来收起键盘）。
            // 之前无条件 return true，DOWN 就被吃掉，processSystemKeys 那个
            // “键盘没显示就不消费”的判断永远走不到 —— 结果输入法运行期间
            // 系统返回（含边缘侧滑手势）全被吞掉，杀进程才好、重开又坏。
            KeyEvent.KEYCODE_BACK -> return service.isInputViewShown
        }
        return false
    }

    fun processKeyUp(event: KeyEvent): Boolean {
        cancelEmailSuggestion()
        if(event.isSystem) return processSystemKeys(event)
        else if(isFunctionKey(event.keyCode)){
            processFunctionKey(event)
            return true
        }
        InputModeSwitcher.resetCharCase()
        val englishCellDisable = InputModeSwitcher.isEnglish && !appPrefs.input.abcSearchEnglishCell.getValue()
        return when {
            englishCellDisable -> processEnglishKey(event)
            InputModeSwitcher.isEnglish || InputModeSwitcher.isChinese -> processInput(event)
            else -> processEnglishKey(event)
        }
//        return if(appPrefs.input.abcSearchEnglishCell.getValue() || InputModeSwitcherManager.isChinese)processInput(event) else processEnglishKey(event)
    }

    /** 某些键码用 KeyCharacterMap 取不到字符（返回 0）时的兜底 */
    private fun charForKeyCode(keyCode: Int): String = when (keyCode) {
        KeyEvent.KEYCODE_AT -> "@"
        KeyEvent.KEYCODE_PERIOD -> "."
        KeyEvent.KEYCODE_STAR -> "*"
        KeyEvent.KEYCODE_POUND -> "#"
        else -> ""
    }

    private fun processEnglishKey(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        // 软键盘合成的 KeyEvent unicodeChar 恒为 0，必须经 KeyCharacterMap 解析，
        // 否则这里提交出去的是 NUL 字符（英文模式打不出字母）
        val keyChar = if (event.unicodeChar != 0) event.unicodeChar
            else android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
                .get(keyCode, event.metaState)
        val label = keyChar.toChar().toString()
        var result = true
        when {
            keyCode == KeyEvent.KEYCODE_DEL -> {
                service.getTextBeforeCursor(1).takeIf { it.isNotEmpty() }?.let { textBeforeCursors.push(it) }
                sendKeyEvent(keyCode)
            }
            keyCode in (KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) -> {
                textBeforeCursors.clear()
                commitText(label)
            }
            // 数字键盘 / 数字输入框：数字和常用符号用「文本提交」而不是键值事件。
            // 远控类应用（UU远程等）只转发文本，InputConnection.sendKeyEvent 会被丢掉——
            // 表现为「主键盘上滑数字能传过去，数字键盘里的数字传不过去」（用户实测）。
            keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ||
                keyCode == KeyEvent.KEYCODE_PERIOD || keyCode == KeyEvent.KEYCODE_AT -> {
                textBeforeCursors.clear()
                val text = if (keyChar != 0) label else charForKeyCode(keyCode)
                if (text.isNotEmpty()) commitText(text) else sendKeyEvent(keyCode)
            }
            keyCode != 0 -> sendKeyEvent(keyCode)
            label.isNotEmpty() -> if (SymbolPreset.containsKey(label)) commitPairSymbol(label) else commitText(label)
            else -> result = false
        }
        return result
    }

    // 系统按键只处理返回键，当点击返回键且软键盘显示时，隐藏键盘并消费事件
    private fun processSystemKeys(event: KeyEvent): Boolean {
        return when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> if (service.isInputViewShown) { requestHideSelf(); true } else false
            else -> false
        }
    }

    fun isFunctionKey(keyCode: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_CLEAR, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT, KeyEvent.KEYCODE_LANGUAGE_SWITCH, KeyEvent.KEYCODE_SYM,
            KeyEvent.KEYCODE_PICTSYMBOLS, KeyEvent.KEYCODE_NUM -> return true
        }
        return false
    }

    private fun processFunctionKey(event: KeyEvent) {
        when (val keyCode = event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_SPACE -> {
                // 透传条件里加上「组合串为空」——「没有候选」不等于「不在输入」。
                // 组合非空但候选暂空时（URL 输入框、未成词、万象命令等）若把空格透传，
                // 组合串会被 resetToIdleState 丢掉、空格被塞进输入框，而不是把待编辑内容上屏。
                // 判据与上面的回车分支一致。
                val composing = DecodingInfo.composingStrForRawCommit
                if (DecodingInfo.isAssociate || (DecodingInfo.isCandidatesEmpty && composing.isEmpty() && !DecodingInfo.hasComposition)) {
                    if (keyCode == KeyEvent.KEYCODE_SPACE) {
                        // 空格用「文本提交」而不是键值事件：
                        // 远控类应用（UU远程等）只转发文本，InputConnection.sendKeyEvent
                        // 会被丢掉 —— 表现为「字母能传到电脑，空格传不过去」。
                        // 与同文一致（Trime 的 send: space 也是交给 RIME 当普通字符提交成文本），
                        // 也与本文件 commitDecInfoText() 里英文模式的处理保持一致。
                        service.commitText(" ")
                    } else {
                        sendKeyEvent(keyCode)
                    }
                    resetToIdleState()
                } else if (DecodingInfo.isCandidatesEmpty) {
                    // 组合非空、候选暂空 → 把待编辑内容原样上屏（与回车一致）
                    commitDecInfoText(composing)
                    resetToIdleState()
                } else chooseAndUpdate()
            }
            KeyEvent.KEYCODE_CLEAR -> resetToIdleState()
            KeyEvent.KEYCODE_ENTER -> {
                // 待编辑栏还有内容（引擎仍在组合）时，回车先把组合串原样上屏。
                // 不能用 isCandidatesEmpty 判断：组合非空但候选暂空时（万象命令、未成词、
                // URL 输入框等）会被误判成「没在输入」，于是把回车直接透传给应用 ——
                // 网址栏里就变成触发搜索，而不是上屏待编辑内容（同文 Trime 会先上屏）。
                val composing = DecodingInfo.composingStrForRawCommit
                if (DecodingInfo.isAssociate) {
                    sendKeyEvent(keyCode)
                } else if (composing.isNotEmpty()) {
                    commitDecInfoText(composing)
                } else if (!DecodingInfo.hasComposition) {
                    // 引擎没有 preedit = 真的没在输入，回车透传给应用
                    sendKeyEvent(keyCode)
                }
                // 组合里只剩引擎提示（万象反查的〔反查：拆分|笔画〕之类）时，
                // 回车只退出组合：不上屏提示文案，也不透传成换行
                resetToIdleState()
            }
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> {
                if(InputModeSwitcher.isChinese && !DecodingInfo.isEngineFinish) processInput(KeyEvent(0, 0, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_APOSTROPHE, 0, 0, 0, 0, KeyEvent.FLAG_SOFT_KEYBOARD))
                else InputModeSwitcher.processShiftKey(keyCode)
            }
        }
    }


    private fun processUserDefKey(keyCode: Int, label: String) {
        when {
            keyCode == InputModeSwitcher.USER_KEYCODE_CURSOR_DIRECTION -> {
                resetToIdleState()
                return
            }
            // 中文标点键（「，」的 code 是 USER_KEYCODE_COMMA_EMOJI=-8，走的就是这里）
            // 在组合中必须送进引擎，不能先自动选词上屏 —— 方案里的 processor/punctuator
            // 是按 Rime 键名（X11 keysym）判断的，直接 commitText("，") 等于把组合串
            // 选词上屏再补一个逗号（万象 super_tips 提示按逗号不上屏就是这个原因）。
            // 非中文 / 无组合串 / 非标点时 helper 返回 false，行为保持原样。
            inputRimeFuncKeyIfChinese(label) -> return
            !DecodingInfo.isAssociate && !DecodingInfo.isCandidatesEmpty -> {
                if (InputModeSwitcher.isChinese || InputModeSwitcher.isEnglish) chooseAndUpdate()
            }
        }

        when (keyCode) {
            InputModeSwitcher.USER_KEYCODE_SYMBOL -> {
                KeyboardManager.instance.switchKeyboard(KeyboardManager.KeyboardType.SYMBOL)
                (KeyboardManager.instance.currentContainer as? SymbolContainer)?.setSymbolsView()
            }
            InputModeSwitcher.USER_KEYCODE_EMOJI -> onSettingsMenuClick(SkbMenuMode.Emojicon)
            in InputModeSwitcher.USER_KEYCODE_RETURN..InputModeSwitcher.USER_KEYCODE_LANG -> InputModeSwitcher.switchModeForUserKey(keyCode)
            in InputModeSwitcher.USER_KEYCODE_PASTE..InputModeSwitcher.USER_KEYCODE_CUT -> commitTextEditMenu(KeyPreset.textEditMenuPreset[keyCode])
            InputModeSwitcher.USER_KEYCODE_MOVE_START -> service.setSelection(0, if (hasSelection) selEnd else 0)
            InputModeSwitcher.USER_KEYCODE_MOVE_END -> {
                if (hasSelection) {
                    val start = selStart
                    commitTextEditMenu(KeyPreset.textEditMenuPreset[InputModeSwitcher.USER_KEYCODE_SELECT_ALL])
                    postDelayed(100) { service.setSelection(start, selEnd) }
                } else {
                    commitTextEditMenu(KeyPreset.textEditMenuPreset[InputModeSwitcher.USER_KEYCODE_SELECT_ALL])
                    postDelayed(100) { service.sendCombinationKeyEvents(KeyEvent.KEYCODE_DPAD_RIGHT)}
                }
            }
            InputModeSwitcher.USER_KEYCODE_SELECT_MODE -> {
                hasSelection = !hasSelection
                if (!hasSelection) service.sendCombinationKeyEvents(KeyEvent.KEYCODE_DPAD_RIGHT)
            }
            InputModeSwitcher.USER_KEYCODE_SELECT_ALL -> {
                hasSelectionAll = !hasSelectionAll
                if (!hasSelectionAll) service.sendCombinationKeyEvents(KeyEvent.KEYCODE_DPAD_RIGHT)
                else commitTextEditMenu(KeyPreset.textEditMenuPreset[keyCode])
            }
            else -> {
                if(label.isNotEmpty()){
                    if (SymbolPreset.containsKey(label)) commitPairSymbol(label) else commitText(label)
                }
            }
        }
    }

    private fun processInput(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        // 软键盘合成的 KeyEvent 无 unicodeChar（恒 0），必须经 KeyCharacterMap 解析，
        // 否则按键进不了 Rime、直接当原始按键发给编辑框（表现为"打不出字"）
        val keyChar = if (event.unicodeChar != 0) event.unicodeChar
            else android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
                .get(keyCode, event.metaState)
        val label = keyChar.toChar().toString()

        // 数字键盘：数字一律用文本提交（远控类应用只转发文本，sendKeyEvent 会被丢掉；
        // 与 processEnglishKey 里的数字处理保持同一套行为）
        if (InputModeSwitcher.isNumberSkb && keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            textBeforeCursors.clear()
            commitText(label)
            return true
        }

        return when {
            keyCode == KeyEvent.KEYCODE_DEL -> {
                // 引擎仍在组合（未结束）→ 退引擎；否则才发给编辑框删已上屏的字。
                // 不能用 isCandidatesEmpty 判断：组合非空但没有候选词时（万象命令、
                // 未成词、上屏瞬间）会误判成"没在输入"，于是删了编辑框的字、待编辑区
                // 却不变，继续打字还在变多（用户实测）。
                // 也不能只看 isEngineFinish（= 按键栈是否为空）：栈里残留过期的按键记录时，
                // 它会在引擎早已没有组合的情况下仍报"还在输入"，退格就永远只走引擎、
                // 编辑框里的字一个也删不掉 —— 长按删一段文字时表现为「删到一半突然不动了」
                // （用户实测）。这里以引擎真实的 preedit 为准。
                val engineComposing = com.yuyan.inputmethod.core.Rime.compositionText.isNotEmpty()
                if (!engineComposing || DecodingInfo.isAssociate) {
                    service.getTextBeforeCursor(1).takeIf { it.isNotEmpty() }?.let { textBeforeCursors.push(it) }
                    sendKeyEvent(keyCode)
                } else {
                    DecodingInfo.deleteAction()
                    updateCandidate()
                }
                true
            }
            // KEYCODE_SLASH 同样交给引擎：万象用 "/" 触发命令模式，
            // 落到默认分支会被直接上屏（不进待编辑区）。
            // KEYCODE_SLASH / KEYCODE_GRAVE 同样交给引擎：万象用 "/" 和 "`" 触发命令模式
            (Character.isLetterOrDigit(keyChar) && keyCode != KeyEvent.KEYCODE_0) || keyCode == KeyEvent.KEYCODE_APOSTROPHE || keyCode == KeyEvent.KEYCODE_SEMICOLON || keyCode == KeyEvent.KEYCODE_SLASH || keyCode == KeyEvent.KEYCODE_GRAVE -> {
                textBeforeCursors.clear()
                DecodingInfo.inputAction(event)
                val raw = com.yuyan.inputmethod.RimeEngine.pendingRawCommit
                if (raw.isNotEmpty()) {
                    // 引擎没消费这个键（ascii 直输 / 方案不认）→ 原样上屏，
                    // 否则字符被静默丢弃（英文模式打不出字母）
                    com.yuyan.inputmethod.RimeEngine.pendingRawCommit = ""
                    commitText(raw)
                    resetToIdleState()
                } else {
                    updateCandidate()
                }
                true
            }
            keyCode != 0 -> {
                if (!DecodingInfo.isCandidatesEmpty && !DecodingInfo.isAssociate) chooseAndUpdate()
                sendKeyEvent(keyCode)
                resetToIdleState()
                true
            }
            label.isNotEmpty() -> {
                if (!DecodingInfo.isCandidatesEmpty && !DecodingInfo.isAssociate) chooseAndUpdate()
                if (SymbolPreset.containsKey(label)) commitPairSymbol(label) else commitText(label)
                true
            }
            else -> false
        }
    }

    fun resetToIdleState() {
        if (mEmailDomainsActive) {
            com.yuyan.inputmethod.util.ImeLog.d("[email] resetToIdle 清掉邮箱联想")
        }
        mEmailDomainsActive = false
        DecodingInfo.keepCandidatesOnReset = false
        resetCandidateWindow()
        if (hasSelectionAll) hasSelectionAll = false
    }

    /** 中文模式下 rime 的功能键必须送进引擎进组合区（万象用 "/" 和 "`" 进入命令模式），
     *  否则会被当普通符号直接上屏；返回 true 表示已按引擎处理。 */
    private fun inputRimeFuncKeyIfChinese(value: String): Boolean {
        if (!InputModeSwitcher.isChinese) return false
        var metaState = 0
        val keyCode = when (value) {
            "/" -> KeyEvent.KEYCODE_SLASH
            "`" -> KeyEvent.KEYCODE_GRAVE
            else -> {
                // 中文标点同样要送进引擎：方案里的 processor 是按 Rime 键名（X11 keysym）
                // 判断的。万象 super_tips 的 tips_key = "comma" 就是这样 —— 只有把「，」
                // 当成 keysym 0x2C 送进去（key:repr() == "comma"）才会触发提示上屏；
                // 原来走的是 chooseAndUpdate() + commitText("，")，等于先把组合串选词
                // 上屏、再补一个逗号，表现就是「提示显示着，按逗号却打出了 aaerfa，」。
                // 只在有组合串时改走引擎：没在输入时保持原来「直接上屏这个标点」的行为。
                if (com.yuyan.inputmethod.core.Rime.compositionText.isEmpty()) return false
                val punct = punctKeyCode(value) ?: return false
                metaState = punct.second
                punct.first
            }
        }
        com.yuyan.inputmethod.util.ImeLog.d(
            "[punct] 标点送引擎 label='$value' keyCode=$keyCode meta=$metaState " +
                "comp='${com.yuyan.inputmethod.core.Rime.compositionText}'"
        )
        DecodingInfo.inputAction(
            KeyEvent(0, 0, KeyEvent.ACTION_UP, keyCode, 0, metaState, 0, 0, KeyEvent.FLAG_SOFT_KEYBOARD)
        )
        val engineCommit = Kernel.commitText
        val raw = com.yuyan.inputmethod.RimeEngine.pendingRawCommit
        when {
            // 引擎主动提交：万象 super_tips 的 tips_key 就是 lua 里 env.engine:commit_text(text)，
            // 文本落在 preCommitText（Kernel.commitText）里。这条路径原来没人接 —— 只有点候选的
            // chooseDecodingCandidate 会读它，所以按键被引擎吞掉、组合串也不上屏，
            // 表现为「按逗号什么都不出」（日志里能看到 commit='α' 但屏幕上没有）。
            engineCommit.isNotEmpty() -> {
                commitText(engineCommit)
                // 清 preCommitText，否则下一次按键会把它再上屏一遍
                resetToIdleState()
            }
            raw.isNotEmpty() -> {
                com.yuyan.inputmethod.RimeEngine.pendingRawCommit = ""
                commitText(raw)
            }
            else -> updateCandidate()
        }
        return true
    }

    /**
     * 中文标点 → 送进引擎时用的按键（KEYCODE + 修饰键）。
     *
     * librime 的 Key::repr() 只认 X11 keysym：`,` 的 keysym 是 0x2C，名字才叫 "comma"；
     * 而中文键盘上的「，」字符码是 U+FF0C，直接送字符码的话 repr() 得到 "0xff0c"，
     * 方案里按 key:repr() 判断的 processor 全部匹配不上。
     * 这里改送 KEYCODE，由 KeyCharacterMap 还原成 ASCII 字符，正好是 librime 认的 keysym；
     * 方案的 punctuator 会再把 `,` 映射回 `，`，输出和原来一致。
     */
    private fun punctKeyCode(value: String): Pair<Int, Int>? = when (value) {
        "，" -> KeyEvent.KEYCODE_COMMA to 0
        "。" -> KeyEvent.KEYCODE_PERIOD to 0
        "、" -> KeyEvent.KEYCODE_BACKSLASH to 0
        "；" -> KeyEvent.KEYCODE_SEMICOLON to 0
        "：" -> KeyEvent.KEYCODE_SEMICOLON to KeyEvent.META_SHIFT_ON
        "？" -> KeyEvent.KEYCODE_SLASH to KeyEvent.META_SHIFT_ON
        "！" -> KeyEvent.KEYCODE_1 to KeyEvent.META_SHIFT_ON
        "“", "”" -> KeyEvent.KEYCODE_APOSTROPHE to KeyEvent.META_SHIFT_ON
        "‘", "’" -> KeyEvent.KEYCODE_APOSTROPHE to 0
        "（" -> KeyEvent.KEYCODE_9 to KeyEvent.META_SHIFT_ON
        "）" -> KeyEvent.KEYCODE_0 to KeyEvent.META_SHIFT_ON
        "《" -> KeyEvent.KEYCODE_COMMA to KeyEvent.META_SHIFT_ON
        "》" -> KeyEvent.KEYCODE_PERIOD to KeyEvent.META_SHIFT_ON
        "【" -> KeyEvent.KEYCODE_LEFT_BRACKET to 0
        "】" -> KeyEvent.KEYCODE_RIGHT_BRACKET to 0
        "—" -> KeyEvent.KEYCODE_MINUS to 0
        else -> null
    }

    fun chooseAndUpdate(candId: Int = mSkbCandidatesBarView.getActiveCandNo()) {
        val candidate = DecodingInfo.getCandidate(candId)
        if (candidate?.comment == "📋") {
            commitDecInfoText(candidate.text)
            return
        }
        val choice = DecodingInfo.chooseDecodingCandidate(candId)
        // ★「候选为空」不等于「输入结束」：选了词、但剩下的输入拼不出音节时，Rime 不会
        //   commit，只把选中的词并进 preedit —— 此时候选列表为空、引擎组合还在。
        //   按「候选空 = 结束」直接上屏的话，文字进了编辑框、引擎组合却留着，
        //   下一键又把旧组合带回待编辑区（用户实测 bofhqiqwww 选「播放器」：
        //   直接上屏，再打字待编辑区又冒出「播放器qwww」）。
        val engineComposing = DecodingInfo.composingStrForCommit.isNotEmpty()
        if (DecodingInfo.isAssociate || (DecodingInfo.isCandidatesEmpty && !engineComposing)) {
            KeyboardManager.instance.switchKeyboard()
            (KeyboardManager.instance.currentContainer as? T9TextContainer)?.updateSymbolListView()
            commitDecInfoText(choice)
            // 兜底：上屏后引擎若还留着预编辑（组合），必须清掉 ——
            // 否则下一键会在旧组合后面接着长，待编辑区把已上屏的内容又显示一遍。
            if (com.yuyan.inputmethod.core.Rime.compositionText.isNotEmpty()) resetToIdleState()
            return
        }
        // 仍在组合（可能候选暂空，只剩残余字母）：只刷新界面，不上屏、不复位引擎
        (KeyboardManager.instance.currentContainer as? T9TextContainer)?.updateSymbolListView()
        if (InputModeSwitcher.isEnglish) setComposingText(DecodingInfo.composingStrForCommit)
        updateCandidateBar()
    }

    /**
     * 长按连删：一次 tick 删 [count] 个字符。
     *
     * 不能像原来那样「一个 tick 里连发 N 次 KEYCODE_DEL」：
     * 每次 DEL 前都会 getTextBeforeCursor(1) 记进「恢复队列」，但按键是异步送达的，
     * 同一个 tick 里的 N 次读取读到的都是删除前的同一个字符 —— 队列里全是重复的字，
     * 真正被删掉的其它字一个也没记下。「长按退格 + 左滑恢复」于是错位：
     * 有的字重复、有的字丢失（用户实测：整段《黄焖鸡》恢复成「黄焖鸡鸡…hiccknn rraieed」）。
     *
     * 改法：一个 tick 只读一次（一次读够 count 个字），整段作为【一条】记入恢复队列，
     * 再照旧发 count 次按键删除 —— 删除链路不变，只是记录不再重复/漏记。
     */
    fun deleteByRepeat(count: Int) {
        if (count <= 0) return
        val engineComposing = com.yuyan.inputmethod.core.Rime.compositionText.isNotEmpty()
        if (engineComposing && !DecodingInfo.isAssociate) {
            // 组合里没有「编辑框文本」的概念，逐个退引擎
            repeat(count) { DecodingInfo.deleteAction() }
            updateCandidate()
            return
        }
        val before = service.getTextBeforeCursor(count)
        // 实际删多少就记多少：读到 3 个就只删 3 个，保证「恢复队列」和真实删除量一致
        // （异步通道下 getTextBeforeCursor 可能比 count 短）。
        val n = if (before.isNotEmpty()) before.length else count
        if (before.isNotEmpty()) textBeforeCursors.push(before)
        repeat(n) { sendKeyEvent(KeyEvent.KEYCODE_DEL) }
    }

    private fun updateCandidate() {
        // 真正的按键/引擎刷新开始了：退出 @ 邮箱联想（之后 reset 恢复正常清空）
        if (mEmailDomainsActive) {
            com.yuyan.inputmethod.util.ImeLog.d("[email] updateCandidate 清掉邮箱联想")
        }
        mEmailDomainsActive = false
        DecodingInfo.keepCandidatesOnReset = false
        DecodingInfo.updateDecodingCandidate()
        if (!DecodingInfo.isCandidatesEmpty) {
            (KeyboardManager.instance.currentContainer as? T9TextContainer)?.updateSymbolListView()
        } else if (DecodingInfo.isEngineFinish) {
            // 只在引擎确实没有待上屏输入时才复位。候选暂空但仍在组合（拼音还没攒够）时
            // 复位会经 Kernel.reset → Rime.clearComposition 清掉引擎组合与 preedit，
            // 导致拼音每按一键都归零、永远攒不起来（表现为打不出字）。
            resetToIdleState()
        }
        if (InputModeSwitcher.isEnglish) setComposingText(DecodingInfo.composingStrForCommit)
    }

    fun updateCandidateBar() = mSkbCandidatesBarView.scheduleShowCandidates()

    private fun resetCandidateWindow() {
        DecodingInfo.reset()
        (KeyboardManager.instance.currentContainer as? T9TextContainer)?.updateSymbolListView()
    }

    inner class ChoiceNotifier internal constructor() : CandidateViewListener {
        override fun onClickChoice(choiceId: Int) {
            DevicesUtils.tryPlayKeyDown()
            DevicesUtils.tryVibrate(KeyboardManager.instance.currentContainer)
            if (mEmailDomainsActive) {
                commitEmailDomain(choiceId)
                return
            }
            chooseAndUpdate(choiceId)
        }

        override fun onClickMore(level: Int) {
            if (level == 0) {
                onSettingsMenuClick(SkbMenuMode.CandidatesMore)
            } else {
                KeyboardManager.instance.switchKeyboard()
                (KeyboardManager.instance.currentContainer as? T9TextContainer)?.updateSymbolListView()
            }
        }

        override fun onClickMenu(skbMenuMode: SkbMenuMode) = onSettingsMenuClick(skbMenuMode)

        override fun onClickClearCandidate() {
            resetToIdleState()
            KeyboardManager.instance.switchKeyboard()
        }

        override fun onClickClearClipBoard() {
            DataBaseKT.instance.clipboardDao().deleteAllExceptKeep()
            (KeyboardManager.instance.currentContainer as? ClipBoardContainer)?.showClipBoardView(SkbMenuMode.ClipBoard, resetLock = false)
        }
    }

    /**
     * 打开窗口内编辑器（常用语 / 剪贴板共用同一个 EditPhrasesView，只是数据源不同）。
     * 编辑器是 addRule(ABOVE, mSkbRoot) 加在键盘【上方】的，所以布局一变就要重算触摸区，
     * 否则第一次点编辑器仍落在旧触摸区之外 → 穿透（见 ImeService.unionAddPhrasesRegion）。
     */
    private fun openInWindowEditor(setupContent: () -> Unit) {
        isAddPhrases = true
        KeyboardManager.instance.switchKeyboard(InputModeSwitcher.skbImeLayout)
        initView(context)
        service.updateInputViewShown()
        setupContent()
    }

    /** 剪贴板条目的「编辑」：与常用语走完全相同的窗口内编辑器，只是数据源换成 clipboard 表 */
    fun onClipEditClick(content: String) {
        openInWindowEditor { mAddPhrasesLayout.setClipboardData(content) }
    }

    fun onSettingsMenuClick(skbMenuMode: SkbMenuMode, extra: Phrase? = null) {
        if (skbMenuMode == SkbMenuMode.AddPhrases) {
            openInWindowEditor {
                if (extra != null) {
                    DataBaseKT.instance.phraseDao().deleteByContent(extra.content)
                    mAddPhrasesLayout.setExtraData(extra)
                } else {
                    mAddPhrasesLayout.clearPhrasesContent()
                }
            }
        } else {
            onSettingsMenuClick(this, skbMenuMode)
        }
        mSkbCandidatesBarView.initMenuView()
    }

    fun selectPrefix(position: Int) {
        DevicesUtils.tryPlayKeyDown()
        DevicesUtils.tryVibrate(this)
        DecodingInfo.selectPrefix(position)
        updateCandidate()
    }

    fun showSymbols(symbols: Array<String>) {
        val list = symbols.map { CandidateListItem("📋", it) }.toTypedArray()
        DecodingInfo.cacheCandidates(list, true)
    }

    /**
     * 剪贴板建议：交给候选栏显示成「分词 + 图标 + 内容（小字）+ 关闭」的居中一行，
     * 不再把「分词」当成候选词混在候选列表里（内容一长就要翻到最后才按得到）。
     */
    fun showClipboardSuggestion(content: String) {
        // 分词页面里不显示剪贴板建议行（分词页会盖住候选栏那一条，留着反而碍事）
        if (KeyboardManager.instance.currentContainer is
            com.yuyan.imemodule.keyboard.container.SegmentsContainer) return
        // 先清掉残留候选：否则候选栏一刷新就会把建议行收起来（键盘刚起来时尤其明显）
        DecodingInfo.cacheCandidates(emptyArray(), true)
        mSkbCandidatesBarView.showClipboardSuggestion(content)
    }

    /** 「分词」入口：打开分词页面（照同文，切词结果不在候选区） */
    fun onSegmentRequest() {
        DecodingInfo.segmentClipboardSuggestion(appPrefs.internal.clipboardUpdateContent.getValue())
    }

    /** 分词页面用：把选中的词拼进组合区（选一个变一次），传空串表示清空组合区 */
    fun updateSegmentComposing(text: String) {
        val ic = service.currentInputConnection ?: return
        com.yuyan.inputmethod.util.ImeLog.d("[seg] 组合区更新 len=${text.length} text='${text.take(30)}'")
        // 照同文：整批编辑，并先清掉可能存在的选中 —— 否则 App 会在中途把组合区提交掉
        ic.beginBatchEdit()
        try {
            if (!ic.getSelectedText(0).isNullOrEmpty()) {
                ic.deleteSurroundingText(1, 0)
            }
            // 关键：必须调 setComposingText —— 传空串就等于把组合区里的字删掉。
            // 只调 finishComposingText 是把字「提交」掉（留在屏幕上），
            // 于是取消选择时前面的字撤不掉、再选又接在后面越积越多。
            ic.setComposingText(text, 1)
            if (text.isEmpty()) {
                ic.finishComposingText()
            }
        } finally {
            ic.endBatchEdit()
        }
    }

    /**
     * 分词页面用：收尾上屏 —— 把组合区的字提交掉（不能走 updateSegmentComposing("")，
     * 那是把字删掉，用户选好的词就丢了）。
     */
    fun commitSegmentComposing() {
        service.currentInputConnection?.finishComposingText()
    }

    /** 分词页面用：进去时把候选栏的剪贴板建议行收起来 */
    fun hideClipboardSuggestionBar() {
        mSkbCandidatesBarView.hideClipboardSuggestion()
    }

    fun requestHideSelf() {
        service.requestHideSelf(0)
        // 收起后立刻重算 insets，把触摸区让出去。
        // 否则收起的输入法窗口仍占着触摸区，系统边缘返回手势会被吃掉。
        service.updateInputViewShown()
    }

    private fun sendKeyEvent(keyCode: Int) {
        if (isAddPhrases) {
            mAddPhrasesLayout.sendKeyEvent(keyCode)
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                // 先取数据源：剪贴板条目保存后回剪贴板列表，常用语回常用语列表
                val wasClipboard = mAddPhrasesLayout.isClipboardMode
                isAddPhrases = false
                initView(context)
                service.updateInputViewShown()   // 编辑器已移除，触摸区要跟着收回来
                onSettingsMenuClick(if (wasClipboard) SkbMenuMode.ClipBoard else SkbMenuMode.Phrases)
            }
        } else {
            when (keyCode) {
                KeyEvent.KEYCODE_ENTER -> service.sendEnterKeyEvent()
                in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    service.sendCombinationKeyEvents(keyCode, shift = hasSelection)
                    if (hasSelectionAll) hasSelectionAll = false
                }
                else -> service.sendCombinationKeyEvents(keyCode)
            }
        }
    }

    private fun setComposingText(text: CharSequence) {
        if (!isAddPhrases) service.setComposingText(text)
    }

    private fun commitText(text: String) {
        if (isAddPhrases) mAddPhrasesLayout.commitText(text)
        else service.commitText(StringUtils.converted2FlowerTypeface(text))
        if (text == "@" || mEmailDomainsActive) {
            com.yuyan.inputmethod.util.ImeLog.d("[email] commitText '$text'")
        }
        // 刚输入 @ → 弹邮箱域名联想；其它文本提交则退出联想
        if (!isAddPhrases && text == "@") showEmailCandidates()
        else if (mEmailDomainsActive) {
            mEmailDomainsActive = false
            DecodingInfo.keepCandidatesOnReset = false
            DecodingInfo.reset()
        }
    }

    /** 输入 @ 之后在候选区列出常用邮箱域名 */
    private fun showEmailCandidates() {
        mEmailDomainsActive = true
        DecodingInfo.keepCandidatesOnReset = true
        com.yuyan.inputmethod.util.ImeLog.d("[email] show domains=${EMAIL_DOMAINS.size}")
        // associate=true：空格/回车按「透传文本」处理，不会误把第一个域名当候选上屏
        DecodingInfo.cacheCandidates(
            EMAIL_DOMAINS.map { CandidateListItem("", it) }.toTypedArray(),
            associate = true
        )
        updateCandidateBar()
    }

    /** 选中邮箱候选：只补全域名（空格、换行等由用户继续输入） */
    private fun commitEmailDomain(candId: Int) {
        val domain = DecodingInfo.getCandidate(candId)?.text
        mEmailDomainsActive = false
        DecodingInfo.keepCandidatesOnReset = false
        if (!domain.isNullOrEmpty()) service.commitText(domain)
        DecodingInfo.reset()
        updateCandidateBar()
    }

    /** 任何按键/光标操作前调用：退出 @ 邮箱联想，避免它挂在候选区 */
    private fun cancelEmailSuggestion() {
        if (!mEmailDomainsActive) return
        mEmailDomainsActive = false
        DecodingInfo.keepCandidatesOnReset = false
        // 谁把它清掉的（栈顶 3 层）：排查「@ 联想一松手就消失」时靠这行定位
        val caller = Throwable().stackTrace.drop(1).take(3)
            .joinToString(" <- ") { "${it.methodName}@${it.fileName}:${it.lineNumber}" }
        com.yuyan.inputmethod.util.ImeLog.d("[email] cancel caller=$caller")
        DecodingInfo.reset()
    }

    private fun commitPairSymbol(text: String) {
        if (isAddPhrases) {
            mAddPhrasesLayout.commitText(text)
        } else {
            if (appPrefs.input.symbolPairInput.getValue()) {
                service.commitText(text + SymbolPreset[text]!!)
                postDelayed(300) { service.sendCombinationKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT) }
            } else {
                service.commitText(text)
            }
        }
    }

    private fun commitTextEditMenu(id: Int?) {
        id?.let { service.commitTextEditMenu(it) }
    }

    fun performEditorAction(editorAction: Int) = service.performEditorAction(editorAction)

    private fun commitDecInfoText(resultText: String?) {
        resultText ?: return
        if (isAddPhrases) {
            mAddPhrasesLayout.commitText(resultText)
        } else {
            service.commitText(StringUtils.converted2FlowerTypeface(resultText))
            if (InputModeSwitcher.isEnglish){
                service.finishComposingText()
                if(appPrefs.input.abcSpaceAuto.getValue()) service.commitText(" ")
                resetToIdleState()
            }
        }
    }

    private fun initNavbarBackground(service: ImeService) {
        service.window.window?.also { win ->
            WindowCompat.setDecorFitsSystemWindows(win, false)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                @Suppress("DEPRECATION")
                win.navigationBarColor = Color.TRANSPARENT
            } else {
                win.insetsController?.apply {
                    hide(WindowInsets.Type.navigationBars())
                    systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) win.isNavigationBarContrastEnforced = false
        }

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val env = EnvironmentSingleton.instance
            env.systemNavbarWindowsBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            // 高度统一走 refreshBottomHolderHeight()（唯一入口）。这里原来自己写了一份条件、
            // 且漏了横屏判断：横屏非悬浮时双击选字 → 文本选择 → IME 窗口重布局 → 本回调触发，
            // 占位条就从 40 变成 182（= heightForFullDisplayBar 142 + navBottom 40，
            // 而横屏根本没有全屏键盘条），键盘根高度凭空多 142px 且一直留着，
            // 直到重开键盘/去「键盘高度」里重置（那两条路都会走 initView）才恢复。
            refreshBottomHolderHeight()
            insets
        }
    }

    /**
     * 底部占位条 mLlKeyboardBottomHolder 的高度 —— 唯一入口。
     *
     * 这个高度直接加在键盘根高度上（根 = 按键容器 + 占位条），所以条件必须只有一份：
     * 之前 initView 与 windowInsets 监听各写一份，insets 那份漏了横屏判断，结果横屏非悬浮时
     * 双击选字 → 文本选择 → IME 窗口重布局 → insets 回调，占位条从 40 跳到 182
     * （= heightForFullDisplayBar 142 + navBottom 40，而横屏根本没建全屏键盘条），
     * 键盘凭空高 142px 且一直留着，只有重开键盘 / 去「键盘高度」里重置才恢复。
     */
    private fun refreshBottomHolderHeight() {
        val env = EnvironmentSingleton.instance
        mLlKeyboardBottomHolder.minimumHeight = when {
            // 悬浮模式：占位条里放「移动键盘」的拖拽条（initView 悬浮分支给同一个值）
            env.keyboardModeFloat -> env.heightForKeyboardMove
            // 非悬浮 + 全面屏键盘优化：只有【竖屏】才真的建了 FullDisplayKeyboardBar
            appPrefs.internal.fullDisplayKeyboardEnable.getValue() && !env.isLandscape ->
                env.heightForFullDisplayBar + env.systemNavbarWindowsBottom
            else -> env.systemNavbarWindowsBottom
        }
    }

    /**
     * 分词页会把工具栏挂到候选栏那一行上。回到普通输入时恢复候选栏 ——
     * 从分享/别的 App 回来时 onStartInputView 不一定被调到，所以 onWindowShown 也要兜一次。
     */
    private fun restoreCandidatesBarIfNeeded() {
        if (KeyboardManager.instance.currentContainer is
            com.yuyan.imemodule.keyboard.container.SegmentsContainer) return
        if (mSkbCandidatesBarView.visibility != View.VISIBLE) {
            mSkbCandidatesBarView.visibility = View.VISIBLE
        }
        mSkbCandidatesBarView.setCustomRow(null)
        updateCandidateBar()
    }

    /** 分词页里点过「复制」后置 true：下一次唤出键盘不要弹复制建议行。
     *  那次复制的内容就是用户刚在分词页处理过的，再弹一行建议会把菜单栏顶掉 ——
     *  用户实测「分词页分享/离开后回来，第一次唤出只剩建议行，要收起再呼出才正常」。
     *  一次性消费。 */
    var suppressClipboardSuggestionOnce = false

    fun onStartInputView(editorInfo: EditorInfo, restarting: Boolean) {
        InputModeSwitcher.requestInputWithSkb(editorInfo)
        restoreCandidatesBarIfNeeded()
        if (!restarting) {
            resetToIdleState()
            val clipboard = appPrefs.clipboard
            // 分词页里点过「复制」→ 这一次不弹建议行（见 suppressClipboardSuggestionOnce 注释）。
            // 同时把时间戳归零，避免它留到下一次唤出又冒出来。
            if (suppressClipboardSuggestionOnce) {
                suppressClipboardSuggestionOnce = false
                appPrefs.internal.clipboardUpdateTime.setValue(0L)
            } else if (clipboard.clipboardSuggestion.getValue()) {
                val internal = appPrefs.internal
                val lastTime = internal.clipboardUpdateTime.getValue()
                if (System.currentTimeMillis() - lastTime <= clipboardItemTimeout * 1000) {
                    val content = internal.clipboardUpdateContent.getValue()
                    if (content.isNotBlank()) {
                        showClipboardSuggestion(content)
                        internal.clipboardUpdateTime.setValue(0L)
                    }
                }
            }
        }
    }

    fun onWindowShown() {
        chinesePrediction = appPrefs.input.chinesePrediction.getValue()
        restoreCandidatesBarIfNeeded()
    }

    fun onWindowHidden() {
        if (isAddPhrases) {
            isAddPhrases = false
            mAddPhrasesLayout.addPhrasesHandle()
            initView(context)
        }
        KeyboardManager.instance.switchKeyboard()
        resetToIdleState()
    }

    private var selStart = 0
    private var selEnd = 0
    private var oldCandidatesEnd = 0

    fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesEnd: Int) {
        selStart = newSelStart
        selEnd = newSelEnd
        // @ 邮箱联想只看「光标前最后一个字符」，不看是谁打的 @：
        // 主键盘上滑、九键/笔画侧栏符号、数字盘、符号页、物理键盘都会走到这里，
        // 之前只挂在 commitText("@") 上，所以九键/笔画触发不了。
        val beforeChar = service.getTextBeforeCursor(1)
        if (beforeChar == "@") {
            if (!mEmailDomainsActive) showEmailCandidates()
            return // 别让联想词 / 计算器符号把候选抢走
        }
        if (mEmailDomainsActive) cancelEmailSuggestion()
        if (InputModeSwitcher.isEnglish ) {
            if (oldCandidatesEnd == candidatesEnd) {
                service.finishComposingText()
                resetToIdleState()
            }
            oldCandidatesEnd = candidatesEnd
            return
        }
        if (oldSelStart == newSelStart) return
        when {
            InputModeSwitcher.isNumberSkb -> {
                val textBeforeCursor = service.getTextBeforeCursor(500)
                if (textBeforeCursor.isBlank()) resetCandidateWindow()
                else CustomEngine.parseExpressionAtEnd(textBeforeCursor).let { CustomEngine.expressionCalculator(textBeforeCursor, it).let(::showSymbols) }
            }
            chinesePrediction && InputModeSwitcher.isChinese
                    && KeyboardManager.instance.currentContainer !is com.yuyan.imemodule.keyboard.container.SettingsContainer -> {
                val textBeforeCursor = service.getTextBeforeCursor(10)
                if (textBeforeCursor.isBlank()) resetCandidateWindow()
                else {
                    DecodingInfo.getAssociateWord(textBeforeCursor)
                    updateCandidate()
                }
            }
            else -> resetCandidateWindow()
        }
    }
}