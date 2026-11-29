package com.yuyan.imemodule.keyboard.container

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.RelativeLayout
import androidx.constraintlayout.widget.ConstraintLayout
import com.yuyan.imemodule.R
import com.yuyan.imemodule.data.theme.Theme
import com.yuyan.imemodule.prefs.AppPrefs
import com.yuyan.imemodule.singleton.EnvironmentSingleton
import com.yuyan.imemodule.utils.KeyboardLoaderUtil
import com.yuyan.imemodule.keyboard.InputView
import com.yuyan.imemodule.keyboard.KeyboardManager
import com.yuyan.imemodule.view.preference.ManagedPreference
import splitties.dimensions.dp
import splitties.views.bottomPadding
import splitties.views.rightPadding
import kotlin.math.abs
import kotlin.math.absoluteValue

/**
 * 软键盘View集装箱
 * 所有软键盘（输入、符号、设置等）父容器View。
 */
@SuppressLint("ViewConstructor")
open class BaseContainer(@JvmField var mContext: Context, @JvmField protected var inputView: InputView) : ConstraintLayout(mContext) {
    private lateinit var mRightPaddingKey: ManagedPreference.PInt
    private lateinit var mBottomPaddingKey: ManagedPreference.PInt

    /** 「调整键盘高度」的影子覆盖层（含上/下两个把手 + 重置/确定）。
     *  拖动改高度时要把「它」的高度设成 skbHeight，让把手贴住键盘上下缘。
     *  注意：不能写成 `rootView.setLayoutParams(...)` —— 那会被 Kotlin 解析成
     *  View.getRootView() 的合成属性，改到整个输入视图上去（症状：改高度时
     *  上界被钉住不动、下界跟着手指走）。 */
    private var mHeightShadowView: View? = null

    /**
     * 主题（含系统深浅色切换）变化时刷新本容器内的视图。
     *
     * 基类默认空实现；带按键的容器（InputBaseContainer）覆盖它，把新主题传给 TextKeyboard。
     * 容器是按类型缓存的（KeyboardManager.keyboards），切走时只置 GONE 不重建 ——
     * 它们不会自己跟着主题变，所以必须由外部显式刷新一次。
     * 这正是「系统切深浅色后，切到英文键盘还是上一个模式的颜色」的根因。
     */
    open fun updateTheme(theme: Theme) {}

    /**
     * 更新软键盘布局
     */
    open fun updateSkbLayout(){
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val measuredWidth = EnvironmentSingleton.instance.skbWidth
        val measuredHeight = EnvironmentSingleton.instance.skbHeight
        val widthMeasure = MeasureSpec.makeMeasureSpec(measuredWidth, MeasureSpec.EXACTLY)
        val heightMeasure = MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY)
        super.onMeasure(widthMeasure, heightMeasure)
    }

    /**
     * 设置键盘高度
     */
    @SuppressLint("ClickableViewAccessibility")
    fun setKeyboardHeight() {
        // 幂等：本容器会被 KeyboardManager 按类型缓存复用（switchKeyboard 命中缓存直接复用同一实例），
        // 重复进入「调整键盘高度」时若不清掉上一层的影子覆盖层，就会一层层叠加
        // （症状：拖动时多个把手叠在一起、点确定只移除最上面那层）。
        mHeightShadowView?.let { removeView(it) }
        val rootView = LayoutInflater.from(context).inflate(R.layout.layout_ime_keyboard_height_shadow, this, false)
        this.addView(rootView)
        mHeightShadowView = rootView
        // 覆盖层四边对齐铺满整个按键容器：上/下两个把手才会稳定贴住键盘上下缘。
        // （之前拖拽时按 skbHeight 设高度，但容器实测高度是 skbHeight+候选区，
        //   例：容器 971 而 skbHeight 768 —— 两者不一致时下面的把手会跑到键盘外，
        //   用户实测「用上面的键调过、点重置后下面的键就消失了」。）
        rootView.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
            topToTop = LayoutParams.PARENT_ID
            bottomToBottom = LayoutParams.PARENT_ID
            startToStart = LayoutParams.PARENT_ID
            endToEnd = LayoutParams.PARENT_ID
        }
        rootView.findViewById<View>(R.id.ll_keyboard_height_reset).setOnClickListener { _: View? ->
            // 悬浮尺寸比例也要回默认，否则「重置」只还原高度、键盘还是上次拖出来的宽度
            EnvironmentSingleton.instance.floatKbSizeRatio = EnvironmentSingleton.FLOAT_KB_SIZE_RATIO_DEFAULT
            EnvironmentSingleton.instance.keyBoardHeightRatio = 0.3f
            EnvironmentSingleton.instance.initData()
            // 位移必须一并归零：重置只管高度比的话，「拖过下面的把手再点重置」
            // 键盘仍停在被抬高的位置（日志实测 rootPadB 停在 176 不归零、看起来无反应）。
            inputView.bottomPadding = 0
            inputView.rightPadding = 0
            inputView.mSkbRoot.bottomPadding = 0
            inputView.mSkbRoot.rightPadding = 0
            mBottomPaddingKey.setValue(0)
            mRightPaddingKey.setValue(0)
            com.yuyan.inputmethod.util.ImeLog.d("[kh] 重置：高度比→0.3 位移→0（含存储值）")
            KeyboardLoaderUtil.instance.clearKeyboardMap()
            KeyboardManager.instance.clearKeyboard()
            updateSkbLayout()
            // 包裹层高度也要按重置后的 skbHeight 重算 —— 漏了这一步时：
            // 重置把 skbHeight 改回 640，但包裹层还停在调整后的值，根总高不变，
            // 表现为「点重置后键盘下界被往上抬」（用户实测），
            // 要点一下上把手（那条路径有刷新）才会突然跳回正确位置。
            // 高度变了：包裹层 + 窗口高度 + App insets 一起跟着走（非悬浮时输入框要贴着键盘顶边上移）
            inputView.onKeyboardHeightChanged()
            // 重置等同「确定」：也要把影子覆盖层摘掉并清引用，否则点重置后覆盖层仍挂在容器里，
            // 再进「调整键盘高度」又会叠一层（幂等失效）。
            hideFloatScaleGhost()
            hideFloatScaleHandles()
            removeView(rootView)
            mHeightShadowView = null
        }
        rootView.findViewById<View>(R.id.ll_keyboard_height_sure).setOnClickListener {
            hideFloatScaleGhost()
            hideFloatScaleHandles()
            removeView(rootView)
            mHeightShadowView = null
        }
        rootView.findViewById<View>(R.id.iv_keyboard_height_Top).setOnTouchListener { v12: View, event -> onModifyKeyboardHeightEvent(v12, event) }
        if(EnvironmentSingleton.instance.keyboardModeFloat){
            mBottomPaddingKey = if(EnvironmentSingleton.instance.isLandscape) AppPrefs.getInstance().internal.keyboardBottomPaddingLandscapeFloat
            else AppPrefs.getInstance().internal.keyboardBottomPaddingFloat
            mRightPaddingKey = if(EnvironmentSingleton.instance.isLandscape) AppPrefs.getInstance().internal.keyboardRightPaddingLandscapeFloat
            else AppPrefs.getInstance().internal.keyboardRightPaddingFloat
        } else {
            mBottomPaddingKey = AppPrefs.getInstance().internal.keyboardBottomPadding
            mRightPaddingKey = AppPrefs.getInstance().internal.keyboardRightPadding
        }
        rootView.findViewById<View>(R.id.iv_keyboard_move).setOnTouchListener { _, event -> onMoveKeyboardEvent(event) }

        // 悬浮键盘尺寸：左下/右下角等比缩放把手。非悬浮模式键盘宽度是定死的（居中 0.7 屏），
        // 改宽没有意义，直接不挂把手，避免多出一条无效的交互路径。
        if (inputView.isFloatLayout) showFloatScaleHandles()
    }

    private val lastY = floatArrayOf(0f)
    var isHandling = false
    private fun onModifyKeyboardHeightEvent(v12: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastY[0] = event.y
                // 无条件埋点：确认「上面那个把手」到底有没有收到触摸
                com.yuyan.inputmethod.util.ImeLog.d(
                    "[kh] 上把手 DOWN y=${event.y} rawY=${event.rawY}" +
                        " vH=${v12.height} vTop=${v12.top} shadowH=${mHeightShadowView?.height}" +
                        " shadowVis=${mHeightShadowView?.visibility}"
                )
            }
            MotionEvent.ACTION_MOVE -> {
                val y = event.y
                if (!isHandling && abs((y - lastY[0]).toDouble()) > dp(10)) {
                    isHandling = true
                    var rat = EnvironmentSingleton.instance.keyBoardHeightRatio
                    if (y < lastY[0]) { // 手指向上移动
                        rat += 0.01f
                    } else { // 向下移动
                        rat -= 0.01f
                    }
                    lastY[0] = y
                    EnvironmentSingleton.instance.keyBoardHeightRatio = rat
                    EnvironmentSingleton.instance.initData()
                    KeyboardLoaderUtil.instance.clearKeyboardMap()
                    KeyboardManager.instance.clearKeyboard()
                    updateSkbLayout()
                    // 包裹层高度必须跟着 skbHeight 一起更新，否则键盘根总高不变：
                    // 表现为上界钉住不动、只有按键区下沿跟着变
                    //（用户实测「拖上面的把手时是键盘下界在变」）。
                    // 同上：拖动高度时窗口/insets 必须同步，否则输入框不随实际高度移动
                    inputView.onKeyboardHeightChanged()
                    // 覆盖层已在 setKeyboardHeight() 里铺满容器（四边对齐），
                    // 这里不再按 skbHeight 重设高度 —— 容器实测高度是 skbHeight+候选区，
                    // 按 skbHeight 设会让下面的把手跑到键盘外（「重置后下面的键消失」）。
                    com.yuyan.inputmethod.util.ImeLog.d(
                        "[kh] 拖高度 rat=$rat skbH=${EnvironmentSingleton.instance.skbHeight}" +
                            " shadowH=${mHeightShadowView?.height} shadowVis=${mHeightShadowView?.visibility}"
                    )
                    isHandling = false
                }
            }
            MotionEvent.ACTION_UP -> v12.performClick()
        }
        return true
    }

    private var initialTouchX = 0f
    private var initialTouchY = 0f
    private var rightPaddingValue = 0  // 右侧边距
    private var bottomPaddingValue = 0  // 底部边距
    private var mSkbRootHeight = 0  // 键盘高度
    private var mSkbRootWidth = 0  // 键盘宽度
    private fun onMoveKeyboardEvent(event: MotionEvent?): Boolean {
        when (event?.action) {
            MotionEvent.ACTION_DOWN -> {
                bottomPaddingValue = mBottomPaddingKey.getValue()
                rightPaddingValue = mRightPaddingKey.getValue()
                initialTouchX = event.rawX
                initialTouchY = event.rawY
                mSkbRootHeight = inputView.mSkbRoot.height
                mSkbRootWidth = inputView.mSkbRoot.width
                com.yuyan.inputmethod.util.ImeLog.d(
                    "[kh] 下把手 DOWN rawY=${event.rawY} float=${EnvironmentSingleton.instance.keyboardModeFloat}" +
                        " storedPad=$bottomPaddingValue rootH=$mSkbRootHeight"
                )
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx: Float = event.rawX - initialTouchX
                val dy: Float = event.rawY - initialTouchY
                if(dx.absoluteValue > 10) {
                    rightPaddingValue -= dx.toInt()
                    rightPaddingValue = if(rightPaddingValue < 0) 0
                    else if(rightPaddingValue > inputView.width - mSkbRootWidth) {
                        inputView.width - mSkbRootWidth
                    } else rightPaddingValue
                    initialTouchX = event.rawX
                    if(EnvironmentSingleton.instance.keyboardModeFloat) {
                        inputView.rightPadding = rightPaddingValue
                    } else {
                        inputView.mSkbRoot.rightPadding = rightPaddingValue
                    }
                }
                if(dy.absoluteValue > 10 ) {
                    bottomPaddingValue -= dy.toInt()
                    bottomPaddingValue = if(bottomPaddingValue < 0) 0
                    else if(bottomPaddingValue > inputView.height - mSkbRootHeight) {
                        inputView.height - mSkbRootHeight
                    } else bottomPaddingValue
                    initialTouchY = event.rawY
                    if(EnvironmentSingleton.instance.keyboardModeFloat) {
                        inputView.bottomPadding = bottomPaddingValue
                    } else {
                        inputView.mSkbRoot.bottomPadding = bottomPaddingValue
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mRightPaddingKey.setValue(rightPaddingValue)
                mBottomPaddingKey.setValue(bottomPaddingValue)
                com.yuyan.inputmethod.util.ImeLog.d(
                    "[kh] 拖位移结束 float=${EnvironmentSingleton.instance.keyboardModeFloat}" +
                        " pad=$bottomPaddingValue right=$rightPaddingValue" +
                        " ivPad=${inputView.paddingBottom} rootPadB=${inputView.mSkbRoot.paddingBottom}" +
                        " ivH=${inputView.height} rootH=${inputView.mSkbRoot.height}"
                )
            }
        }
        return false
    }

    // ── 悬浮键盘等比缩放（左下/右下角标） ────────────────────────────────────
    // 拖动全程只画虚线目标框、绝不动布局：键位矩形是建布局时按 skbWidth/skbHeight 算死的，
    // 中途改尺寸会「内容按旧尺寸画、新尺寸裁」；改窗口/measure 那套更会把 IME 测量链
    // 量成 0 高（见交接文档 03）。松手才落 pref + 走一次几何重建。

    private var mScaleHandleLeft: View? = null
    private var mScaleHandleRight: View? = null
    private var scaleAnchorX = 0f      // 固定角（输入视图坐标）
    private var scaleAnchorY = 0f
    private var scaleDownRawX = 0f
    private var scaleDownRawY = 0f
    private var scaleStartW = 0
    private var scaleSkbH = 0          // 起点按键区高度（不含候选区、移动条）
    private var scaleFixedH = 0        // 候选区 + 移动条：不随缩放变
    private var scaleStartRatio = 1f
    private var scaleTargetRatio = 1f
    private var scaleTargetX = 0
    private var scaleTargetY = 0
    private var scaleFromLeft = true
    private var scaleDragging = false
    private var scaleLastLogMs = 0L

    /** 面板打开时在键盘左右下角挂两个缩放把手（沿用旧版样式：36dp 圆底 + 斜向双箭头，半透明）。 */
    private fun showFloatScaleHandles() {
        hideFloatScaleHandles()
        mScaleHandleLeft = makeScaleHandle(true).also { inputView.addView(it) }
        mScaleHandleRight = makeScaleHandle(false).also { inputView.addView(it) }
    }

    private fun makeScaleHandle(left: Boolean): View = ImageView(mContext).apply {
        setImageResource(R.drawable.ic_float_scale)
        setBackgroundResource(R.drawable.float_scale_handle_bg)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        alpha = 0.7f
        setPadding(dp(8), dp(8), dp(8), dp(8))
        layoutParams = RelativeLayout.LayoutParams(dp(36), dp(36)).apply {
            addRule(RelativeLayout.ALIGN_BOTTOM, inputView.mSkbRoot.id)
            if (left) {
                addRule(RelativeLayout.ALIGN_LEFT, inputView.mSkbRoot.id)
                leftMargin = dp(2)
            } else {
                addRule(RelativeLayout.ALIGN_RIGHT, inputView.mSkbRoot.id)
                rightMargin = dp(2)
            }
            bottomMargin = dp(2)
        }
        setOnTouchListener { v, e -> onFloatScaleEvent(v, left, e) }
    }

    private fun hideFloatScaleHandles() {
        inputView.setFloatScaleHandle(null)
        listOfNotNull(mScaleHandleLeft, mScaleHandleRight).forEach {
            (it.parent as? ViewGroup)?.removeView(it)
        }
        mScaleHandleLeft = null
        mScaleHandleRight = null
    }

    private fun onFloatScaleEvent(v: View, fromLeft: Boolean, event: MotionEvent): Boolean {
        val root = inputView.mSkbRoot
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!inputView.isFloatLayout || root.width <= 0 || root.height <= 0) return false
                val env = EnvironmentSingleton.instance
                scaleFromLeft = fromLeft
                scaleDownRawX = event.rawX
                scaleDownRawY = event.rawY
                scaleStartW = root.width
                scaleSkbH = env.skbHeight.coerceAtLeast(1)
                // 除按键区以外的高度（候选区 + 底部移动条）：不随缩放变
                scaleFixedH = (root.height - scaleSkbH).coerceAtLeast(0)
                scaleStartRatio = env.floatKbSizeRatio
                scaleTargetRatio = scaleStartRatio
                // 固定角：左下把手固定右上角，右下把手固定左上角
                scaleAnchorX = if (fromLeft) (root.left + root.width).toFloat() else root.left.toFloat()
                scaleAnchorY = root.top.toFloat()
                scaleTargetX = root.left
                scaleTargetY = root.top
                // 预览框等第一次 MOVE 再显示：只是点一下把手不该闪一个虚线框
                scaleDragging = true
                // 真实把手改成自绘（它在键盘角上，跟随到键盘外会被父容器裁掉）
                v.alpha = 0f
                inputView.setFloatScaleHandle(Rect(v.left, v.top, v.right, v.bottom))
                com.yuyan.inputmethod.util.ImeLog.d(
                    "[scale] DOWN left=$fromLeft root=(${root.left},${root.top},${root.right},${root.bottom})" +
                        " size=${root.width}x${root.height} view=${inputView.width}x${inputView.height}" +
                        " rootView=${inputView.rootView.width}x${inputView.rootView.height}" +
                        " skb=${scaleStartW}x$scaleSkbH fixed=$scaleFixedH" +
                        " anchor=(${scaleAnchorX},${scaleAnchorY}) ratio=$scaleStartRatio" +
                        " down=(${event.rawX},${event.rawY})"
                )
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDragging) return false
                // 用「相对按下点的位移」算比例，不用绝对坐标：把手在键盘角内侧，
                // 用绝对坐标会在按下那一刻就算出 <1 的比例，键盘立刻缩水（用户实测）。
                val dx = event.rawX - scaleDownRawX
                val dy = event.rawY - scaleDownRawY
                val vx = if (fromLeft) -scaleStartW.toFloat() else scaleStartW.toFloat()
                val vy = scaleSkbH.toFloat()
                var s = 1f + (dx * vx + dy * vy) / (vx * vx + vy * vy)
                val viewW = inputView.width.coerceAtLeast(1)
                val viewH = inputView.height.coerceAtLeast(1)
                // 上限只受「比例上限 / 铺满屏幕」约束，不再按固定角的剩余空间卡死
                var maxS = EnvironmentSingleton.FLOAT_KB_SIZE_RATIO_MAX / scaleStartRatio
                maxS = minOf(maxS, viewW / scaleStartW.toFloat())
                maxS = minOf(maxS, (viewH - scaleFixedH) / scaleSkbH.toFloat())
                val minS = EnvironmentSingleton.FLOAT_KB_SIZE_RATIO_MIN / scaleStartRatio
                s = s.coerceIn(minOf(minS, maxS), maxS)
                scaleTargetRatio = (scaleStartRatio * s).coerceIn(
                    EnvironmentSingleton.FLOAT_KB_SIZE_RATIO_MIN,
                    EnvironmentSingleton.FLOAT_KB_SIZE_RATIO_MAX
                )
                val w = (scaleStartW * s).toInt()
                val h = scaleFixedH + (scaleSkbH * s).toInt()
                var x = if (fromLeft) scaleAnchorX - w else scaleAnchorX
                var y = scaleAnchorY
                // 顶到屏幕边就整体平移：不被「固定角」卡住，能一路放大到铺满
                if (x < 0f) x = 0f
                if (y < 0f) y = 0f
                if (x + w > viewW.toFloat()) x = (viewW - w).toFloat()
                if (y + h > viewH.toFloat()) y = (viewH - h).toFloat()
                scaleTargetX = x.toInt()
                scaleTargetY = y.toInt()
                showFloatScaleGhost(scaleTargetX, scaleTargetY, w, h)
                // 把手跟着被拖的角走：拖动时真实把手隐藏，改由 InputView 自绘（不受裁剪影响）
                val handleW = v.width
                val handleH = v.height
                val targetLeft = (if (fromLeft) x + dp(2) else x + w - dp(2) - handleW).toInt()
                val targetTop = (y + h - dp(2) - handleH).toInt()
                inputView.setFloatScaleHandle(
                    Rect(targetLeft, targetTop, targetLeft + handleW, targetTop + handleH)
                )
                // 埋点：虚线框四边 + 限位来源（每 150ms 一条，避免主线程频繁写文件）
                val now = SystemClock.uptimeMillis()
                if (now - scaleLastLogMs > 150) {
                    scaleLastLogMs = now
                    com.yuyan.inputmethod.util.ImeLog.d(
                        "[scale] move left=$fromLeft dx=${dx.toInt()} dy=${dy.toInt()} s=$s" +
                            " ghost=(${scaleTargetX},${scaleTargetY},${scaleTargetX + w},${scaleTargetY + h})" +
                            " wh=${w}x$h view=${viewW}x$viewH maxS=$maxS ratio=$scaleTargetRatio"
                    )
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!scaleDragging) return false
                scaleDragging = false
                // 复位自绘把手，真实把手恢复显示（重建后会按新的键盘角重新对齐）
                v.alpha = 0.7f
                inputView.setFloatScaleHandle(null)
                hideFloatScaleGhost()
                com.yuyan.inputmethod.util.ImeLog.d(
                    "[scale] UP left=$fromLeft start=$scaleStartRatio target=$scaleTargetRatio" +
                        " ghost=(${scaleTargetX},${scaleTargetY}) apply=${abs(scaleTargetRatio - scaleStartRatio) > 0.005f}"
                )
                if (abs(scaleTargetRatio - scaleStartRatio) > 0.005f) applyFloatScale()
                return true
            }
        }
        return false
    }

    private fun showFloatScaleGhost(x: Int, y: Int, w: Int, h: Int) {
        // 直接在 InputView 的 dispatchDraw 里画：那是「子 View 之后」的绘制，不受
        // clipToPadding/clipChildren 影响，框才能画出键盘的右/下边界。
        inputView.floatScalePreview = Rect(x, y, x + w, y + h)
    }

    private fun hideFloatScaleGhost() {
        inputView.floatScalePreview = null
    }

    /**
     * 落库并按新尺寸重建一次几何。
     *
     * 只用「改 env 几何 + rebuild」这条已在真机验证过的路径（调整键盘高度的面板走的就是它）：
     * 不碰 onConfigureWindow / 视图 layoutParams / onMeasure / insets 语义。
     */
    private fun applyFloatScale() {
        val env = EnvironmentSingleton.instance
        val ratio = scaleTargetRatio
        env.floatKbSizeRatio = ratio            // setter 内已夹到合法区间
        env.initData()
        KeyboardLoaderUtil.instance.clearKeyboardMap()
        KeyboardManager.instance.clearKeyboard()
        updateSkbLayout()
        // 尺寸和位置一起改：用松手时预览框的位置反推 padding，
        // 不用 env 现算的目标角（预览框可能已经贴边平移过）。
        val newRootW = env.skbWidth
        val newRootH = scaleFixedH + env.skbHeight
        val viewW = if (inputView.width > 0) inputView.width else env.mScreenWidth
        val viewH = if (inputView.height > 0) inputView.height else env.mScreenHeight
        val padR = (viewW - (scaleTargetX + newRootW)).coerceAtLeast(0)
        val padB = (viewH - (scaleTargetY + newRootH)).coerceAtLeast(0)
        inputView.rightPadding = padR
        inputView.bottomPadding = padB
        mRightPaddingKey.setValue(padR)
        mBottomPaddingKey.setValue(padB)
        inputView.onKeyboardHeightChanged()
        com.yuyan.inputmethod.util.ImeLog.d(
            "[scale] 应用 ratio=$ratio root=${newRootW}x$newRootH padR=$padR padB=$padB" +
                " target=(${scaleTargetX},${scaleTargetY}) fromLeft=$scaleFromLeft view=${viewW}x$viewH"
        )
    }

    override fun onDetachedFromWindow() {
        // 预览框和把手都挂在 InputView 上，容器被换掉时要主动摘掉，否则会残留在屏幕上
        hideFloatScaleGhost()
        hideFloatScaleHandles()
        super.onDetachedFromWindow()
    }
}
