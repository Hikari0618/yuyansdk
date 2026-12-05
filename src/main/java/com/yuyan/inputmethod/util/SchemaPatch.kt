package com.yuyan.inputmethod.util

import com.yuyan.imemodule.application.CustomConstant
import java.io.File

/** 在 <方案>.custom.yaml 的 patch: 下加/删几行，其它补丁原样保留（幂等）。 */
object SchemaPatch {

    fun apply(schemaId: String, lines: List<String>, add: Boolean): Boolean {
        val f = File(CustomConstant.RIME_DICT_PATH, "$schemaId.custom.yaml")
        // 只删、且文件不存在：什么都不做，别凭空造一个空 custom.yaml
        if (!f.exists() && !add) return true
        val all = (if (f.exists()) runCatching { f.readText() }.getOrDefault("") else "")
            .lines().toMutableList()
        val keys = lines.map { it.trim().substringBefore(":").trim() }
        all.removeAll { line -> keys.any { line.trim().startsWith("$it:") } }
        if (add) {
            val idx = all.indexOfFirst { it.trim() == "patch:" }
            if (idx >= 0) {
                all.addAll(idx + 1, lines)
            } else {
                if (all.any { it.isNotBlank() }) all.add("")
                all.add("patch:")
                all.addAll(lines)
            }
        }
        val out = all.joinToString("\n").trimEnd() + "\n"
        return runCatching {
            f.parentFile?.mkdirs()
            f.writeText(out)
            true
        }.getOrDefault(false)
    }
}
