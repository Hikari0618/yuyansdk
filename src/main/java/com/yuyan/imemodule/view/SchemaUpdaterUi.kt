package com.yuyan.imemodule.view

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.method.ScrollingMovementMethod
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.yuyan.imemodule.R
import com.yuyan.imemodule.view.widget.withLoadingDialog
import com.yuyan.inputmethod.util.RimeDeployUtils
import com.yuyan.inputmethod.util.RimeDirMode
import com.yuyan.inputmethod.util.RimeWorkspace
import com.yuyan.inputmethod.util.SchemaUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.dimensions.dp

/** 设置页交互：选方案 → 检查 → 勾选 → 下载安装 → 部署（网络/合并逻辑在 [SchemaUpdater]）。 */
object SchemaUpdaterUi {

    fun show(fragment: Fragment, onChanged: () -> Unit = {}) {
        val ctx = fragment.requireContext()
        // 设置为 SD 直连但没有「所有文件访问」时会静默回退私有目录：这里当场再要一次，并把状态说清楚
        val prefSd = RimeDirMode.mode() == RimeDirMode.SDCARD
        if (prefSd && !RimeDirMode.isActiveSdCard(ctx)) RimeWorkspace.ensureStoragePermission(ctx)
        val activeSd = RimeDirMode.isActiveSdCard(ctx)
        val dirLabel = when {
            activeSd -> "/sdcard/yuyan（SD 卡直连）"
            prefSd -> "私有目录（SD 卡直连未授权，已回退；请先授予「所有文件访问」）"
            else -> "私有目录 Android/data/${ctx.packageName}/files/rime"
        }
        val spec = SchemaUpdater.spec(SchemaUpdater.currentSchemeKey())
        AlertDialog.Builder(ctx)
            .setTitle("🔄 方案更新")
            .setMessage(
                "当前方案：${spec.label}\n${SchemaUpdater.summary()}\n\n" +
                    "从上游拉取方案包与词库包，SHA256 校验后写入：$dirLabel\n" +
                    "覆盖方案/词库文件，但保留你的 *.custom.yaml、用户词典、installation.yaml 等自定义配置。" +
                    "更新完自动重新部署（编译方案期间输入法不可用）。\n\n" +
                    "支持万象（标准版 + 10 种 PRO 辅助码）、雾凇、白霜、薄荷、极点五笔86、智能 ABC·改。\n" +
                    "万象的语法模型（wanxiang-lts-zh-hans.gram，约 366MB）在检查后可单独勾选 —— " +
                    "上游标为「必装组件」，但读入后输入法内存会明显上升，不装也能正常打字。\n" +
                    "「词库」默认不勾：方案包里已经带了 dicts/，只有想单独刷新词库时才勾。\n" +
                    "下载源可在「🌐 更新源（镜像加速）」里开关/改域名。"
            )
            .setNeutralButton("选择方案") { _, _ ->
                chooseScheme(fragment) { show(fragment, onChanged) }
            }
            .setPositiveButton("检查更新") { _, _ -> check(fragment, spec.key, onChanged) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun chooseScheme(fragment: Fragment, onPicked: () -> Unit) {
        val ctx = fragment.requireContext()
        val schemes = SchemaUpdater.schemes
        val current = schemes.indexOfFirst { it.key == SchemaUpdater.currentSchemeKey() }
        AlertDialog.Builder(ctx)
            .setTitle("选择要更新/安装的方案")
            .setSingleChoiceItems(schemes.map { it.label }.toTypedArray(), current.coerceAtLeast(0)) { dialog, which ->
                SchemaUpdater.setScheme(schemes[which].key)
                dialog.dismiss()
                onPicked()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun check(fragment: Fragment, schemeKey: String, onChanged: () -> Unit) {
        val ctx = fragment.requireContext()
        fragment.lifecycleScope.withLoadingDialog(ctx, R.string.loading, 0L) {
            val plan = withContext(Dispatchers.IO) { SchemaUpdater.check(schemeKey) }
            withContext(Dispatchers.Main) { showPlan(fragment, plan, onChanged) }
        }
    }

    private fun showPlan(fragment: Fragment, plan: SchemaUpdater.Plan, onChanged: () -> Unit) {
        val ctx = fragment.requireContext()
        if (plan.allFailed) {
            val detail = plan.items.joinToString("\n") { "· ${it.component.label}：${it.error ?: "未知错误"}" }
            AlertDialog.Builder(ctx)
                .setTitle("检查失败")
                .setMessage("连不上上游：\n$detail\n\n请检查网络（万象可用 CNB 镜像；其余方案需要能访问 github.com / codeload.github.com）后重试。")
                .setPositiveButton("重试") { _, _ -> check(fragment, plan.scheme.key, onChanged) }
                .setNegativeButton("关闭", null)
                .show()
            return
        }

        val lines = plan.items.joinToString("\n\n") { item ->
            val mark = if (item.needsUpdate) "→ 可更新" else "已是最新"
            buildString {
                append("${item.component.label}\n  本地：${item.localLabel}\n  线上：${item.remoteLabel}  $mark")
                if (item.error != null) append("\n  ⚠ ${item.error}")
            }
        }

        val density = ctx.resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val layout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            if (plan.hasBreaking) {
                addView(TextView(ctx).apply {
                    text = "⚠️ 当前更新可能包含结构变更等破坏性更新" +
                        "（${plan.breakingTags.joinToString("、")}），请你前往发布页查看更新内容，" +
                        "做好迁移准备后手动更新。"
                    textSize = 14f
                    setTextColor(0xFFD32F2F.toInt())
                    setPadding(0, 0, 0, (12 * density).toInt())
                })
            }
            addView(TextView(ctx).apply {
                text = lines
                textSize = 14f
            })
        }
        val boxes = LinkedHashMap<SchemaUpdater.Component, android.widget.CheckBox>()
        plan.items.filter { it.needsUpdate && it.asset != null }.forEach { item ->
            val mb = (item.asset!!.size / 1024 / 1024).toInt()
            val cb = android.widget.CheckBox(ctx).apply {
                text = buildString {
                    append("更新").append(item.component.label)
                    if (mb > 0) append("（约 ").append(mb).append(" MB）")
                    when (item.component) {
                        // 方案包里已经带了词库，独立词库包默认不动（要用再勾）
                        SchemaUpdater.Component.DICT -> append(" 可选，方案包已含词库")
                        // 模型 366MB：只有本机已经装了才默认勾上，避免误下
                        SchemaUpdater.Component.MODEL -> append(" 会增加输入法内存")
                        else -> Unit
                    }
                }
                isChecked = when (item.component) {
                    SchemaUpdater.Component.SCHEME -> true
                    SchemaUpdater.Component.DICT -> false
                    SchemaUpdater.Component.MODEL -> SchemaUpdater.modelExists(plan.scheme.key)
                }
            }
            boxes[item.component] = cb
            layout.addView(cb)
        }
        if (boxes.isEmpty()) {
            AlertDialog.Builder(ctx)
                .setTitle(plan.scheme.label)
                .setMessage("已经是上游最新，无需更新。")
                .setPositiveButton("好", null)
                .show()
            return
        }

        val builder = AlertDialog.Builder(ctx)
            .setTitle(plan.scheme.label)
            .setView(ScrollView(ctx).apply { addView(layout) })
            .setNegativeButton("取消", null)
            .setPositiveButton(if (plan.hasBreaking) "强制更新" else "开始更新") { _, _ ->
                val chosen = boxes.filterValues { it.isChecked }.keys
                if (chosen.isEmpty()) {
                    android.widget.Toast.makeText(ctx, "没有勾选任何组件", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    startUpdate(fragment, plan, chosen, onChanged)
                }
            }
        builder.show()
    }

    private fun startUpdate(
        fragment: Fragment,
        plan: SchemaUpdater.Plan,
        components: Set<SchemaUpdater.Component>,
        onChanged: () -> Unit,
    ) {
        val ctx = fragment.requireContext()
        val items = plan.items.filter { it.needsUpdate && it.asset != null && it.component in components }
        val progress = ProgressDialogUi(ctx)
        progress.show()
        // 部署/写文件不能被生命周期打断：用 NonCancellable 跑完再收尾
        fragment.lifecycleScope.launch {
            val result = withContext(NonCancellable + Dispatchers.IO) {
                runCatching {
                    val sb = StringBuilder()
                    items.forEach { item ->
                        sb.appendLine(
                            SchemaUpdater.applyItem(item) { stage, pct -> progress.set(stage, pct) }
                        )
                    }
                    progress.set("正在部署（编译方案，可能需要几分钟）…", -1)
                    sb.appendLine(RimeDeployUtils.deploy())
                    sb.toString()
                }
            }
            progress.dismiss()
            // 用户可能在更新中途离开设置页，别往已销毁的 Activity 上弹窗
            result.fold(
                onSuccess = {
                    runCatching { showResult(ctx, "更新完成", it) }
                    onChanged()   // 让设置页那栏摘要立刻显示新版本
                },
                onFailure = { runCatching { showResult(ctx, "更新失败", it.message ?: it.javaClass.simpleName) } }
            )
        }
    }

    private fun showResult(ctx: Context, title: String, text: String) {
        if (ctx is android.app.Activity && (ctx.isFinishing || ctx.isDestroyed)) {
            android.widget.Toast.makeText(ctx.applicationContext, "$title：${text.take(160)}", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val tv = TextView(ctx).apply {
            this.text = text
            setPadding(ctx.dp(20), ctx.dp(12), ctx.dp(20), ctx.dp(12))
            setTextIsSelectable(true)
            movementMethod = ScrollingMovementMethod()
        }
        val scroll = ScrollView(ctx).apply {
            addView(tv, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("好", null)
            .show()
    }

    /** 带进度条的「正在更新」对话框（部署阶段切回不确定进度） */
    private class ProgressDialogUi(ctx: Context) {
        private val handler = Handler(Looper.getMainLooper())
        private val message = TextView(ctx).apply {
            setPadding(ctx.dp(20), ctx.dp(12), ctx.dp(20), ctx.dp(4))
            text = "准备中…"
        }
        private val bar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        private val dialog = AlertDialog.Builder(ctx)
            .setTitle("正在更新")
            .setView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(message)
                addView(
                    bar,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).also { it.setMargins(ctx.dp(20), 0, ctx.dp(20), ctx.dp(16)) }
                )
            })
            .setCancelable(false)
            .create()

        fun show() {
            dialog.show()
        }

        /** pct < 0 表示不确定进度 */
        fun set(stage: String, pct: Int) {
            handler.post {
                message.text = stage
                if (pct in 0..100) {
                    if (bar.isIndeterminate) bar.isIndeterminate = false
                    bar.progress = pct
                } else if (!bar.isIndeterminate) {
                    bar.isIndeterminate = true
                }
            }
        }

        fun dismiss() {
            handler.post { runCatching { dialog.dismiss() } }
        }
    }
}
