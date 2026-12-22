package com.yuyan.inputmethod.core

import android.content.Context
import com.yuyan.imemodule.application.CustomConstant
import com.yuyan.imemodule.application.Launcher
import kotlin.system.measureTimeMillis

class Rime(fullCheck: Boolean) {

    init {
        startup(Launcher.instance.context, fullCheck)
    }

    companion object {
        private var instance: Rime? = null
        private var mContext: RimeContext? = null
        private var mStatus: RimeStatus? = null

        @JvmStatic
        fun getInstance(fullCheck: Boolean = false): Rime {
            if (instance == null) instance = Rime(fullCheck)
            return instance!!
        }

        init {
            System.loadLibrary("yuyanime")
            // 原生层日志开关：release 版（BuildConfig.DEBUG=false）不再写
            // /sdcard/yuyan/ime.log，debug 版保持完整埋点。
            try {
                setDebugLog(com.yuyan.imemodule.BuildConfig.DEBUG)
            } catch (_: Throwable) {
            }
        }

        @JvmStatic
        @Synchronized
        fun startup(context: Context, fullCheck: Boolean) {
            // 工作目录按「Rime 工作目录」设置来：私有目录 or /sdcard/yuyan 直连。
            // 公共资源（内置方案/词典）永远在 shared 目录，和用户目录分开传（同文的做法）。
            val dir = com.yuyan.inputmethod.util.RimeDirMode.apply(context)
            startupRime(context, CustomConstant.RIME_SHARED_PATH, dir, fullCheck)
            started = true
            // 启动日志：引擎核心版本；顺手清理上次异常退出残留的僵尸 session
            try {
                com.yuyan.inputmethod.util.ImeLog.d(
                    "[rime] 核心版本 ${getRimeVersion()} shared=${CustomConstant.RIME_SHARED_PATH} user=$dir"
                )
                cleanupStaleSessions()
            } catch (_: Throwable) {
            }
            updateStatus()
        }

        @JvmStatic
        @Synchronized
        fun destroy() {
            exitRime()
            instance = null
            started = false
        }

        /** 引擎引用计数：最后一个使用者 release 时 finalize（同文 RimeDaemon 的做法） */
        private var refCount = 0

        /** native 引擎是否已初始化 */
        private var started = false

        /** 声明要用引擎，必须与 [release] 成对 */
        @JvmStatic
        @Synchronized
        fun acquire() {
            refCount++
            // 上次 release 已拆掉引擎，这里就地重建，否则调用方会拿到空引擎
            if (!started) runCatching { startup(Launcher.instance.context, false) }
        }

        /** 用完了。归零就 finalize（释放词典与结构），下次由 [acquire] 重建 */
        @JvmStatic
        @Synchronized
        fun release() {
            if (refCount > 0) refCount--
            releaseIfIdle()
        }

        /** 没有使用者时归还引擎：预热线程、以及 release 归零后走这里 */
        @JvmStatic
        @Synchronized
        fun releaseIfIdle() {
            if (refCount == 0 && started) {
                exitRime()
                instance = null
                started = false
            }
        }

        fun updateStatus() {
            measureTimeMillis {
                mStatus = getRimeStatus() ?: RimeStatus()
            }
        }

        fun updateContext() {
            measureTimeMillis {
                mContext = getRimeContext() ?: RimeContext()
            }
            updateStatus()
        }

        /** 引擎当前上下文里的候选（含方案的空分段联想）；顺带刷新缓存的 context */
        @JvmStatic
        fun contextCandidates(): Array<CandidateListItem> {
            updateContext()
            return mContext?.candidates ?: arrayOf()
        }

        @JvmStatic
        val isComposing get() = mStatus?.isComposing == true

        @JvmStatic
        fun hasMenu(): Boolean {
            return isComposing && mContext?.menu?.numCandidates != 0
        }

        @JvmStatic
        fun hasRight(): Boolean {
            return hasMenu() && mContext?.menu?.isLastPage == false
        }

        @JvmStatic
        val composition: RimeComposition?
            get() = mContext?.composition

        @JvmStatic
        val compositionText: String
            get() = composition?.preedit ?: ""

        @JvmStatic
        fun processKey(keycode: Int, mask: Int): Boolean {
            if (keycode <= 0 || keycode == 0xffffff) return false
            setRimePageSize(100)
            return processRimeKey(keycode, mask).also {
                updateContext()
            }
        }

        @JvmStatic
        fun replaceKey(caretPos: Int, length: Int, key: String): Boolean {
            return replaceRimeKey(caretPos, length, key).also {
                updateContext()
            }
        }

        @JvmStatic
        fun clearComposition() { clearRimeComposition()
            updateContext()
        }

        @JvmStatic
        fun selectCandidate(index: Int): Boolean {
            return selectRimeCandidate(index).also {
                updateContext()
            }
        }

        /** 「忘记该词」：从用户词库删掉该候选，并让引擎重建候选列表（删完当场刷新） */
        @JvmStatic
        fun deleteCandidate(index: Int): Boolean {
            val ok = deleteRimeCandidate(index)
            if (ok) {
                // librime 的 delete_candidate 只删用户词库、【不会重建当前候选列表】
                // （context.cc:DeleteCandidate 自带注释 "this doesn't mean anything is deleted
                //  for sure"）。「让引擎重建 + 界面重新拉候选」由调用方
                // （CandidateForgetMenu）用 Rime.setCaretPos + RimeEngine.refreshCandidatesAfterCaretMove()
                // 完成 —— 那正是「点一下待编辑框」会走的路，两步都齐。
                updateContext()
            }
            return ok
        }

        @JvmStatic
        fun setOption(option: String, value: Boolean) {
            setRimeOption(option, value)
        }

        /** 开关组切换：options 是逗号分隔的成员名，index 为要打开的那一项 */
        @JvmStatic
        fun setOptionGroup(options: String, index: Int) {
            setRimeOptionGroup(options, index)
            updateContext()
        }

        /** 移动组合区光标（点击待编辑区字母用），返回是否成功 */
        @JvmStatic
        fun setCaretPos(caretPos: Int): Boolean {
            return setRimeCaretPos(caretPos).also {
                if (it) updateContext()
            }
        }

        @JvmStatic
        fun selectSchema(schemaId: String): Boolean {
            return selectRimeSchema(schemaId).also {
                updateContext()
            }
        }

        fun getAssociateList(key: String?): Array<String?> {
            return getRimeAssociateList(key)
        }

        fun chooseAssociate(index: Int): Boolean {
            return selectRimeAssociate(index)
        }

        @JvmStatic
        external fun startupRime(context: Context, sharedDir: String, userDir: String, fullCheck: Boolean, )

        @JvmStatic
        external fun exitRime()

        /** 原生层调试日志开关（release 版传 false，不写 /sdcard/yuyan/ime.log） */
        @JvmStatic
        external fun setDebugLog(enabled: Boolean)

        @JvmStatic
        external fun setRimePageSize(pageSize:Int)

        @JvmStatic
        external fun processRimeKey(keycode: Int, mask: Int): Boolean

        @JvmStatic
        external fun replaceRimeKey(caretPos: Int, length: Int, key: String?): Boolean

        @JvmStatic
        external fun clearRimeComposition()

        @JvmStatic
        external fun getRimeCommit(): RimeCommit?

        @JvmStatic
        external fun getRimeContext(): RimeContext?

        @JvmStatic
        external fun getRimeStatus(): RimeStatus?

        /** 引擎核心版本串（librime RIME_VERSION），启动日志用 */
        @JvmStatic
        external fun getRimeVersion(): String

        /** 清理异常退出残留的僵尸 session */
        @JvmStatic
        external fun cleanupStaleSessions()

        /** 预选候选（只改引擎的 selected_index，不提交），整句预览用 */
        @JvmStatic
        external fun highlightRimeCandidate(index: Int): Boolean

        /** 整句预览："前面\u0001选中\u0001后面"；失败返回空串 */
        @JvmStatic
        external fun getRimeCandidatePreview(): String

    /** 释放整句预览的临时会话（等于一整份额外的方案实例），onTrimMemory 时调 */
    @JvmStatic
    external fun releaseRimeCandidatePreviewSession()

        /** 释放切走后缓存的方案会话（键盘收起 / 引擎销毁前调，切回来要重新加载） */
        @JvmStatic
        external fun releaseInactiveSchemaSessions()

        /** 等部署/同步的维护线程跑完（同步是异步的，不等会打断导出） */
        @JvmStatic
        external fun waitForMaintenance(timeoutMs: Int): Boolean

        @JvmStatic
        external fun setRimeOption(option: String, value: Boolean, )
        @JvmStatic
        external fun setRimeOptionGroup(options: String, index: Int, )
        @JvmStatic
        external fun setRimeCaretPos(caretPos: Int): Boolean

        /** 当前方案的 switcher 选项：每行 name\t状态0\t状态1\t当前值(0/1) */
        @JvmStatic
        external fun getRimeSwitches(): String

        @JvmStatic
        external fun getRimeOption(option: String): Boolean

        @JvmStatic
        external fun getCurrentRimeSchema(): String

        @JvmStatic
        external fun selectRimeSchema(schemaId: String): Boolean

        @JvmStatic
        external fun selectRimeCandidate(index: Int): Boolean
        // ⚠️ 必须带 @JvmStatic：companion 里的 external fun 若不加它，native 方法会挂在
        // Companion 类上，JVM 去找 Java_..._Rime_00024Companion_xxx 而找不到 —— 运行时抛
        // UnsatisfiedLinkError（实测踩过：长按「忘记该词」一点就崩）。
        @JvmStatic
        external fun deleteRimeCandidate(index: Int): Boolean
        // ⚠️ 同样必须带 @JvmStatic（companion 里的 external fun 不带它会 UnsatisfiedLinkError）
        @JvmStatic
        external fun getRimeInput(): String

        @JvmStatic
        external fun getRimeKeycodeByName(name: String): Int

        @JvmStatic
        external fun getRimeAssociateList(key: String?): Array<String?>

        @JvmStatic
        external fun selectRimeAssociate(index: Int): Boolean

        // ---- 方案列表：librime levers / switcher API（同文输入法同款机制）----
        // 每行一条 "schema_id\t方案名"；空串表示引擎未就绪或取不到。
        @JvmStatic
        external fun getRimeAvailableSchemas(): String

        @JvmStatic
        external fun getRimeEnabledSchemas(): String

        /** ids 以 \n 分隔（空串 = 清空）。成功后需重新部署才生效。 */
        @JvmStatic
        external fun setRimeEnabledSchemas(ids: String): Boolean

        /** 引擎扫到的【全部可用】方案（含用户自行导入的万象/雾凇等）。引擎未就绪时返回空。 */
        @JvmStatic
        fun availableSchemas(): List<Pair<String, String>> =
            parseSchemaList(getRimeAvailableSchemas())

        /** 当前【生效】的启用清单（default.custom.yaml 的 schema_list 经部署合并后的结果）。 */
        @JvmStatic
        fun enabledSchemaIds(): List<String> =
            parseSchemaList(getRimeEnabledSchemas()).map { it.first }

        /** 覆盖写启用清单 —— 交给 librime 自己写 default.custom.yaml。成功后需重新部署。 */
        @JvmStatic
        fun setEnabledSchemas(ids: List<String>): Boolean =
            setRimeEnabledSchemas(ids.joinToString("\n"))

        /** "schema_id\t方案名" 每行一条 → List<Pair>（名称可能为空：已启用清单不带名字）。 */
        private fun parseSchemaList(raw: String): List<Pair<String, String>> {
            if (raw.isEmpty()) return emptyList()
            return raw.split('\n').filter { it.isNotBlank() }.map { line ->
                val tab = line.indexOf('\t')
                if (tab < 0) line.trim() to ""
                else line.substring(0, tab) to line.substring(tab + 1).trim()
            }
        }
    }
}
