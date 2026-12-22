package com.yuyan.inputmethod.util

import android.content.Context
import com.yuyan.imemodule.application.CustomConstant
import com.yuyan.imemodule.application.Launcher
import com.yuyan.imemodule.prefs.AppPrefs
import com.yuyan.inputmethod.core.Rime
import java.io.File

/**
 * Rime 工作目录（user_data_dir）两种模式：
 *  - PRIVATE：`Android/data/<pkg>/files/rime`。引擎读写这个目录不需要额外权限，
 *    但用户放的方案在 `/sdcard/yuyan`，所以要「导入」一次（并负责清理源目录里删掉的文件）。
 *  - SDCARD：`/sdcard/yuyan`。同文（Trime）的做法 —— 用户目录直接交给 librime，
 *    放进去就是生效、删掉就是消失，没有拷贝也就没有清理，需要「所有文件访问」权限。
 *
 * 切换时先关引擎、把用户数据（用户词典 *.userdb、自定义补丁、installation.yaml）搬到新目录，
 * 再靠一次 full_check 部署把 build/ 重新编出来。
 */
object RimeDirMode {
    const val PRIVATE = 0
    const val SDCARD = 1
    const val SD_DIR = "/sdcard/yuyan"

    fun mode(): Int = runCatching {
        AppPrefs.getInstance().internal.rimeDirMode.getValue()
    }.getOrDefault(PRIVATE)

    /** 私有目录（app 专属外部目录，不需要 MANAGE_EXTERNAL_STORAGE） */
    fun privateDir(): String =
        Launcher.instance.context.getExternalFilesDir("rime")?.absolutePath
            ?: (Launcher.instance.context.filesDir.absolutePath + "/rime")

    fun pathFor(mode: Int): String = if (mode == SDCARD) SD_DIR else privateDir()

    /** 当前是否真的在用 SD 卡直连（有权限才算；没权限会回退私有目录，避免键盘直接不可用） */
    fun isActiveSdCard(context: Context): Boolean =
        mode() == SDCARD && RimeWorkspace.hasStoragePermission(context)

    /** 实际生效的目录 */
    fun resolve(context: Context): String =
        if (isActiveSdCard(context)) SD_DIR else privateDir()

    /** 写到 CustomConstant（所有 File(RIME_DICT_PATH) 的地方都跟着变），返回实际路径 */
    fun apply(context: Context): String {
        val p = resolve(context)
        CustomConstant.RIME_DICT_PATH = p
        return p
    }

    enum class SwitchResult { OK, NO_CHANGE, SYNC_INCOMPLETE }

    /**
     * 切换目录：导出旧词典 → 关引擎 → 迁移用户数据 → 切路径。
     * 导出没完成时中止切换（不动引擎），否则 destroy 会打断正在写的快照。
     */
    fun switchTo(context: Context, newMode: Int): SwitchResult {
        val oldPath = CustomConstant.RIME_DICT_PATH
        val newPath = pathFor(newMode)
        AppPrefs.getInstance().internal.rimeDirMode.setValue(newMode)
        if (oldPath == newPath) return SwitchResult.NO_CHANGE
        // 1) 导出旧目录的用户词典（快照落在旧 sync_dir/<installation_id>/），最多等 5 分钟
        if (RimeWorkspace.hasStoragePermission(context)) {
            val r = runCatching { RimeSyncUtils.sync(300_000) }.getOrDefault("")
            if (!r.startsWith("✅")) return SwitchResult.SYNC_INCOMPLETE
        }
        // 2) 关引擎、搬用户数据、切目录
        runCatching { com.yuyan.inputmethod.core.Kernel.awaitSchemaSwitch() }
        Rime.destroy()   // 先关引擎，释放 LevelDB 用户词典
        migrateUserData(File(oldPath), File(newPath))
        // 两目录必须共用同一份 installation.yaml：切换前的快照按旧 sync_dir 导出，
        // 目标目录若留着旧的 sync_dir/id，部署后的同步就读不到快照、合并失效
        unifyInstallationYaml(File(oldPath), File(newPath))
        CustomConstant.RIME_DICT_PATH = newPath
        return SwitchResult.OK
    }

    /** 把当前目录的 installation.yaml 覆盖到目标目录，保证两个目录共用同一个 sync_dir / installation_id */
    private fun unifyInstallationYaml(from: File, to: File) {
        val src = File(from, "installation.yaml")
        if (!src.isFile) return
        runCatching {
            to.mkdirs()
            val dst = File(to, "installation.yaml")
            val newText = src.readText()
            val oldText = if (dst.isFile) dst.readText() else ""
            if (oldText == newText) return@runCatching
            dst.writeText(newText)
            fun brief(t: String) = t.lines()
                .filter { it.contains("installation_id") || it.contains("sync_dir") }
                .joinToString(" ") { it.trim() }
            ImeLog.d("[dir] installation.yaml 统一：旧=${brief(oldText)} 新=${brief(newText)}")
        }
    }

    /**
     * 只搬「用户自己的数据」，不搬方案资源和 build/（方案由部署重新导入/编译）：
     * `*.userdb/`（LevelDB 用户词典）、`*.userdb.txt`、`*.custom.yaml`、
     * `user.yaml`、`installation.yaml`。目标已存在则不覆盖。
     */
    private fun migrateUserData(from: File, to: File) {
        if (!from.isDirectory) return
        to.mkdirs()
        from.listFiles()?.forEach { f ->
            val name = f.name
            val isUserData = (f.isDirectory && name.endsWith(".userdb")) ||
                name.endsWith(".userdb.txt") || name.endsWith(".userdb.kct") ||
                name.endsWith(".custom.yaml") ||
                name == "user.yaml" || name == "installation.yaml"
            if (!isUserData) return@forEach
            val dst = File(to, name)
            if (dst.exists()) return@forEach
            runCatching {
                if (f.isDirectory) f.copyRecursively(dst, overwrite = false)
                else f.copyTo(dst, overwrite = false)
            }
        }
    }
}
