package com.yuyan.imemodule.keyboard

import com.yuyan.imemodule.application.CustomConstant
import com.yuyan.imemodule.application.Launcher
import com.yuyan.imemodule.data.flower.FlowerTypefaceMode
import com.yuyan.imemodule.data.theme.ThemeManager
import com.yuyan.imemodule.manager.InputModeSwitcher
import com.yuyan.imemodule.prefs.AppPrefs
import com.yuyan.imemodule.prefs.behavior.SkbMenuMode
import com.yuyan.imemodule.prefs.behavior.SymbolMode
import com.yuyan.imemodule.singleton.EnvironmentSingleton
import com.yuyan.imemodule.utils.AppUtil
import com.yuyan.imemodule.utils.KeyboardLoaderUtil
import com.yuyan.imemodule.keyboard.container.CandidatesContainer
import com.yuyan.imemodule.keyboard.container.ClipBoardContainer
import com.yuyan.imemodule.keyboard.container.SettingsContainer
import com.yuyan.imemodule.keyboard.container.SymbolContainer
import com.yuyan.inputmethod.core.Kernel

fun onSettingsMenuClick(inputView: InputView, skbMenuMode: SkbMenuMode) {
    when (skbMenuMode) {
        SkbMenuMode.Emojicon, SkbMenuMode.Emoticon -> {
            val symbolType = if(skbMenuMode == SkbMenuMode.Emoticon) SymbolMode.Emoticon else SymbolMode.Emojicon
            if((KeyboardManager.instance.currentContainer as? SymbolContainer)?.getMenuMode() == symbolType){
                KeyboardManager.instance.switchKeyboard()
            } else {
                KeyboardManager.instance.switchKeyboard(KeyboardManager.KeyboardType.SYMBOL)
                inputView.mSkbCandidatesBarView.showEmoji()
                (KeyboardManager.instance.currentContainer as? SymbolContainer)?.setEmojisView(symbolType)
            }
        }
        SkbMenuMode.SwitchKeyboard -> {
            val current = KeyboardManager.instance.currentContainer as? SettingsContainer
            if (current?.getMenuMode() == SkbMenuMode.SwitchKeyboard) {
                // 再点一次：回主键盘（与剪贴板/表情那套 toggle 行为一致）
                KeyboardManager.instance.switchKeyboard()
            } else {
                KeyboardManager.instance.switchKeyboard(KeyboardManager.KeyboardType.SETTINGS)
                (KeyboardManager.instance.currentContainer as? SettingsContainer)?.showSkbSelelctModeView()
            }
            inputView.updateCandidateBar()
        }
        SkbMenuMode.SwitchEnglishKeyboard -> {
            val current = KeyboardManager.instance.currentContainer as? SettingsContainer
            if (current?.getMenuMode() == SkbMenuMode.SwitchEnglishKeyboard) {
                // 再点一次：回主键盘
                KeyboardManager.instance.switchKeyboard()
            } else {
                KeyboardManager.instance.switchKeyboard(KeyboardManager.KeyboardType.SETTINGS)
                (KeyboardManager.instance.currentContainer as? SettingsContainer)?.showEnglishSchemaSelectView()
            }
            inputView.updateCandidateBar()
        }
        SkbMenuMode.KeyboardHeight -> {
            KeyboardManager.instance.switchKeyboard()
            KeyboardManager.instance.currentContainer!!.setKeyboardHeight()
        }
        SkbMenuMode.DarkTheme -> {
            val theme = (if (ThemeManager.activeTheme.isDark) ThemeManager.prefs.lightModeTheme else ThemeManager.prefs.darkModeTheme).getValue()
            ThemeManager.setNormalModeTheme(theme)
            KeyboardManager.instance.clearKeyboard()
            KeyboardManager.instance.switchKeyboard()
        }
        SkbMenuMode.Feedback -> {
            AppUtil.launchSettingsToKeyboard(Launcher.instance.context)
        }
        SkbMenuMode.NumberRow -> {
            val abcNumberLine = AppPrefs.getInstance().keyboardSetting.abcNumberLine.getValue()
            AppPrefs.getInstance().keyboardSetting.abcNumberLine.setValue(!abcNumberLine)
            //更换键盘模式后 重亲加载键盘
            KeyboardLoaderUtil.instance.changeSKBNumberRow()
            KeyboardManager.instance.clearKeyboard()
            KeyboardManager.instance.switchKeyboard()
        }
        SkbMenuMode.JianFan -> {
            val chineseFanTi = AppPrefs.getInstance().input.chineseFanTi.getValue()
            AppPrefs.getInstance().input.chineseFanTi.setValue(!chineseFanTi)
            Kernel.nativeUpdateImeOption()
            KeyboardManager.instance.switchKeyboard()
        }
        SkbMenuMode.LockEnglish -> {
            val keyboardLockEnglish = AppPrefs.getInstance().keyboardSetting.keyboardLockEnglish.getValue()
            AppPrefs.getInstance().keyboardSetting.keyboardLockEnglish.setValue(!keyboardLockEnglish)
            KeyboardManager.instance.switchKeyboard()
        }
        SkbMenuMode.SymbolShow -> {
            val keyboardSymbol = ThemeManager.prefs.keyboardSymbol.getValue()
            ThemeManager.prefs.keyboardSymbol.setValue(!keyboardSymbol)
            KeyboardManager.instance.clearKeyboard()
            KeyboardManager.instance.switchKeyboard()
        }
        SkbMenuMode.Mnemonic -> {
            val keyboardMnemonic = AppPrefs.getInstance().keyboardSetting.keyboardMnemonic.getValue()
            AppPrefs.getInstance().keyboardSetting.keyboardMnemonic.setValue(!keyboardMnemonic)
            KeyboardLoaderUtil.instance.clearKeyboardMap()
            KeyboardManager.instance.clearKeyboard()
            KeyboardManager.instance.switchKeyboard()
        }
        SkbMenuMode.EmojiInput -> {
            val emojiInput = AppPrefs.getInstance().input.emojiInput.getValue()
            AppPrefs.getInstance().input.emojiInput.setValue(!emojiInput)
            Kernel.nativeUpdateImeOption()
            KeyboardManager.instance.switchKeyboard()
        }
        SkbMenuMode.Handwriting -> AppUtil.launchSettingsToHandwriting(Launcher.instance.context)
        SkbMenuMode.Settings -> AppUtil.launchSettings(Launcher.instance.context)
        SkbMenuMode.OneHanded -> {
            AppPrefs.getInstance().keyboardSetting.oneHandedModSwitch.setValue(!AppPrefs.getInstance().keyboardSetting.oneHandedModSwitch.getValue())
            EnvironmentSingleton.instance.initData()
            KeyboardLoaderUtil.instance.clearKeyboardMap()
            KeyboardManager.instance.clearKeyboard()
            KeyboardManager.instance.switchKeyboard()
        }
        SkbMenuMode.FlowerTypeface -> {
            CustomConstant.flowerTypeface = if(CustomConstant.flowerTypeface == FlowerTypefaceMode.Disabled) FlowerTypefaceMode.Mars else FlowerTypefaceMode.Disabled
            inputView.mSkbCandidatesBarView.showFlowerTypeface()
            KeyboardManager.instance.switchKeyboard()
        }
        SkbMenuMode.FloatKeyboard -> {
            // 模式变了：必须整体重建（键位/内边距/移动条/窗口高度/insets 全换一套），
            // 只改 env 再 switchKeyboard 会留下「布局是旧模式、窗口是新模式」的半新半旧状态
            // （用户实测：切悬浮后键位按非悬浮宽度画 → 右侧被裁；切回普通后底部被裁）。
            EnvironmentSingleton.instance.keyboardModeFloat = !EnvironmentSingleton.instance.keyboardModeFloat
            inputView.rebuildForGeometryChange()
        }
        SkbMenuMode.ClipBoard, SkbMenuMode.Phrases -> {
            val currentContainer = KeyboardManager.instance.currentContainer as? ClipBoardContainer
            if(currentContainer != null){
                if(currentContainer.getMenuMode() == skbMenuMode) KeyboardManager.instance.switchKeyboard()
                else currentContainer.showClipBoardView(skbMenuMode, resetLock = true)
            } else {
                KeyboardManager.instance.switchKeyboard(KeyboardManager.KeyboardType.ClipBoard)
                (KeyboardManager.instance.currentContainer as? ClipBoardContainer)?.showClipBoardView(skbMenuMode, resetLock = true)
            }
            inputView.updateCandidateBar()
        }
        SkbMenuMode.Custom -> {
            KeyboardManager.instance.switchKeyboard(KeyboardManager.KeyboardType.SETTINGS)
            (KeyboardManager.instance.currentContainer as? SettingsContainer)?.enableDragItem(true)
        }
        SkbMenuMode.CloseSKB -> {
            inputView.requestHideSelf()
        }
        SkbMenuMode.SettingsMenu -> {
            if (KeyboardManager.instance.isInputKeyboard) {
                KeyboardManager.instance.switchKeyboard(KeyboardManager.KeyboardType.SETTINGS)
                (KeyboardManager.instance.currentContainer as? SettingsContainer)?.showSettingsView()
                inputView.updateCandidateBar()
            } else {
                KeyboardManager.instance.switchKeyboard()
            }
        }
        SkbMenuMode.CandidatesMore -> {
            KeyboardManager.instance.switchKeyboard(KeyboardManager.KeyboardType.CANDIDATES)
            (KeyboardManager.instance.currentContainer as? CandidatesContainer)?.showCandidatesView()
        }
        SkbMenuMode.LockClipBoard -> {
            (KeyboardManager.instance.currentContainer as? ClipBoardContainer)?.apply {
                toggleLock()
                inputView.updateCandidateBar()
            }
        }
        SkbMenuMode.TextEdit -> {
            InputModeSwitcher.switchModeForUserKey(
                if(InputModeSwitcher.isTextEditSkb) InputModeSwitcher.USER_KEYCODE_RETURN
                else InputModeSwitcher.USER_KEYCODE_TEXTEDIT)
        }
        SkbMenuMode.RimeSync -> {
            if (!com.yuyan.inputmethod.util.RimeWorkspace.ensureStoragePermission(Launcher.instance.context)) {
                return
            }
            showToast("正在同步用户数据…")
            Thread {
                val result = com.yuyan.inputmethod.util.RimeSyncUtils.sync()
                showToast(result)
            }.start()
        }
        SkbMenuMode.RimeDeploy -> {
            if (!com.yuyan.inputmethod.util.RimeWorkspace.ensureStoragePermission(Launcher.instance.context)) {
                return
            }
            showToast("正在部署，期间输入法暂不可用…")
            Thread {
                val result = com.yuyan.inputmethod.util.RimeDeployUtils.deploy()
                showToast(result)
            }.start()
        }
        SkbMenuMode.RimeSwitches -> {
            // 动态选项（同文机制）：从当前方案的 switcher 配置自动读取，
            // 部署好方案后选项自动出现，无需硬编码
            try {
                val current = KeyboardManager.instance.currentContainer as? SettingsContainer
                if (current?.getMenuMode() == SkbMenuMode.RimeSwitches) {
                    // 再点一次：回主键盘（与剪贴板/表情那套 toggle 一致）——
                    // 之前这里只会重复 showRimeSwitchesView，导致图标不变绿、也回不去
                    KeyboardManager.instance.switchKeyboard()
                } else {
                    KeyboardManager.instance.switchKeyboard(KeyboardManager.KeyboardType.SETTINGS)
                    (KeyboardManager.instance.currentContainer as? SettingsContainer)?.showRimeSwitchesView()
                }
                inputView.updateCandidateBar()
            } catch (ex: Throwable) {
                // 真机点「输入选项」闪退：把异常落到 ime.log，并且不让输入法整个挂掉
                com.yuyan.inputmethod.util.ImeLog.d("[switches] 输入选项异常: " + android.util.Log.getStackTraceString(ex))
                showToast("读取输入选项失败: " + (ex.message ?: ex.javaClass.simpleName))
            }
        }
        SkbMenuMode.RimeSwitchToggle -> {
            // 由 SettingsContainer.onKeyboardMenuClick 处理（需要 switch 名），此处兜底
        }
        SkbMenuMode.FuzzyPinyin -> {
            // AlertDialog 需要 Activity 窗口 token，键盘内用 Service context 会崩溃；
            // 模糊音设置入口在「设置 → 输入设置 → 模糊音」中，这里跳转过去
            AppUtil.launchSettingsToKeyboard(Launcher.instance.context)
            showToast("请在「设置 → 输入设置 → 模糊音」中修改")
        }
        else ->{}
    }
}

private fun showToast(message: String) {
    android.os.Handler(android.os.Looper.getMainLooper()).post {
        android.widget.Toast.makeText(Launcher.instance.context, message, android.widget.Toast.LENGTH_LONG).show()
    }
}

/** 切换 Rime 开关（同文菜单的中英/中英标点/半角全角能力）并提示新状态 */
private fun toggleRimeOption(option: String, onLabel: String, offLabel: String) {
    val status = com.yuyan.inputmethod.core.Rime.getRimeStatus()
    val current = when (option) {
        "ascii_mode" -> status?.isAsciiMode == true
        "ascii_punct" -> status?.isAsciiPunch == true
        else -> status?.isFullShape == true
    }
    com.yuyan.inputmethod.core.Rime.setOption(option, !current)
    showToast("已切换为" + if (!current) onLabel else offLabel)
}

/** 模糊音设置对话框：自由开关模糊音，保存后自动重新部署生效。
 *  必须传 Activity 的 context（AlertDialog 需要有效的窗口 token，
 *  IME Service 的 context 弹窗会抛 BadTokenException）。 */
fun showFuzzyPinyinDialog(context: android.content.Context) {
    val schemaId = com.yuyan.imemodule.prefs.AppPrefs.getInstance().internal.pinyinModeRime.getValue()
    if (schemaId == com.yuyan.imemodule.application.CustomConstant.SCHEMA_ZH_HANDWRITING) {
        showToast("手写模式不支持模糊音设置")
        return
    }
    // 模糊音只对【拼音类】方案有意义。
    // 笔画(stroke)的 speller 不是拼音音节（algebra 只有一条 xlit/hspnzx/HSPNZX/），
    // 英文(english)也不是拼音 —— 给它们加拼音模糊音规则毫无作用，
    // 还会平白改写它们的 custom.yaml。这类方案直接提示并返回。
    if (schemaId == com.yuyan.imemodule.application.CustomConstant.SCHEMA_ZH_STROKE ||
        schemaId == com.yuyan.imemodule.application.CustomConstant.SCHEMA_EN
    ) {
        showToast("「$schemaId」不是拼音方案，不支持模糊音设置")
        return
    }
    // 只对【内置方案】开放：内置方案随安装包发布，清单由
    // assets/rime 动态扫出（RimeWorkspace.builtinSchemaIds()，不再写死）。
    // 用户自行部署的方案（万象拼音、雾凇等）不在其中，其模糊音应由用户自己在该方案的
    // custom.yaml 里管理 —— 这里直接提示并返回，避免替用户改写他自己的配置。
    if (!com.yuyan.inputmethod.util.RimeWorkspace.isBuiltinSchema(schemaId)) {
        showToast("「$schemaId」是自行部署的方案，请在该方案的配置里设置模糊音")
        return
    }
    val options = com.yuyan.inputmethod.util.FuzzyPinyinUtils.OPTIONS
    val labels = options.map { it.label }.toTypedArray()
    val checked = options.map { it.key in com.yuyan.inputmethod.util.FuzzyPinyinUtils.getEnabled(schemaId) }.toBooleanArray()
    // 注意：不要用 setMessage —— 实测它会顶掉 setMultiChoiceItems 的选项列表，
    // 导致弹窗里只剩说明文字、勾选项全没了。说明直接写进标题。
    android.app.AlertDialog.Builder(context)
        .setTitle("模糊音设置（$schemaId）\n本设置只对当前方案生效，换方案请先切换再设置")
        .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
        .setPositiveButton("保存并部署") { _, _ ->
            val enabled = options.filterIndexed { i, _ -> checked[i] }.map { it.key }.toSet()
            val ok = com.yuyan.inputmethod.util.FuzzyPinyinUtils.save(schemaId, enabled)
            if (!ok) {
                // 方案文件还没部署出来（刚清过数据 / 首次安装未部署完）：
                // 此时不能写配置，否则会把 speller/algebra 变成 map 毁掉方案。
                showToast("方案尚未部署完成，请先打开一次输入法、等部署结束后再设置")
                return@setPositiveButton
            }
            showToast("已保存模糊音，正在重新部署…")
            Thread {
                val result = com.yuyan.inputmethod.util.RimeDeployUtils.deploy()
                showToast(result)
            }.start()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}