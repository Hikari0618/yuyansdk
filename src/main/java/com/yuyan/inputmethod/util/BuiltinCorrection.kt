package com.yuyan.inputmethod.util

import com.yuyan.imemodule.application.CustomConstant
import com.yuyan.imemodule.prefs.AppPrefs
import java.io.File

/** 内置方案纠错：写 translator/enable_correction，用 librime corrector 做音节近似匹配。只动自带的 26 键方案。 */
object BuiltinCorrection {

    private const val LINE = "  translator/enable_correction: true"

    private val TARGETS = listOf(
        "pinyin",
        "double_pinyin_flypy", "double_pinyin_abc", "double_pinyin_natural",
        "double_pinyin_ziguang", "double_pinyin_mspy", "double_pinyin_sogou",
        "double_pinyin_ls17"
    )

    fun isEnabled(): Boolean = runCatching {
        AppPrefs.getInstance().keyboardSetting.builtinCorrection.getValue()
    }.getOrDefault(false)

    fun apply(enabled: Boolean): Int {
        var n = 0
        TARGETS.forEach { id ->
            if (!schemaExists(id)) return@forEach
            if (SchemaPatch.apply(id, listOf(LINE), add = enabled)) n++
        }
        return n
    }

    private fun schemaExists(id: String): Boolean =
        File(CustomConstant.RIME_DICT_PATH, "$id.schema.yaml").exists() ||
            File(CustomConstant.RIME_SHARED_PATH, "$id.schema.yaml").exists()
}
