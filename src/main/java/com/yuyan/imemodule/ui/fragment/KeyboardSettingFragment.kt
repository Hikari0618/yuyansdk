package com.yuyan.imemodule.ui.fragment

import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.yuyan.imemodule.prefs.AppPrefs
import com.yuyan.imemodule.singleton.EnvironmentSingleton
import com.yuyan.imemodule.ui.fragment.base.ManagedPreferenceFragment
import com.yuyan.imemodule.utils.KeyboardLoaderUtil
import com.yuyan.imemodule.keyboard.KeyboardManager
import com.yuyan.inputmethod.util.BuiltinSchemaToggles

class KeyboardSettingFragment : ManagedPreferenceFragment(AppPrefs.getInstance().keyboardSetting){

    /** 两个内置方案开关变化 → 防抖 + 串行部署 */
    private val onPrefChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "builtin_correction" || key == "builtin_comment") {
            BuiltinSchemaToggles.onPrefChanged(requireContext())
        }
    }

    override fun onResume() {
        super.onResume()
        PreferenceManager.getDefaultSharedPreferences(requireContext())
            .registerOnSharedPreferenceChangeListener(onPrefChanged)
    }

    override fun onPause() {
        PreferenceManager.getDefaultSharedPreferences(requireContext())
            .unregisterOnSharedPreferenceChangeListener(onPrefChanged)
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        EnvironmentSingleton.instance.initData()
        KeyboardLoaderUtil.instance.clearKeyboardMap()
        KeyboardManager.instance.clearKeyboard()
    }
}
