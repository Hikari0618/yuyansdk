package com.yuyan.imemodule.utils

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 仅 debug 生效：把全进程线程的名字/状态/栈顶追加到 /sdcard/yuyan/threads.log。
 * 线程名看不出归属时，栈顶能直接指认（例如停在 EmojiCompat 的 Runnable 里）。
 */
object ThreadDump {

    private val enabled = com.yuyan.imemodule.BuildConfig.DEBUG

    fun dump(tag: String) {
        if (!enabled) return
        Thread {
            val sb = StringBuilder()
            sb.append("===== ")
                .append(tag)
                .append(' ')
                .append(SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date()))
                .append(" =====\n")
            val all = Thread.getAllStackTraces()
            sb.append("threads=").append(all.size).append('\n')
            for ((t, st) in all.entries.sortedBy { it.key.name }) {
                sb.append(t.name)
                    .append(" id=").append(t.id)
                    .append(' ').append(t.state)
                    .append(" daemon=").append(t.isDaemon)
                    .append('\n')
                st.take(12).forEach { sb.append("    at ").append(it).append('\n') }
            }
            sb.append('\n')
            runCatching { File("/sdcard/yuyan/threads.log").appendText(sb.toString()) }
        }.apply {
            name = "ThreadDump"
            isDaemon = true
        }.start()
    }
}
