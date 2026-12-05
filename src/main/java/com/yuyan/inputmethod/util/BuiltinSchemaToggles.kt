package com.yuyan.inputmethod.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.yuyan.imemodule.prefs.AppPrefs
import java.util.concurrent.Executors

/** 两个内置方案开关的部署调度：1.5s 防抖 + 单线程队列，连点只部署一次。 */
object BuiltinSchemaToggles {

    private const val DEBOUNCE_MS = 1500L

    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null

    fun onPrefChanged(ctx: Context) {
        pending?.let { handler.removeCallbacks(it) }
        val appCtx = ctx.applicationContext
        val task = Runnable {
            executor.execute {
                val r = runCatching { deployNow() }.getOrDefault("❌ 部署失败")
                handler.post { Toast.makeText(appCtx, r, Toast.LENGTH_LONG).show() }
            }
        }
        pending = task
        handler.postDelayed(task, DEBOUNCE_MS)
    }

    private fun deployNow(): String {
        val prefs = AppPrefs.getInstance().keyboardSetting
        BuiltinCorrection.apply(prefs.builtinCorrection.getValue())
        BuiltinComment.apply(prefs.builtinComment.getValue())
        return RimeDeployUtils.deploy()
    }
}
