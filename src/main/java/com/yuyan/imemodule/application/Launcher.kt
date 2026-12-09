package com.yuyan.imemodule.application

import android.annotation.SuppressLint
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.PreferenceManager
import com.yuyan.imemodule.data.theme.ThemeManager
import com.yuyan.imemodule.data.theme.ThemeManager.prefs
import com.yuyan.imemodule.database.DataBaseKT
import com.yuyan.imemodule.prefs.AppPrefs
import com.yuyan.imemodule.service.ClipboardHelper
import com.yuyan.imemodule.utils.AssetUtils.copyFileOrDir
import com.yuyan.imemodule.utils.thread.ThreadPoolUtils
import com.yuyan.inputmethod.core.Kernel
import com.yuyan.inputmethod.util.RimeSyncScheduler
import com.yuyan.inputmethod.util.RimeWorkspace
import java.io.File

class Launcher {
    lateinit var context: Context
        private set

    fun initData(context: Context) {
        this.context = context
        currentInit()
        onInitDataChildThread()
    }

    private fun currentInit() {
        AppPrefs.init(PreferenceManager.getDefaultSharedPreferences(context))
        ThemeManager.init(context.resources.configuration)
        DataBaseKT.instance.sideSymbolDao().getAllSideSymbolPinyin()  //操作一次查询，提前创建数据库，避免使用时才创建数据库
        ClipboardHelper.init()
    }

    /**
     * 可以在子线程初始化的操作
     */
    private fun onInitDataChildThread() {
        ThreadPoolUtils.executeSingleton {
            // 复制词库文件（需要时/版本号变化才做）
            // 主路径在「重新部署」里（时机可控、结果进部署日志）；这里只是兜底，
            // 避免用户从未部署过时 assets 完全没被复制（那样键盘本身不可用）。
            if (RimeWorkspace.copyAssetsIfNeeded(context)) {
                com.yuyan.inputmethod.util.ImeLog.d("[init] assets/rime 已复制到用户目录（版本号变化）")
            }
            // 非当前输入法（安装器/广播拉起的进程）不预热：refCount 永远 0，没人释放
            if (isCurrentIme()) {
                Kernel.resetIme()  // 解决词库复制慢，导致先调用初始化问题
                com.yuyan.inputmethod.core.Rime.releaseIfIdle()
            } else {
                com.yuyan.inputmethod.util.ImeLog.d("[init] 非当前输入法，跳过引擎预热")
            }
            RimeSyncScheduler.schedule(context)  // 启动定时同步调度器
            // EmojiCompat 改为惰性初始化（第一次打开表情面板才加载），启动时不再各加载一份
            //初始化键盘主题
            val isFollowSystemDayNight = prefs.followSystemDayNightTheme.getValue()
            if (isFollowSystemDayNight) {
                AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
            }
        }
    }

    /** 当前默认输入法是不是我们自己（决定要不要预热引擎） */
    private fun isCurrentIme(): Boolean = runCatching {
        val cur = android.provider.Settings.Secure.getString(
            context.contentResolver,
            android.provider.Settings.Secure.DEFAULT_INPUT_METHOD
        )
        cur != null && cur.startsWith(context.packageName + "/")
    }.getOrDefault(false)

    companion object {
        @SuppressLint("StaticFieldLeak")
        val instance = Launcher()
    }
}