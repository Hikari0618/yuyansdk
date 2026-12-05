package com.yuyan.inputmethod.util

import com.yuyan.imemodule.application.CustomConstant
import com.yuyan.imemodule.prefs.AppPrefs
import java.io.File

/** 内置方案候选拼音注释：写 translator/spelling_hints: 0 关掉。只动自带方案。 */
object BuiltinComment {

    private val TARGETS = listOf(
        "pinyin", "t9_pinyin", "english",
        "double_pinyin_flypy", "double_pinyin_abc", "double_pinyin_natural",
        "double_pinyin_ziguang", "double_pinyin_mspy", "double_pinyin_sogou",
        "double_pinyin_ls17"
    )

    private val HIDE_LINES = listOf(
        "  translator/spelling_hints: 0",
        "  translator/always_show_comments: false"
    )

    fun isEnabled(): Boolean = runCatching {
        AppPrefs.getInstance().keyboardSetting.builtinComment.getValue()
    }.getOrDefault(true)

    fun apply(show: Boolean): Int {
        var n = 0
        TARGETS.forEach { id ->
            if (!schemaExists(id)) return@forEach
            if (SchemaPatch.apply(id, HIDE_LINES, add = !show)) n++
        }
        return n
    }

    private fun schemaExists(id: String): Boolean =
        File(CustomConstant.RIME_DICT_PATH, "$id.schema.yaml").exists() ||
            File(CustomConstant.RIME_SHARED_PATH, "$id.schema.yaml").exists()
}
