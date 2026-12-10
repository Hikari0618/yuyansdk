package com.yuyan.imemodule.ui.fragment

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceScreen
import com.yuyan.imemodule.R
import com.yuyan.imemodule.application.Launcher
import com.yuyan.imemodule.manager.UserDataManager
import com.yuyan.imemodule.prefs.AppPrefs
import com.yuyan.imemodule.ui.activity.LauncherActivity
import com.yuyan.imemodule.ui.fragment.base.ManagedPreferenceFragment
import com.yuyan.imemodule.utils.AppUtil
import com.yuyan.imemodule.utils.addPreference
import com.yuyan.imemodule.utils.importErrorDialog
import com.yuyan.imemodule.utils.queryFileName
import com.yuyan.imemodule.utils.TimeUtils
import com.yuyan.inputmethod.util.RimeDeployUtils
import com.yuyan.inputmethod.util.RimeDirMode
import com.yuyan.inputmethod.util.RimeSyncScheduler
import com.yuyan.inputmethod.util.RimeSyncUtils
import com.yuyan.inputmethod.util.RimeWorkspace
import com.yuyan.inputmethod.util.SchemaUpdater
import com.yuyan.imemodule.view.SchemaUpdaterUi
import com.yuyan.imemodule.view.preference.ManagedPreference
import com.yuyan.imemodule.view.widget.withLoadingDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable

private val imeHideIcon = AppPrefs.getInstance().other.imeHideIcon

private val switchKeyListener = ManagedPreference.OnChangeListener<Boolean> { _, value ->
    val componentName = ComponentName(Launcher.instance.context.packageName, LauncherActivity::class.java.name)
    Launcher.instance.context.packageManager.setComponentEnabledSetting(componentName, if(value) PackageManager.COMPONENT_ENABLED_STATE_DISABLED else PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
}

class OtherSettingsFragment: ManagedPreferenceFragment(AppPrefs.getInstance().other){

    private var exportTimestamp = System.currentTimeMillis()
    private var updaterPref: androidx.preference.Preference? = null
    private lateinit var exportLauncher: ActivityResultLauncher<String>
    private lateinit var importLauncher: ActivityResultLauncher<String>
    private lateinit var storagePermissionLauncher: ActivityResultLauncher<String>
    private lateinit var manageStorageLauncher: ActivityResultLauncher<Intent>

    override fun onStart() {
        super.onStart()
        imeHideIcon.registerOnChangeListener(switchKeyListener)
    }

    override fun onResume() {
        super.onResume()
        // 从更新 / 切目录 / 装包回来时，摘要按当前目录重新算一次
        updaterPref?.summary = SchemaUpdater.summary()
    }

    override fun onStop() {
        super.onStop()
        imeHideIcon.unregisterOnChangeListener(switchKeyListener)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Android 10-: 请求 WRITE_EXTERNAL_STORAGE
        storagePermissionLauncher =
            registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                if (granted) {
                    doSync()
                } else {
                    Toast.makeText(requireContext(), "需要存储权限才能同步", Toast.LENGTH_SHORT).show()
                }
            }

        // Android 11+: 请求 MANAGE_EXTERNAL_STORAGE
        manageStorageLauncher =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
                    doSync()
                } else {
                    Toast.makeText(requireContext(), "需要所有文件访问权限才能同步", Toast.LENGTH_SHORT).show()
                }
            }

        importLauncher =
            registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                if (uri == null) return@registerForActivityResult
                val ctx = requireContext()
                val cr = ctx.contentResolver
                lifecycleScope.withLoadingDialog(ctx) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        val name = cr.queryFileName(uri) ?: return@withContext
                        if (!name.endsWith(".zip")) {
                            ctx.importErrorDialog(R.string.exception_user_data_filename, name)
                            return@withContext
                        }
                        try {
                            val inputStream = cr.openInputStream(uri)!!
                            UserDataManager.import(inputStream).getOrThrow()
                            lifecycleScope.launch(NonCancellable + Dispatchers.Main) {
                                delay(400L)
                                AppUtil.exit()
                            }
                            withContext(Dispatchers.Main) {
                                AppUtil.showRestartNotification(ctx)
                                Toast.makeText(ctx, R.string.user_data_imported, Toast.LENGTH_SHORT).show()
                            }
                        } catch (e: Exception) {
                            ctx.importErrorDialog(e)
                        }
                    }
                }
            }
        exportLauncher =
            registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
                if (uri == null) return@registerForActivityResult
                val ctx = requireContext()
                lifecycleScope.withLoadingDialog(requireContext()) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        try {
                            val outputStream = ctx.contentResolver.openOutputStream(uri)!!
                            UserDataManager.export(outputStream).getOrThrow()
                        } catch (e: Exception) {
                            ctx.importErrorDialog(e)
                        }
                    }
                }
            }
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = requireContext()
        screen.addPreference(R.string.export_user_data) {
            lifecycleScope.launch {
                exportTimestamp = System.currentTimeMillis()
                exportLauncher.launch("yuyanIme_${TimeUtils.iso8601UTCDateTime(exportTimestamp)}.zip")
            }
        }
        screen.addPreference(R.string.import_user_data) {
            AlertDialog.Builder(ctx)
                .setIconAttribute(android.R.attr.alertDialogIcon)
                .setTitle(R.string.import_user_data)
                .setMessage(R.string.confirm_import_user_data)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    importLauncher.launch("application/zip")
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        // Rime 重新部署（导入 /sdcard/yuyan 方案 + 重新编译）
        screen.addPreference("⚙️ 重新部署", "导入 /sdcard/yuyan 方案并重新编译（部署期间输入法暂不可用）") {
            if (!RimeWorkspace.ensureStoragePermission(ctx)) return@addPreference
            AlertDialog.Builder(ctx)
                .setTitle("重新部署")
                .setMessage("将从 /sdcard/yuyan 导入方案文件并重新编译，部署期间输入法暂时不可用。\n（请把万象等方案资料放到 /sdcard/yuyan/ 目录，不要放 /sdcard/rime——那是同文输入法的工作区）")
                .setPositiveButton("开始部署") { _, _ ->
                    lifecycleScope.launch {
                        val result = withContext(Dispatchers.IO) {
                            RimeDeployUtils.deploy()
                        }
                        Toast.makeText(ctx, result, Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        // 方案更新源：镜像加速开关 + 自定义加速域名
        val mirrorPref = androidx.preference.Preference(ctx).apply {
            isSingleLineTitle = false
            title = "🌐 更新源（镜像加速）"
            isIconSpaceReserved = false
            summary = mirrorSummary()
        }
        screen.addPreference(mirrorPref)
        mirrorPref.setOnPreferenceClickListener {
            showMirrorDialog(ctx) { mirrorPref.summary = mirrorSummary() }
            true
        }
        // 方案更新（摘要要能就地刷新，不能只在页面创建时算一次）
        val pref = androidx.preference.Preference(ctx).apply {
            isSingleLineTitle = false
            isIconSpaceReserved = false
            title = "🔄 方案更新"
            summary = SchemaUpdater.summary()
        }
        updaterPref = pref
        screen.addPreference(pref)
        pref.setOnPreferenceClickListener {
            SchemaUpdaterUi.show(this) { pref.summary = SchemaUpdater.summary() }
            true
        }
        // Rime 工作目录：私有目录 / SD 卡直连（同文模式）
        val dirMode = RimeDirMode.mode()
        val dirPref = androidx.preference.Preference(ctx)
        dirPref.isSingleLineTitle = false
        dirPref.title = "📁 Rime 工作目录"
        dirPref.isIconSpaceReserved = false
        refreshDirModeSummary(dirPref)
        screen.addPreference(dirPref)
        dirPref.setOnPreferenceClickListener {
            val labels = arrayOf(
                "私有目录：Android/data/…/files/rime（引擎不需要额外权限，方案从 /sdcard/yuyan 导入）",
                "SD 卡目录：/sdcard/yuyan（同文模式，引擎直接读写，不再拷贝/清理，需要「所有文件访问」）"
            )
            var picked = dirMode
            AlertDialog.Builder(ctx)
                .setTitle("Rime 工作目录")
                .setSingleChoiceItems(labels, dirMode) { _, which -> picked = which }
                .setPositiveButton("应用") { _, _ ->
                    if (picked == dirMode) return@setPositiveButton
                    // 切换要读写 /sdcard/yuyan（导出/合并用户词典、导入方案），没权限就当场申请
                    if (!RimeWorkspace.ensureStoragePermission(ctx)) return@setPositiveButton
                    AlertDialog.Builder(ctx)
                        .setTitle("切换工作目录")
                        .setMessage(
                            "切换时会先把当前目录的用户词典导出成同步快照，切完部署后再并进新目录" +
                                "（两边取并集，词频按权重合并）。\n\n" +
                                "· 私有目录：和现在一样，/sdcard/yuyan 里的方案会导入进来；\n" +
                                "· SD 卡目录：引擎直接用 /sdcard/yuyan，放进去就生效、删掉就消失，不再导入。"
                        )
                        .setPositiveButton("切换并部署") { _, _ ->
                            lifecycleScope.withLoadingDialog(ctx, R.string.loading, 0L) {
                                val msg = withContext(NonCancellable + Dispatchers.IO) {
                                    when (RimeDirMode.switchTo(ctx, picked)) {
                                        RimeDirMode.SwitchResult.NO_CHANGE -> "目录没有变化"
                                        RimeDirMode.SwitchResult.SYNC_INCOMPLETE ->
                                            "用户词典导出未完成（超过 5 分钟），已取消切换，什么都没改。请稍后重试。"
                                        RimeDirMode.SwitchResult.OK -> {
                                            val deployResult = RimeDeployUtils.deploy()
                                            // 部署后引擎已在新目录、且重选过方案（用户词典已建好），
                                            // 再同步一次 → Synchronize 会把快照 Restore 合并进新库
                                            val merge = runCatching { RimeSyncUtils.sync() }
                                                .getOrDefault("合并失败")
                                            "$deployResult\n用户词典：$merge"
                                        }
                                    }
                                }
                                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                                // 摘要就地刷新（否则要退出设置页再进来才变）
                                refreshDirModeSummary(dirPref)
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }
        // 模糊音设置
        screen.addPreference("🈳 模糊音设置", "自由开关模糊音，保存后自动部署生效") {
            com.yuyan.imemodule.keyboard.showFuzzyPinyinDialog(ctx)
        }
        // Rime 原生同步
        screen.addPreference("🔄 同步用户数据", "上次: ${RimeSyncScheduler.getLastSyncTimeStr(ctx)}") {
            checkPermissionAndSync()
        }
        // 自动同步间隔（自由填数，照同文；0 = 关闭）
        val currentInterval = RimeSyncScheduler.getInterval(ctx)
        val intervalLabel = if (currentInterval > 0) "当前: ${currentInterval} 分钟" else "当前: 关闭"
        screen.addPreference("⏱️ 自动同步间隔", "$intervalLabel | 上次: ${RimeSyncScheduler.getLastSyncTimeStr(ctx)}") {
            val input = android.widget.EditText(ctx).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(if (currentInterval > 0) currentInterval.toString() else "")
                hint = "0 = 关闭"
                setSelectAllOnFocus(true)
            }
            val density = resources.displayMetrics.density
            val container = android.widget.FrameLayout(ctx).apply {
                val pad = (20 * density).toInt()
                setPadding(pad, (8 * density).toInt(), pad, 0)
                addView(
                    input,
                    android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            AlertDialog.Builder(ctx)
                .setTitle("自动同步间隔（分钟）")
                .setMessage("填多少就隔多少分钟同步一次；填 0 关闭自动同步。\n（系统限制：WorkManager 周期任务最短 15 分钟，填小于 15 的数按 15 分钟执行）")
                .setView(container)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val minutes = input.text.toString().trim().toIntOrNull() ?: 0
                    if (minutes > 0) {
                        // 开启自动同步前先检查权限
                        checkPermissionAndSync()
                    }
                    RimeSyncScheduler.setInterval(ctx, minutes)
                    Toast.makeText(
                        ctx,
                        if (minutes > 0) "已设为 $minutes 分钟" else "已关闭自动同步",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun refreshDirModeSummary(pref: androidx.preference.Preference) {
        val label = if (RimeDirMode.mode() == RimeDirMode.SDCARD) {
            "SD 卡直连（${RimeDirMode.SD_DIR}）"
        } else {
            "私有目录"
        }
        pref.summary = "$label | 切换后自动重新部署"
    }

    private fun checkPermissionAndSync() {
        val ctx = requireContext()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+: 需要 MANAGE_EXTERNAL_STORAGE
            if (Environment.isExternalStorageManager()) {
                doSync()
            } else {
                AlertDialog.Builder(ctx)
                    .setTitle("需要存储权限")
                    .setMessage("Rime 同步需要写入 /sdcard/yuyan/sync/ 目录，请授予「所有文件访问」权限。")
                    .setPositiveButton("去授权") { _, _ ->
                        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                            data = Uri.parse("package:${ctx.packageName}")
                        }
                        manageStorageLauncher.launch(intent)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        } else {
            // Android 10-: 需要 WRITE_EXTERNAL_STORAGE
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
                doSync()
            } else {
                storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }

    private fun doSync() {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                RimeSyncScheduler.doSyncNow()
            }
            Toast.makeText(requireContext(), result, Toast.LENGTH_LONG).show()
        }
    }

    private fun mirrorSummary(): String {
        val internalPrefs = AppPrefs.getInstance().internal
        if (!internalPrefs.updaterMirror.getValue()) return "已关闭：直连上游（国内访问 GitHub 可能很慢或失败）"
        val host = internalPrefs.updaterMirrorHost.getValue().ifBlank { "https://cnb.cool" }
        return if (host.contains("cnb.cool")) {
            "已开启：CNB 镜像（万象有镜像与 SHA256；雾凇/白霜/薄荷等仍走 GitHub）"
        } else {
            "已开启：反代前缀 $host"
        }
    }

    /** 镜像加速设置：开关 + 加速域名（CNB 官方镜像，或任意反代前缀域名） */
    private fun showMirrorDialog(ctx: android.content.Context, onSaved: () -> Unit) {
        val internalPrefs = AppPrefs.getInstance().internal
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val check = android.widget.CheckBox(ctx).apply {
            text = "使用镜像加速"
            isChecked = internalPrefs.updaterMirror.getValue()
        }
        val input = android.widget.EditText(ctx).apply {
            setText(internalPrefs.updaterMirrorHost.getValue())
            hint = "https://cnb.cool"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
        }
        val token = android.widget.EditText(ctx).apply {
            setText(internalPrefs.updaterGithubToken.getValue())
            hint = "GitHub Token（可选，不填 = 匿名 60 次/小时）"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        val tip = android.widget.TextView(ctx).apply {
            text = "· https://cnb.cool：万象走官方国内镜像（带 SHA256 校验）\n" +
                "· 其它域名按「反代前缀」处理，例如 https://ghfast.top → 请求变成 " +
                "https://ghfast.top/https://github.com/…（对所有方案生效）\n" +
                "· 关闭则全部直连上游（雾凇/白霜等要用 GitHub API，匿名限 60 次/小时且按出口 IP 算，" +
                "代理共享出口很容易 403；填 Token 后 5000 次/小时）"
            textSize = 12f
            setPadding(0, dp(6), 0, 0)
        }
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(check)
            addView(input)
            addView(token)
            addView(tip)
        }
        AlertDialog.Builder(ctx)
            .setTitle("更新源（镜像加速）")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                internalPrefs.updaterMirror.setValue(check.isChecked)
                internalPrefs.updaterMirrorHost.setValue(
                    input.text.toString().trim().ifEmpty { "https://cnb.cool" }
                )
                internalPrefs.updaterGithubToken.setValue(token.text.toString().trim())
                onSaved()
            }
            .setNeutralButton("恢复默认") { _, _ ->
                internalPrefs.updaterMirror.setValue(true)
                internalPrefs.updaterMirrorHost.setValue("https://cnb.cool")
                internalPrefs.updaterGithubToken.setValue("")
                onSaved()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
