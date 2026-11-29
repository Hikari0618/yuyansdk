package com.yuyan.imemodule.singleton

import android.content.Context
import com.yuyan.imemodule.application.Launcher
import com.yuyan.imemodule.data.theme.ThemeManager.prefs
import com.yuyan.imemodule.prefs.AppPrefs
import com.yuyan.imemodule.utils.DevicesUtils
import kotlin.math.max
import kotlin.math.min

/**
 * Global environment configurations for showing soft keyboard and candidate
 * view. All original dimension values are defined in float, and the real size
 * is calculated from the float values of and screen size. In this way, this
 * input method can work even when screen size is changed.
 * 该类保存布局的一些尺寸。比如：屏幕的宽度、屏幕的高度
 * 、按键的高度、候选词区域的高度、按键气泡宽度比按键宽度大的差值、按键气泡高度比按键高度大的差值、正常按键中文本的大小
 * 、功能按键中文本的大小、正常按键气泡中文本的大小、功能按键气泡中文本的大小。
 */
class EnvironmentSingleton private constructor() {
    var systemNavbarWindowsBottom = 0 // 导航栏高度
    var mScreenWidth = 0 // 屏幕的宽度
    var mScreenHeight = 0 // 屏幕的高度
    var inputAreaHeight = 0 // 键盘区域高度
    var inputAreaWidth = 0 // 键盘区域宽度
    var skbWidth = 0 // 键盘按键区域、候选词区域宽度
        private set
    var skbHeight = 0 // 键盘按键区高度
        private set
    /** 当前模式「默认尺寸」（重置后）的按键区高度：圆角等比例缩放的基准 */
    var baseSkbHeight = 1
        private set
    var holderWidth = 0 // 单手模式下键盘占位区域宽度
        private set
    var heightForCandidatesArea = 0 // 候选词区域的高度
    var heightForcomposing = 0 // 候选词拼音区域的高度
    var heightForCandidates = 0 // 候选词区域的高度
    var heightForFullDisplayBar = 0 // 智能导航栏高度
    var heightForKeyboardMove = 0 // 悬浮键盘移动条高度
    var keyTextSize = 0 // 正常按键中文本的大小
    var keyTextSmallSize = 0 // 正常按键中文本的大小,小值
    var candidateTextSize = 0f // 候选词字体大小
    var composingTextSize = 0f // 候选词字体大小
    var isLandscape = false //键盘是否横屏
    var keyXMargin = 0 //键盘按键水平间距
    var keyYMargin = 0 //键盘按键垂直间距
    // 按键 + 候选词+拼音总高度，值是相对于竖屏宽度，横屏高度。
    private var keyboardHeightRatio = 0f

    init {
        initData()
    }

    /**
     * 输入法服务上下文：由 ImeService 在 onCreate 时写入。
     *
     * IME 侧所有 initData() 都优先用它 —— 服务收到的配置变化是即时的，而应用上下文在
     * 「进程在后台时被转动」等场景下可能还停在旧方向，于是会用竖屏 metrics 算出一套尺寸，
     * 却被横屏悬浮窗口使用（症状：回到横屏悬浮模式后键盘内容巨大，仍是竖屏非悬浮的尺寸）。
     */
    @Volatile
    var imeContext: android.content.Context? = null

    /** 最近一次 initData 的几何指纹（方向/悬浮/尺寸），见 initData 末尾。
     *  调用方比较前后值，就能知道「这次重算有没有真的改变几何」，没变则跳过重建。 */
    var geometrySignature: Int = 0
        private set

    /**
     * 「当前真实方向」的悬浮模式：直接按 resources.configuration 判断，**不依赖 isLandscape 是否已刷新**。
     *
     * 悬浮模式是分横竖屏存两套偏好（keyboardModeFloat / keyboardModeFloatLandscape）的。
     * 用 `keyboardModeFloat`（内部按 isLandscape 选偏好）去读，一旦 env 落后一步就会读错那一套：
     * 布局按「非悬浮」建、拖动却走「悬浮」分支，两套 padding 同时生效 ——
     * 症状就是「贴右下角 / 拖动时键盘变大而不是移动 / 被裁切 / 关不掉」。
     */
    val floatModeNow: Boolean
        get() {
            val ctx = imeContext ?: Launcher.instance.context
            val cfg = ctx.resources.configuration
            val land = cfg.screenWidthDp > cfg.screenHeightDp
            return if (land) AppPrefs.getInstance().internal.keyboardModeFloatLandscape.getValue()
            else AppPrefs.getInstance().internal.keyboardModeFloat.getValue()
        }

    fun initData(context: Context = imeContext ?: Launcher.instance.context) {
        val resources = context.resources
        val dm = resources.displayMetrics
        mScreenWidth = dm.widthPixels
        mScreenHeight = dm.heightPixels
        isLandscape = mScreenHeight <= mScreenWidth
        // 悬浮模式：按「当前 resources.configuration」读，而不是按可能落后的 isLandscape
        // （见 floatModeNow 注释：读错那一套偏好会导致布局/拖动两套 padding 混用）
        val floatNow = floatModeNow
        // 悬浮键盘尺寸缩放系数：只作用于按键区（skbWidth/skbHeight），
        // 候选/待编辑区仍按未缩放的 screenHeightVertical 算 —— 键盘缩小时候选区不跟着缩。
        var floatScale = 1f
        var screenWidthVertical = mScreenWidth
        var screenHeightVertical = mScreenHeight
        if(floatNow){
            screenWidthVertical = (min(dm.widthPixels, dm.heightPixels) * 3f / 4).toInt()
            screenHeightVertical = (max(dm.widthPixels, dm.heightPixels) * 3f / 4).toInt()
            floatScale = floatKbSizeRatio / FLOAT_KB_SIZE_RATIO_DEFAULT
        }
        val oneHandedMod = AppPrefs.getInstance().keyboardSetting.oneHandedModSwitch.getValue()
        // 键盘占位宽度（用于单手模式），值是相对于竖屏宽度，横屏高度。
        holderWidth = if (oneHandedMod) (screenWidthVertical * 0.2f).toInt() else 0
        skbWidth = (screenWidthVertical * floatScale).toInt() - holderWidth
        inputAreaWidth = skbWidth
        var candidatesHeightRatio = AppPrefs.getInstance().internal.candidatesHeightRatio.getValue()
        // 按键 + 后续高度，值是相对于竖屏宽度，横屏高度。
        if(isLandscape && !floatNow){
            inputAreaWidth = mScreenWidth
            skbWidth = (skbWidth * 0.7).toInt()
            keyboardHeightRatio = AppPrefs.getInstance().internal.keyboardHeightRatioLandscape.getValue()
            candidatesHeightRatio = AppPrefs.getInstance().internal.candidatesHeightRatioLandscape.getValue()
        } else {
            keyboardHeightRatio = AppPrefs.getInstance().internal.keyboardHeightRatio.getValue()
        }
        skbHeight = (screenHeightVertical * keyboardHeightRatio * floatScale).toInt()
        // 圆角缩放基准：同一模式下「默认键盘高度比例」算出的键区高度（0.3 竖屏 / 0.5 横屏非悬浮）
        val defaultHeightRatio = if (isLandscape && !floatNow) 0.5f else 0.3f
        baseSkbHeight = (screenHeightVertical * defaultHeightRatio).toInt().coerceAtLeast(1)
        heightForcomposing = (screenHeightVertical * candidatesHeightRatio *
                AppPrefs.getInstance().keyboardSetting.candidateTextSize.getValue() / 100f).toInt()
        heightForCandidates = (heightForcomposing * 1.9).toInt()
        heightForCandidatesArea = (heightForcomposing * 2.9).toInt()
        composingTextSize = DevicesUtils.px2sp (heightForcomposing)
        candidateTextSize = DevicesUtils.px2sp (heightForCandidates)
        heightForFullDisplayBar = (heightForCandidatesArea * 0.7f).toInt()
        heightForKeyboardMove = (heightForCandidatesArea * 0.2f).toInt()

        val keyboardFontSizeRatio = prefs.keyboardFontSize.getValue()/100f
        keyTextSize = (skbHeight * 0.06f * keyboardFontSizeRatio).toInt()
        keyTextSmallSize = (skbHeight * 0.04f * keyboardFontSizeRatio).toInt()
        keyXMargin = (prefs.keyXMargin.getValue() / 1000f * skbWidth).toInt()
        keyYMargin = (prefs.keyYMargin.getValue() / 1000f * skbHeight).toInt()
        inputAreaHeight = skbHeight + heightForCandidatesArea
        // 几何签名：方向/悬浮模式/尺寸的指纹。调用方拿它判断「这次 initData 到底有没有变」，
        // 没变就不用再走一次 initView/重布局（重复重建正是横竖屏切换时可见的“闪一下”）。
        geometrySignature = (
            (if (isLandscape) 1 else 0) * 7 +
                (if (floatNow) 1 else 0) * 13 +
                skbWidth / 3 + skbHeight / 3 + heightForCandidatesArea / 3
            )
        // 环境埋点：initData 被不同 context 以不同方向反复调用时，会算出两套尺寸，
        // 表现为按键区高度来回跳（悬浮键盘打字时下缘被裁）。这里把来源和结果都打出来。
        com.yuyan.inputmethod.util.ImeLog.d(
            "[env] ctx=${context.javaClass.simpleName} w=${dm.widthPixels} h=${dm.heightPixels}" +
                " land=$isLandscape float=$floatNow" +
                " skbH=$skbHeight area=$heightForCandidatesArea moveH=$heightForKeyboardMove" +
                " navBottom=$systemNavbarWindowsBottom" +
                " caller=${Throwable().stackTrace.getOrNull(2)?.toString()?.substringAfter("(")?.substringBefore(")")}"
        )
    }

    var keyBoardHeightRatio: Float
        /**
         * 获取键盘高度比例：相对于屏幕宽度
         */
        get() = keyboardHeightRatio
        /**
         * 设置键盘高度比例：相对于屏幕宽度
         */
        set(keyBoardHeightRatio) {
            keyboardHeightRatio = keyBoardHeightRatio
            if(isLandscape) AppPrefs.getInstance().internal.keyboardHeightRatioLandscape.setValue(keyBoardHeightRatio)
            else AppPrefs.getInstance().internal.keyboardHeightRatio.setValue(keyBoardHeightRatio)
        }

    var keyboardModeFloat:Boolean  // 悬浮键盘模式
        get() = floatModeNow
        set(isFloatMode) {
            // 写入也按「当前真实方向」选偏好（见 floatModeNow 注释），避免环境刷新不及时写错那一套
            val ctx = imeContext ?: Launcher.instance.context
            val cfg = ctx.resources.configuration
            val land = cfg.screenWidthDp > cfg.screenHeightDp
            if (land) AppPrefs.getInstance().internal.keyboardModeFloatLandscape.setValue(isFloatMode)
            else AppPrefs.getInstance().internal.keyboardModeFloat.setValue(isFloatMode)
        }

    /** 悬浮键盘尺寸比例（键盘宽 / 屏幕短边），按当前真实方向读写，带上下限校验。 */
    var floatKbSizeRatio: Float
        get() {
            val ctx = imeContext ?: Launcher.instance.context
            val cfg = ctx.resources.configuration
            val land = cfg.screenWidthDp > cfg.screenHeightDp
            val pref = if (land) AppPrefs.getInstance().internal.floatKbSizeRatioLandscape
            else AppPrefs.getInstance().internal.floatKbSizeRatio
            val v = pref.getValue()
            // 脏值（0 / NaN / 越界）会让 skbWidth=0 → 键盘 0×0，读时一律夹回合法区间
            return if (v.isFinite()) v.coerceIn(FLOAT_KB_SIZE_RATIO_MIN, FLOAT_KB_SIZE_RATIO_MAX)
            else FLOAT_KB_SIZE_RATIO_DEFAULT
        }
        set(value) {
            val ctx = imeContext ?: Launcher.instance.context
            val cfg = ctx.resources.configuration
            val land = cfg.screenWidthDp > cfg.screenHeightDp
            val v = if (value.isFinite()) value.coerceIn(FLOAT_KB_SIZE_RATIO_MIN, FLOAT_KB_SIZE_RATIO_MAX)
            else FLOAT_KB_SIZE_RATIO_DEFAULT
            if (land) AppPrefs.getInstance().internal.floatKbSizeRatioLandscape.setValue(v)
            else AppPrefs.getInstance().internal.floatKbSizeRatio.setValue(v)
        }

    val skbAreaHeight:Int
        get() = instance.inputAreaHeight + if(!instance.keyboardModeFloat) {
            AppPrefs.getInstance().internal.keyboardBottomPadding.getValue() + instance.systemNavbarWindowsBottom +
            if(AppPrefs.getInstance().internal.fullDisplayKeyboardEnable.getValue()) instance.heightForFullDisplayBar else 0
        } else instance.heightForKeyboardMove

    val leftMarginWidth:Int
        get() = if(!instance.keyboardModeFloat) (instance.inputAreaWidth - instance.skbWidth)/2 else 0

    companion object {
        /** 悬浮键盘尺寸比例：0.75 = 历史默认（键盘宽 = 屏幕短边 × 0.75） */
        const val FLOAT_KB_SIZE_RATIO_DEFAULT = 0.75f
        /** 再小键位就挤不下（搜狗的竖屏最小宽是 0.7 屏宽，这里按短边保守取 0.40） */
        const val FLOAT_KB_SIZE_RATIO_MIN = 0.40f
        /** 上限 1.2×短边（横屏约 80% 屏宽），再宽键位拉伸比例失真 */
        const val FLOAT_KB_SIZE_RATIO_MAX = 1.20f

        // 22 个可变字段的全局单例：原来 get() 里 `if (null == mInstance)` 没有任何同步，
        // 主线程与键盘线程首次并发访问会各造一个实例，之后 initData 算出两套尺寸，
        // 表现为键盘高度跳变。这里用 @Volatile + 双重检查保证只初始化一次。
        @Volatile
        private var mInstance: EnvironmentSingleton? = null

        @JvmStatic
        val instance: EnvironmentSingleton
            get() = mInstance ?: synchronized(this) {
                mInstance ?: EnvironmentSingleton().also { mInstance = it }
            }
    }
}
