package com.yuyan.inputmethod.util

import com.yuyan.imemodule.application.Launcher
import com.yuyan.imemodule.prefs.AppPrefs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream

// Rime 方案更新器（ca-x/snout 的 Android 移植）：取上游包 → 校验 → 合并，部署交给 RimeDeployUtils。
// 目标目录跟随「Rime 工作目录」设置；用户数据（*.custom.yaml / userdb / installation.yaml）不覆盖。

/** 通道：CNB 原生镜像，或把原 URL 套在镜像域名后面（反代前缀） */
private data class UpdaterRoute(val useCnb: Boolean, val prefix: String)

object SchemaUpdater {

    private const val GH_API = "https://api.github.com"
    private const val CNB_API = "https://cnb.cool"
    private const val WX_OWNER = "amzxyz"
    private const val WX_GH_REPO = "rime-wanxiang"
    private const val WX_CNB_REPO = "rime-wanxiang"
    private const val WX_GH_DICT_TAG = "dict-nightly"
    private const val WX_CNB_ROLLING_TAG = "v1.0.0"
    private const val WX_MODEL_FILE = "wanxiang-lts-zh-hans.gram"
    private const val WX_MODEL_OWNER = "amzxyz"
    private const val WX_MODEL_REPO = "RIME-LMDG"
    private const val WX_MODEL_TAG = "LTS"
    private const val WX_CNB_MODEL_TAG = "model"

    enum class Component(val label: String) {
        SCHEME("方案"),
        DICT("词库"),
        MODEL("语法模型"),
    }

    data class SchemeSpec(
        val key: String,
        val label: String,
        val owner: String,
        val repo: String,
        val schemeAsset: String,
        /** null = 词库随方案包提供 */
        val dictAsset: String? = null,
        /** GitHub 词库 release tag（null = 跟方案同一个 release） */
        val dictTag: String? = null,
        /** 词库解压目录（null = rime 根；"dicts" = 万象的 dicts/ 布局） */
        val dictDir: String? = null,
        /** 非空 = 按分支归档分发（薄荷 / 极点 / ABC） */
        val branch: String? = null,
        /** CNB 镜像仓库名（只有万象有镜像） */
        val cnbRepo: String? = null,
        /** CNB 方案用哪个 tag（null = 最新正式 tag；万象词库用滚动 tag） */
        val cnbSchemeTag: String? = null,
        val cnbDictTag: String? = null,
        /** 薄荷：只装运行时资源（照 snout 的白名单） */
        val mintWhitelist: Boolean = false,
        /** 仓库归档里按 <id>.schema.yaml 找分发目录（极点 / ABC） */
        val distributionId: String? = null,
        /** ABC 的 translator 依赖 rime-luna-pinyin 的标准词库 */
        val needsLunaDict: Boolean = false,
        /** 判定「已安装且完整」的关键文件 */
        val keyFiles: List<String> = emptyList(),
        /** 语法模型（可选，目前只有万象提供）：文件名 + 上游仓库/tag + CNB 上的 tag */
        val modelAsset: String? = null,
        val modelOwner: String? = null,
        val modelRepo: String? = null,
        val modelTag: String? = null,
        val cnbModelTag: String? = null,
    )

    private fun wx(
        key: String,
        label: String,
        schemeZip: String,
        dictZip: String,
        keyFiles: List<String>,
    ) = SchemeSpec(
        key = key,
        label = label,
        owner = WX_OWNER,
        repo = WX_GH_REPO,
        schemeAsset = schemeZip,
        dictAsset = dictZip,
        dictTag = WX_GH_DICT_TAG,
        dictDir = "dicts",
        cnbRepo = WX_CNB_REPO,
        cnbDictTag = WX_CNB_ROLLING_TAG,
        keyFiles = keyFiles,
        // 万象 schema 自带 grammar: language: wanxiang-lts-zh-hans，模型放 rime 根就生效
        modelAsset = WX_MODEL_FILE,
        modelOwner = WX_MODEL_OWNER,
        modelRepo = WX_MODEL_REPO,
        modelTag = WX_MODEL_TAG,
        cnbModelTag = WX_CNB_MODEL_TAG,
    )

    /** 方案清单（万象 11 个变体在前，其余整体在后） */
    val schemes: List<SchemeSpec> = listOf(
        wx(
            "wanxiang_base", "万象拼音 · 标准版",
            "rime-wanxiang-base.zip", "base-dicts.zip",
            listOf("wanxiang.schema.yaml"),
        ),
        wx(
            "wanxiang_flypy", "万象拼音 PRO · 小鹤辅助码",
            "rime-wanxiang-flypy-fuzhu.zip", "pro-flypy-fuzhu-dicts.zip",
            listOf("wanxiang_pro.schema.yaml"),
        ),
        wx(
            "wanxiang_moqi", "万象拼音 PRO · 墨奇辅助码",
            "rime-wanxiang-moqi-fuzhu.zip", "pro-moqi-fuzhu-dicts.zip",
            listOf("wanxiang_pro.schema.yaml"),
        ),
        wx(
            "wanxiang_zrm", "万象拼音 PRO · 自然码辅助码",
            "rime-wanxiang-zrm-fuzhu.zip", "pro-zrm-fuzhu-dicts.zip",
            listOf("wanxiang_pro.schema.yaml"),
        ),
        wx(
            "wanxiang_tiger", "万象拼音 PRO · 虎码辅助码",
            "rime-wanxiang-tiger-fuzhu.zip", "pro-tiger-fuzhu-dicts.zip",
            listOf("wanxiang_pro.schema.yaml"),
        ),
        wx(
            "wanxiang_wubi", "万象拼音 PRO · 五笔辅助码",
            "rime-wanxiang-wubi-fuzhu.zip", "pro-wubi-fuzhu-dicts.zip",
            listOf("wanxiang_pro.schema.yaml"),
        ),
        wx(
            "wanxiang_hanxin", "万象拼音 PRO · 汉心辅助码",
            "rime-wanxiang-hanxin-fuzhu.zip", "pro-hanxin-fuzhu-dicts.zip",
            listOf("wanxiang_pro.schema.yaml"),
        ),
        wx(
            "wanxiang_shouyou", "万象拼音 PRO · 首右辅助码",
            "rime-wanxiang-shouyou-fuzhu.zip", "pro-shouyou-fuzhu-dicts.zip",
            listOf("wanxiang_pro.schema.yaml"),
        ),
        wx(
            "wanxiang_shyplus", "万象拼音 PRO · 首右+辅助码",
            "rime-wanxiang-shyplus-fuzhu.zip", "pro-shyplus-fuzhu-dicts.zip",
            listOf("wanxiang_pro.schema.yaml"),
        ),
        wx(
            "wanxiang_wx", "万象拼音 PRO · 万象辅助码",
            "rime-wanxiang-wx-fuzhu.zip", "pro-wx-fuzhu-dicts.zip",
            listOf("wanxiang_pro.schema.yaml"),
        ),
        SchemeSpec(
            key = "ice",
            label = "雾凇拼音",
            owner = "iDvel",
            repo = "rime-ice",
            schemeAsset = "full.zip",
            dictAsset = "all_dicts.zip",
            dictDir = null,
            keyFiles = listOf(
                "rime_ice.schema.yaml",
                "cn_dicts/8105.dict.yaml",
                "cn_dicts/base.dict.yaml",
            ),
        ),
        SchemeSpec(
            key = "frost",
            label = "白霜拼音",
            owner = "gaboolic",
            repo = "rime-frost",
            schemeAsset = "rime-frost-schemas.zip",
            keyFiles = listOf("rime_frost.schema.yaml"),
        ),
        SchemeSpec(
            key = "mint",
            label = "薄荷输入法",
            owner = "Mintimate",
            repo = "oh-my-rime",
            schemeAsset = "oh-my-rime.zip",
            branch = "main",
            mintWhitelist = true,
            keyFiles = listOf(
                "rime_mint.schema.yaml",
                "dicts/rime_mint.chars.dict.yaml",
            ),
        ),
        SchemeSpec(
            key = "jidian",
            label = "极点五笔86",
            owner = "KyleBing",
            repo = "rime-wubi86-jidian",
            schemeAsset = "rime-wubi86-jidian.zip",
            branch = "master",
            distributionId = "wubi86_jidian",
            keyFiles = listOf("wubi86_jidian.schema.yaml", "wubi86_jidian.dict.yaml"),
        ),
        SchemeSpec(
            key = "abcm",
            label = "智能 ABC·改",
            owner = "cloudwu",
            repo = "abcm",
            schemeAsset = "abcm.zip",
            branch = "master",
            distributionId = "abcm",
            needsLunaDict = true,
            keyFiles = listOf("abcm.schema.yaml", "lua/abcm_translator.lua"),
        ),
    )

    data class Asset(
        val name: String,
        val url: String,
        val sha256: String,
        val size: Long,
        val tag: String,
        val date: String,
        /** 数据来源：cnb / github（跨源包 hash 不同，不能互相比） */
        val source: String = "",
        /** release 更新说明（破坏性更新检测用） */
        val notes: String = "",
    )

    data class Item(
        val schemeKey: String,
        val component: Component,
        val asset: Asset?,
        val localLabel: String,
        val remoteLabel: String,
        val needsUpdate: Boolean,
        val error: String? = null,
    )

    data class Plan(
        val scheme: SchemeSpec,
        val items: List<Item>,
        /** 这次会跨过的上游版本里，更新说明提到「破坏更新」的 tag（空 = 没检测到） */
        val breakingTags: List<String> = emptyList(),
    ) {
        val hasUpdatable: Boolean get() = items.any { it.needsUpdate && it.asset != null }
        val allFailed: Boolean get() = items.all { it.asset == null }
        val hasBreaking: Boolean get() = breakingTags.isNotEmpty()
    }


    fun spec(key: String): SchemeSpec = schemes.firstOrNull { it.key == key } ?: defaultSpec()

    fun currentSchemeKey(): String {
        val saved = runCatching { AppPrefs.getInstance().internal.updaterScheme.getValue() }
            .getOrDefault("")
        if (saved.isNotEmpty() && schemes.any { it.key == saved }) return saved
        return detectInstalledKey() ?: "wanxiang_flypy"
    }

    fun setScheme(key: String) {
        runCatching { AppPrefs.getInstance().internal.updaterScheme.setValue(key) }
    }

    /** 当前生效的用户目录（私有目录模式 files/rime，SD 直连 /sdcard/yuyan） */
    private fun activeDir(): File = File(RimeDirMode.resolve(Launcher.instance.context))

    /** /sdcard/yuyan：私有目录模式下的方案「源」（导入用），SD 模式时就是 activeDir */
    private fun sourceDir(): File = File(RimeWorkspace.SD_RIME_DIR)

    /** 两个目录都找：私有模式首次部署前，方案可能还只在 /sdcard/yuyan 里 */
    private fun findInstalled(path: String): File? =
        listOf(activeDir(), sourceDir()).map { File(it, path) }.firstOrNull { it.isFile }

    /** 按已装文件猜方案（私有目录 + /sdcard/yuyan 都看） */

    private fun detectInstalledKey(): String? {
        val dirs = listOf(activeDir(), sourceDir())
        val names = dirs.flatMap { it.list()?.toList() ?: emptyList() }.toHashSet()
        // 万象 PRO：辅助码写在用户根的 wanxiang_pro.custom.yaml（wanxiang_algebra:/pro/<名称>）
        if ("wanxiang_pro.schema.yaml" in names) {
            val custom = dirs.map { File(it, "wanxiang_pro.custom.yaml") }.firstOrNull { it.isFile }
            val variant = custom?.let { detectWanxiangVariant(it) }
            return if (variant != null && "wanxiang_$variant" in schemes.map { it.key }) {
                "wanxiang_$variant"
            } else "wanxiang_flypy"
        }
        return schemes.firstOrNull { s ->
            s.key != "wanxiang_base" && s.keyFiles.any { it in names }
        }?.key ?: if ("wanxiang.schema.yaml" in names) "wanxiang_base" else null
    }

    /** 从 custom.yaml 里读 wanxiang_algebra:/pro/<中文名>，映射成变体 key（读不到返回 null） */
    private fun detectWanxiangVariant(custom: File): String? {
        if (!custom.isFile) return null
        val text = runCatching { custom.readText() }.getOrNull() ?: return null
        val name = Regex("wanxiang_algebra:/pro/([^\\s#]+)").find(text)?.groupValues?.get(1) ?: return null
        return when (name.trim()) {
            "小鹤双拼", "小鹤" -> "flypy"
            "墨奇" -> "moqi"
            "自然码", "自然龙" -> "zrm"
            "虎码" -> "tiger"
            "五笔" -> "wubi"
            "汉心", "汉心龙" -> "hanxin"
            "首右" -> "shouyou"
            "首右+" -> "shyplus"
            "万象", "万象拼音" -> "wx"
            else -> null
        }
    }

    private fun defaultSpec(): SchemeSpec = schemes.first { it.key == "wanxiang_flypy" }


    /** 阻塞调用（IO 线程）。每个组件独立失败，互不影响。 */
    fun check(schemeKey: String): Plan {
        val spec = spec(schemeKey)
        val fetcher = Fetcher()
        val components = buildList {
            add(Component.SCHEME)
            if (spec.dictAsset != null) add(Component.DICT)
            if (spec.modelAsset != null) add(Component.MODEL)
        }
        val items = components.map { c ->
            runCatching { fetcher.asset(spec, c) }.fold(
                onSuccess = { a ->
                    Item(spec.key, c, a, localLabel(spec, c), remoteLabel(a), needsUpdate(spec, c, a))
                },
                onFailure = { e ->
                    val msg = (e.message ?: e.javaClass.simpleName).take(160)
                    ImeLog.d("[updater] ${spec.key} ${c.label}检查失败: $msg")
                    Item(spec.key, c, null, localLabel(spec, c), "检查失败", false, msg)
                }
            )
        }
        // 方案这次要更新时，看它跨过的上游版本说明里有没有「破坏更新」字样
        val schemeItem = items.firstOrNull { it.component == Component.SCHEME }
        val breakingTags = if (schemeItem != null && schemeItem.needsUpdate && schemeItem.asset != null) {
            runCatching { fetcher.breakingTags(spec, schemeItem.asset.tag) }
                .onFailure { ImeLog.d("[updater] ${spec.key} 破坏更新检测失败: ${it.message}") }
                .getOrDefault(emptyList())
        } else emptyList()
        if (breakingTags.isNotEmpty()) {
            ImeLog.d("[updater] ${spec.key} 更新说明含破坏更新：${breakingTags.joinToString(",")}")
        }
        return Plan(spec, items, breakingTags)
    }

        private fun routes(spec: SchemeSpec): List<UpdaterRoute> {
        val prefs = runCatching { AppPrefs.getInstance().internal }.getOrNull()
            ?: return listOf(UpdaterRoute(useCnb = false, prefix = ""))
        val mirrorOn = runCatching { prefs.updaterMirror.getValue() }.getOrDefault(true)
        val host = runCatching { prefs.updaterMirrorHost.getValue() }
            .getOrDefault(CNB_API).trim().trimEnd('/')
        val out = ArrayList<UpdaterRoute>()
        if (mirrorOn && host.isNotEmpty()) {
            if (spec.cnbRepo != null && host.contains("cnb.cool")) {
                out.add(UpdaterRoute(useCnb = true, prefix = ""))
            } else if (!host.contains("cnb.cool")) {
                // 自定义域名按反代前缀处理：<host>/https://api.github.com/...
                out.add(UpdaterRoute(useCnb = false, prefix = host))
            }
        }
        out.add(UpdaterRoute(useCnb = false, prefix = "")) // 兜底直连
        return out
    }

    private fun withPrefix(prefix: String, url: String): String =
        if (prefix.isEmpty()) url else "$prefix/$url"

    /** 自定义反代前缀（镜像域名不是 cnb.cool 时）；没开镜像或就是 CNB 时返回空 */
    private fun mirrorPrefix(): String {
        val prefs = runCatching { AppPrefs.getInstance().internal }.getOrNull()
            ?: return ""
        val on = runCatching { prefs.updaterMirror.getValue() }.getOrDefault(true)
        val host = runCatching { prefs.updaterMirrorHost.getValue() }
            .getOrDefault(CNB_API).trim().trimEnd('/')
        return if (on && host.isNotEmpty() && !host.contains("cnb.cool")) host else ""
    }

    /** 单个检查会话的缓存：方案/词库常常来自同一个 release，别请求两遍 */
    private class Fetcher {
        private val releaseLists = HashMap<String, List<JsonObject>>()
        private val cnbReleaseLists = HashMap<String, List<JsonObject>>()
        private val branchShas = HashMap<String, String>()

        fun asset(spec: SchemeSpec, c: Component): Asset {
            var lastError: Exception? = null
            for (route in SchemaUpdater.routes(spec)) {
                try {
                    return fetch(spec, c, route)
                } catch (e: Exception) {
                    lastError = e
                    val tag = if (route.useCnb) "CNB" else route.prefix.ifEmpty { "GitHub" }
                    ImeLog.d("[updater] $tag ${spec.key} ${c.label}失败: ${e.message}")
                }
            }
            throw lastError ?: IOException("上游没有可用的${c.label}文件")
        }

        private fun fetch(spec: SchemeSpec, c: Component, route: UpdaterRoute): Asset {
            if (route.useCnb) return cnbAsset(spec, c)
            val prefix = route.prefix
            if (c == Component.MODEL) {
                // 万象模型在另一个仓库（amzxyz/RIME-LMDG，tag LTS）
                val release = releaseByTag(
                    spec.modelOwner ?: throw IOException("该方案没有模型"),
                    spec.modelRepo ?: throw IOException("该方案没有模型"),
                    spec.modelTag ?: "LTS",
                    prefix
                )
                return ghFindAsset(listOf(release), spec.modelAsset!!, prefix)
            }
            val want = if (c == Component.SCHEME) spec.schemeAsset else spec.dictAsset!!
            return if (spec.branch != null) {
                branchAsset(spec.owner, spec.repo, spec.branch, spec.schemeAsset, prefix)
            } else if (spec.dictTag == null) {
                // 方案与词库同一个 release（雾凇 nightly / 白霜）
                ghFindAsset(releases(spec.owner, spec.repo, prefix), want, prefix)
            } else {
                val releases = if (c == Component.SCHEME) {
                    releases(spec.owner, spec.repo, prefix)
                } else {
                    listOf(releaseByTag(spec.owner, spec.repo, spec.dictTag, prefix))
                }
                ghFindAsset(releases, want, prefix)
            }
        }

        // —— CNB（万象官方镜像，带 SHA256） ——
        private fun cnbAsset(spec: SchemeSpec, c: Component): Asset {
            val tag = when {
                c == Component.MODEL -> spec.cnbModelTag ?: SchemaUpdater.WX_CNB_MODEL_TAG
                c == Component.DICT -> spec.cnbDictTag ?: SchemaUpdater.WX_CNB_ROLLING_TAG
                spec.cnbSchemeTag != null -> spec.cnbSchemeTag
                else -> cnbLatestTag(spec)
            }
            val release = cnbRelease(spec, tag)
            val name = when (c) {
                Component.SCHEME -> spec.schemeAsset
                Component.DICT -> spec.dictAsset!!
                Component.MODEL -> spec.modelAsset!!
            }
            return cnbFindAsset(release, name)
        }

        private fun cnbLatestTag(spec: SchemeSpec): String {
            val page = SchemaUpdater.getJson(
                "${SchemaUpdater.CNB_API}/${spec.owner}/${spec.cnbRepo}/-/git/tags?page=1",
                mapOf("Accept" to "application/vnd.cnb.web+json")
            ).jsonObject
            val tags = page["tags"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
            return tags.firstOrNull { entry ->
                val hasRelease = entry["has_release"]?.jsonPrimitive?.contentOrNull == "true"
                val name = entry["tag"]?.jsonPrimitive?.contentOrNull.orEmpty().substringAfterLast('/')
                hasRelease && name != SchemaUpdater.WX_CNB_ROLLING_TAG
            }?.let { entry -> entry["tag"]?.jsonPrimitive?.contentOrNull.orEmpty().substringAfterLast('/') }
                ?: SchemaUpdater.WX_CNB_ROLLING_TAG
        }

        private fun cnbRelease(spec: SchemeSpec, tag: String): JsonObject {
            val obj = SchemaUpdater.getJson(
                "${SchemaUpdater.CNB_API}/${spec.owner}/${spec.cnbRepo}/-/releases/tags/$tag",
                mapOf("Accept" to "application/vnd.cnb.web+json")
            ).jsonObject
            return obj["release"]?.jsonObject ?: throw IOException("CNB release 解析失败（$tag）")
        }

        private fun cnbFindAsset(release: JsonObject, name: String): Asset {
            val assets = release["assets"]?.jsonArray ?: throw IOException("release 里没有 assets")
            val a = assets.map { it.jsonObject }
                .firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull == name }
                ?: throw IOException("release 里没有 $name")
            val tag = release["tag_ref"]?.jsonPrimitive?.contentOrNull.orEmpty().substringAfterLast('/')
            return Asset(
                name = name,
                url = "${SchemaUpdater.CNB_API}" + a["path"]!!.jsonPrimitive.content,
                sha256 = a["hash_value"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                size = a["size_in_byte"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
                tag = tag,
                date = a["updated_at"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                source = "cnb",
                notes = release["body"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }

        /** CNB 的 release 列表（破坏更新检测要扫跨过的版本） */
        private fun cnbReleases(spec: SchemeSpec): List<JsonObject> {
            val key = "${spec.owner}/${spec.cnbRepo}"
            cnbReleaseLists[key]?.let { return it }
            val page = SchemaUpdater.getJson(
                "${SchemaUpdater.CNB_API}/${spec.owner}/${spec.cnbRepo}/-/releases?page=1",
                mapOf("Accept" to "application/vnd.cnb.web+json")
            ).jsonObject
            val list = page["releases"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
            cnbReleaseLists[key] = list
            return list
        }

        // —— GitHub（可选走反代前缀） ——
        private fun releases(owner: String, repo: String, prefix: String): List<JsonObject> {
            val key = "$owner/$repo|$prefix"
            releaseLists[key]?.let { return it }
            val list = SchemaUpdater.getJson(
                SchemaUpdater.withPrefix(prefix, "${SchemaUpdater.GH_API}/repos/$owner/$repo/releases?per_page=30"),
                SchemaUpdater.githubHeaders()
            ).jsonArray.map { it.jsonObject }
            releaseLists[key] = list
            return list
        }

        private fun releaseByTag(owner: String, repo: String, tag: String, prefix: String): JsonObject =
            SchemaUpdater.getJson(
                SchemaUpdater.withPrefix(prefix, "${SchemaUpdater.GH_API}/repos/$owner/$repo/releases/tags/$tag"),
                SchemaUpdater.githubHeaders()
            ).jsonObject

        private fun ghFindAsset(releases: List<JsonObject>, name: String, prefix: String): Asset {
            for (r in releases) {
                val assets = r["assets"]?.jsonArray ?: continue
                for (item in assets) {
                    val a = item.jsonObject
                    if (a["name"]?.jsonPrimitive?.contentOrNull != name) continue
                    val digest = a["digest"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    return Asset(
                        name = name,
                        url = SchemaUpdater.withPrefix(prefix, a["browser_download_url"]!!.jsonPrimitive.content),
                        sha256 = digest.removePrefix("sha256:").trim(),
                        size = a["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
                        tag = r["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        date = a["updated_at"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        source = "github",
                        notes = r["body"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    )
                }
            }
            throw IOException("GitHub releases 里没有 $name")
        }

        /** 仓库快照分发的方案：按分支头 commit 判断新旧 */
        private fun branchAsset(
            owner: String,
            repo: String,
            branch: String,
            name: String,
            prefix: String,
        ): Asset {
            val key = "$owner/$repo@$branch"
            val sha = branchShas[key] ?: run {
                val info = SchemaUpdater.getJson(
                    SchemaUpdater.withPrefix(prefix, "${SchemaUpdater.GH_API}/repos/$owner/$repo/branches/$branch"),
                    SchemaUpdater.githubHeaders()
                ).jsonObject
                val s = info["commit"]?.jsonObject?.get("sha")?.jsonPrimitive?.contentOrNull
                    ?: throw IOException("分支 $branch 取不到 commit")
                branchShas[key] = s
                s
            }
            return Asset(
                name = name,
                url = SchemaUpdater.withPrefix(prefix, "https://codeload.github.com/$owner/$repo/zip/$sha"),
                sha256 = "",
                size = 0L,
                tag = sha.take(7),
                date = "",
                source = "github",
            )
        }

        /** 本次会跨过的上游版本（本地之后、到目标 tag）里更新说明提到破坏更新的 tag；拿不到抛错（不挡更新） */
        fun breakingTags(spec: SchemeSpec, remoteTag: String): List<String> {
            if (spec.branch != null) return emptyList() // 分支归档没有 release 说明
            val local = SchemaUpdater.localVersionTag(spec)
            var lastError: Exception? = null
            for (route in SchemaUpdater.routes(spec)) {
                try {
                    val list: List<JsonObject> = if (route.useCnb) {
                        cnbReleases(spec)
                    } else {
                        releases(spec.owner, spec.repo, route.prefix)
                    }
                    val tags = ArrayList<String>()
                    for (r in list) {
                        val tag = if (route.useCnb) {
                            r["tag_ref"]?.jsonPrimitive?.contentOrNull.orEmpty().substringAfterLast('/')
                        } else {
                            r["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        }
                        if (tag.isEmpty() || tag == SchemaUpdater.WX_CNB_ROLLING_TAG) continue
                        val isTarget = remoteTag.isNotEmpty() && tag == remoteTag
                        if (!isTarget) {
                            // 比目标还新的、或没比本地新的，都不是这次会跨过的
                            if (remoteTag.isNotEmpty() && SchemaUpdater.isNewerTag(tag, remoteTag)) continue
                            if (local == null || !SchemaUpdater.isNewerTag(tag, local)) continue
                        }
                        val body = r["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (SchemaUpdater.isBreakingNote(body)) tags.add(tag)
                    }
                    return tags
                } catch (e: Exception) {
                    lastError = e
                    val name = if (route.useCnb) "CNB" else route.prefix.ifEmpty { "GitHub" }
                    ImeLog.d("[updater] $name ${spec.key} 破坏更新检测失败: ${e.message}")
                }
            }
            throw lastError ?: IOException("拿不到更新说明")
        }
    }

    private fun githubHeaders(): Map<String, String> = buildMap {
        put("Accept", "application/vnd.github+json")
        put("X-GitHub-Api-Version", "2022-11-28")
        val token = runCatching { AppPrefs.getInstance().internal.updaterGithubToken.getValue() }
            .getOrDefault("").trim()
        if (token.isNotEmpty()) put("Authorization", "Bearer $token")
    }


    private fun needsUpdate(spec: SchemeSpec, c: Component, a: Asset): Boolean {
        if (keyFileMissing(spec, c)) return true
        val local = records()[recordKey(spec, c)]
        // 模型是手工放进来的（没有记录）时，大小一致就当同一版，别为 366MB 白下一次
        if (c == Component.MODEL && local == null) {
            val f = findInstalled(spec.modelAsset.orEmpty())
            if (f != null && a.size > 0 && f.length() == a.size) return false
        }
        val rec = local ?: return true

        // ★ 时间优先：比「上游包的构建/更新时间」——换镜像、换仓库名、包被重建都不会误判
        val remoteTime = parseIsoTime(a.date)
        val localTime = parseIsoTime(
            rec["updatedAt"]?.jsonPrimitive?.contentOrNull.orEmpty()
        )
        if (remoteTime != null && localTime != null) {
            return remoteTime > localTime + 1000L
        }

        // 没有时间字段（分支归档等）→ 方案按版本号、词库/模型按内容
        val localTag = rec["tag"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val localSha = rec["sha256"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (c == Component.SCHEME && a.tag.isNotEmpty() && localTag.isNotEmpty()) {
            return isNewerTag(a.tag, localTag)
        }
        if (a.sha256.isNotEmpty() && localSha.isNotEmpty()) {
            return !localSha.equals(a.sha256, ignoreCase = true)
        }
        return a.tag != localTag || a.date != rec["updatedAt"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }

    /** 比较 vX.Y.Z 形式的 tag：远端更新返回 true；解析不了就退回「不相等即更新」 */
    private fun isNewerTag(remote: String, local: String): Boolean {
        val r = parseVersion(remote)
        val l = parseVersion(local)
        if (r == null || l == null) return remote != local
        val n = maxOf(r.size, l.size)
        for (i in 0 until n) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun parseVersion(tag: String): List<Int>? {
        val core = tag.trim().removePrefix("v").removePrefix("V")
        if (core.isEmpty()) return null
        val parts = core.split('.')
        val nums = parts.map { it.toIntOrNull() ?: return null }
        return nums
    }

    /** 上游更新说明里出现这些字样就当作破坏性更新 */
    private val BREAKING_KEYWORDS = listOf(
        "破坏更新", "破坏性更新", "破坏性变更", "破坏性", "不兼容", "breaking change", "breaking"
    )

    private fun isBreakingNote(body: String): Boolean {
        if (body.isBlank()) return false
        val lower = body.lowercase(Locale.ROOT)
        return BREAKING_KEYWORDS.any { lower.contains(it) }
    }

    /** 本机已装方案的版本号：优先方案自带的 version.txt（万象），否则上次安装记录的 tag */
    private fun localVersionTag(spec: SchemeSpec): String? {
        localSchemeVersion(spec)?.let { return it }
        val tag = records()[recordKey(spec, Component.SCHEME)]?.get("tag")
            ?.jsonPrimitive?.contentOrNull
        return tag?.takeIf { it.isNotEmpty() }
    }

    private fun keyFileMissing(spec: SchemeSpec, c: Component): Boolean {
        return when (c) {
            Component.SCHEME -> spec.keyFiles.isEmpty() ||
                spec.keyFiles.any { findInstalled(it) == null }
            Component.MODEL -> {
                val name = spec.modelAsset ?: return true
                findInstalled(name) == null
            }
            Component.DICT -> {
                // 万象：dicts/ 下必须有两个核心词库；雾凇 dict 包是 cn_dicts/
                val prefix = if (spec.dictDir != null) spec.dictDir + "/" else ""
                if (spec.key == "ice") {
                    findInstalled(prefix + "cn_dicts/base.dict.yaml") == null
                } else {
                    findInstalled(prefix + "jichu.pro.dict.yaml") == null &&
                        findInstalled(prefix + "jichu.dict.yaml") == null
                }
            }
        }
    }


    private fun localLabel(spec: SchemeSpec, c: Component): String {
        if (c == Component.MODEL) {
            val f = findInstalled(spec.modelAsset.orEmpty())
            if (f == null) return "未安装（可选，约 366MB）"
            val mb = f.length() / 1024 / 1024
            val upstream = upstreamTimeLabel(records()[recordKey(spec, c)])
            return if (upstream != null) "$mb MB（上游 $upstream）" else "$mb MB"
        }
        val rec = records()[recordKey(spec, c)]
        val ver = if (c == Component.SCHEME) localSchemeVersion(spec) else null
        val upstream = upstreamTimeLabel(rec)
        return when {
            ver != null && upstream != null -> "$ver（上游 $upstream）"
            ver != null -> ver
            upstream != null -> "上游 $upstream"
            else -> "未记录"
        }
    }

    /** 记录里的上游构建时间 → "yyyy-MM-dd HH:mm"（本地时区） */
    private fun upstreamTimeLabel(rec: JsonObject?): String? {
        val iso = rec?.get("updatedAt")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() } ?: return null
        val ms = parseIsoTime(iso) ?: return null
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
    }

    /** 上游自带 version.txt 的（万象）直接读；其它方案拿不到可靠版本号，只显示记录 */
    private fun localSchemeVersion(spec: SchemeSpec): String? {
        if (!spec.key.startsWith("wanxiang")) return null
        return runCatching {
            findInstalled("version.txt")?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun remoteLabel(a: Asset): String {
        // 和「本地」一栏统一成本地时间（之前这里直接截 UTC 字符串，会出现 23:36 vs 15:36）
        val date = parseIsoTime(a.date)
            ?.let { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(it)) }
            ?: a.date.replace("T", " ").take(16)
        return when {
            a.tag.isNotEmpty() && date.isNotEmpty() -> "${a.tag}（$date）"
            a.tag.isNotEmpty() -> a.tag
            date.isNotEmpty() -> date
            else -> "上游最新"
        }
    }

    /** 本机是否已装该方案的语法模型（UI 用来决定默认勾选） */
    fun modelExists(schemeKey: String): Boolean {
        val name = spec(schemeKey).modelAsset ?: return false
        return findInstalled(name) != null
    }

    /** 设置页摘要：当前方案 + 上次更新时间 */
    fun summary(): String {
        val spec = spec(currentSchemeKey())
        val ver = localSchemeVersion(spec)
        val upstream = upstreamTimeLabel(records()[recordKey(spec, Component.SCHEME)])
        return buildString {
            append(spec.label)
            if (ver != null) append(" | ").append(ver)
            if (upstream != null) append(" | 上游 ").append(upstream)
        }
    }


    private fun cacheDir(): File =
        File(Launcher.instance.context.cacheDir, "schema_updater").apply { mkdirs() }

    /** 目标目录里合并/改名用的临时产物（合并中途被打断会留下 .new）。 */
    private fun purgeTargetTemps(target: File) {
        val now = System.currentTimeMillis()
        target.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".new") && now - f.lastModified() > 10 * 60_000L) f.delete()
        }
    }

    /** 清掉上次中断留下的 .part / 旧包 / 解压残渣（10 分钟内的不动，避免撞上正在进行的更新）。 */
    private fun purgeStaleCache(cache: File, keep: File? = null) {
        val now = System.currentTimeMillis()
        cache.listFiles()?.forEach { f ->
            if (keep != null && f.name == keep.name) return@forEach
            val stale = f.isDirectory || f.name.endsWith(".part") || f.name.endsWith(".zip")
            if (stale && now - f.lastModified() > 10 * 60_000L) f.deleteRecursively()
        }
    }

    /** 下载并合并一个组件（阻塞，IO 线程）。onStage 的进度负数表示不确定。 */
    fun applyItem(item: Item, onStage: (String, Int) -> Unit): String {
        val spec = spec(item.schemeKey)
        val a = item.asset ?: throw IOException("没有可下载的文件")
        val target = targetDir(spec, item.component)
        if (!target.isDirectory && !target.mkdirs()) {
            throw IOException("无法创建目录 ${target.absolutePath}（检查文件访问权限）")
        }
        val cache = cacheDir()
        purgeStaleCache(cache)
        purgeTargetTemps(target)
        val zip = File(cache, a.name)

        // 大文件（模型 366MB）先确认空间：cache 一份 + 目标一份
        if (item.component == Component.MODEL) {
            val needMb = (a.size / 1024 / 1024) * 2 + 200
            val freeCache = runCatching {
                android.os.StatFs(cache.absolutePath).availableBytes / 1024 / 1024
            }.getOrDefault(-1L)
            val freeTarget = runCatching {
                android.os.StatFs(target.absolutePath).availableBytes / 1024 / 1024
            }.getOrDefault(-1L)
            if ((freeCache in 0 until needMb) || (freeTarget in 0 until needMb)) {
                throw IOException("存储不足：语法模型约 ${a.size / 1024 / 1024}MB，" +
                    "需要缓存与目标各一份（约 ${needMb}MB 可用），当前 缓存 ${freeCache}MB / 目标 ${freeTarget}MB")
            }
        }

        onStage("下载 ${a.name}", 0)
        download(a, zip) { done, total ->
            val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else -1
            onStage("下载 ${a.name}（${done / 1024 / 1024}MB）", pct)
        }

        onStage("校验 ${a.name}", 100)
        val sha = sha256(zip)
        if (a.sha256.isNotEmpty() && !sha.equals(a.sha256, ignoreCase = true)) {
            zip.delete()
            File(cache, a.name + ".part").delete()
            throw IOException("SHA256 校验失败：下载不完整或被篡改，已丢弃")
        }

        // 模型是单个 .gram 文件，不走解压合并
        if (item.component == Component.MODEL) {
            onStage("安装 ${a.name}", 100)
            val dest = File(target, a.name)
            val tmp = File(target, a.name + ".new")
            zip.copyTo(tmp, overwrite = true)
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            zip.delete()
            parseIsoTime(a.date)?.let { dest.setLastModified(it) }
            saveRecord(spec, item.component, a, sha)
            ImeLog.d("[updater] ${spec.key} 模型已安装：${dest.absolutePath}（${dest.length() / 1024 / 1024}MB）")
            return "语法模型：已安装 ${dest.length() / 1024 / 1024}MB（${a.tag}）"
        }

        onStage("解压 ${a.name}", 100)
        val staging = File(cache, "staging-${item.component.name.lowercase()}").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            unzip(zip, staging)
            var root = stripSingleWrapper(staging)
            if (item.component == Component.SCHEME) {
                root = prepareScheme(spec, root, target, onStage)
            }
            val count = mergeInto(root, target)
            saveRecord(spec, item.component, a, sha)
            ImeLog.d("[updater] ${spec.key} ${item.component.label}更新完成：$count 个文件，${a.name} ${a.tag}")
            return "${item.component.label}：已更新 $count 个文件（${a.tag.ifEmpty { a.name }}）"
        } finally {
            staging.deleteRecursively()
            zip.delete()
            purgeStaleCache(cache)
            if (cache.listFiles()?.isEmpty() == true) cache.delete()
        }
    }

    private fun targetDir(spec: SchemeSpec, c: Component): File = when {
        c == Component.SCHEME || c == Component.MODEL -> activeDir()
        spec.dictDir != null -> File(activeDir(), spec.dictDir)
        else -> activeDir()
    }

    /** 方案包合并前的整形（薄荷白名单 / 极点·ABC 取分发目录）。 */
    private fun prepareScheme(
        spec: SchemeSpec,
        stagedRoot: File,
        target: File,
        onStage: (String, Int) -> Unit,
    ): File {
        if (spec.distributionId != null) {
            val dir = findDistribution(stagedRoot, spec.distributionId)
                ?: throw IOException("上游归档里找不到 ${spec.distributionId}.schema.yaml")
            val filtered = File(stagedRoot, ".distribution")
            filtered.mkdirs()
            stageDistribution(dir, filtered)
            if (spec.needsLunaDict && !File(target, "luna_pinyin.dict.yaml").isFile) {
                onStage("补齐 luna_pinyin 词库", 100)
                fetchLunaDict(filtered)
            }
            return filtered
        }
        if (spec.mintWhitelist) {
            val keep = mintKeepSet()
            stagedRoot.listFiles()?.forEach { f ->
                if (f.name !in keep) f.deleteRecursively()
            }
        }
        return stagedRoot
    }

    private fun mintKeepSet(): Set<String> = setOf(
        "dicts", "lua", "opencc",
        "default.yaml", "symbols.yaml", "rime.lua",
        "rime_mint.schema.yaml", "rime_mint.dict.yaml", "rime_mint_flypy.schema.yaml",
        "double_pinyin.schema.yaml", "double_pinyin_abc.schema.yaml",
        "double_pinyin_flypy.schema.yaml", "double_pinyin_mspy.schema.yaml",
        "double_pinyin_sogou.schema.yaml", "double_pinyin_ziguang.schema.yaml",
        "melt_eng.dict.yaml", "melt_eng.schema.yaml",
        "radical_pinyin.dict.yaml", "radical_pinyin.schema.yaml",
        "radical_pinyin_flypy.schema.yaml",
        "stroke.dict.yaml", "stroke.schema.yaml",
        "t9.schema.yaml", "terra_pinyin.dict.yaml", "terra_pinyin.schema.yaml",
        "terra_symbols.yaml", "wubi86_jidian.dict.yaml", "wubi86_jidian.schema.yaml",
        "wubi98_mint.dict.yaml", "wubi98_mint.schema.yaml",
    )

    private fun findDistribution(root: File, schemaId: String): File? {
        val direct = File(root, "$schemaId.schema.yaml")
        if (direct.isFile) return root
        root.listFiles()?.filter { it.isDirectory }?.forEach { child ->
            val found = findDistribution(child, schemaId)
            if (found != null) return found
        }
        return null
    }

    /** 照 snout 的 stage_distribution：只要 yaml（不含 .custom.yaml）和 lua/ */
    private fun stageDistribution(src: File, dst: File) {
        src.listFiles()?.forEach { f ->
            when {
                f.isFile && !f.name.endsWith(".custom.yaml") &&
                    (f.name.endsWith(".yaml") || f.name.endsWith(".ico")) ->
                    f.copyTo(File(dst, f.name), overwrite = true)
                f.isDirectory && f.name == "lua" -> f.copyRecursively(File(dst, "lua"), overwrite = true)
            }
        }
    }

    /** ABC 的 translator 挂 luna_pinyin；缺了就从 rime/rime-luna-pinyin 主分支补一份 */
    private fun fetchLunaDict(dst: File) {
        val prefix = mirrorPrefix()
        val info = getJson(
            withPrefix(prefix, "$GH_API/repos/rime/rime-luna-pinyin/branches/master"),
            githubHeaders()
        ).jsonObject
        val sha = info["commit"]?.jsonObject?.get("sha")?.jsonPrimitive?.contentOrNull
            ?: throw IOException("取不到 rime-luna-pinyin 的 commit")
        val cache = cacheDir()
        val zip = File(cache, "luna-pinyin.zip")
        download(
            Asset(
                name = "luna-pinyin.zip",
                url = withPrefix(prefix, "https://codeload.github.com/rime/rime-luna-pinyin/zip/$sha"),
                sha256 = "", size = 0L, tag = sha.take(7), date = "",
            ),
            zip
        ) { _, _ -> }
        val tmp = File(cache, "staging-luna").apply { deleteRecursively(); mkdirs() }
        try {
            unzip(zip, tmp)
            val file = findFile(tmp, "luna_pinyin.dict.yaml")
                ?: throw IOException("luna-pinyin 归档里没有 luna_pinyin.dict.yaml")
            file.copyTo(File(dst, "luna_pinyin.dict.yaml"), overwrite = true)
        } finally {
            tmp.deleteRecursively()
            zip.delete()
        }
    }

    private fun findFile(root: File, name: String): File? {
        val direct = File(root, name)
        if (direct.isFile) return direct
        root.listFiles()?.filter { it.isDirectory }?.forEach { child ->
            val found = findFile(child, name)
            if (found != null) return found
        }
        return null
    }

    private fun download(a: Asset, dest: File, onProgress: (Long, Long) -> Unit) {
        val part = File(dest.parentFile, dest.name + ".part")
        var existing = if (part.isFile) part.length() else 0L
        val headers = if (existing > 0) mapOf("Range" to "bytes=$existing-") else emptyMap()
        val conn = open(a.url, headers)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code 下载失败（${a.url}）")
            if (code == 200) existing = 0L // 服务器不支持断点续传，重下
            val total = if (a.size > 0) a.size
            else conn.getHeaderField("Content-Length")?.toLongOrNull()?.let { it + existing } ?: 0L
            var done = existing
            onProgress(done, total)
            conn.inputStream.use { input ->
                FileOutputStream(part, existing > 0).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                    out.flush()
                }
            }
        } finally {
            conn.disconnect()
        }
        if (!part.renameTo(dest)) {
            part.copyTo(dest, overwrite = true)
            part.delete()
        }
    }

    /** 手动跟随跳转（CNB/GitHub/codeload 都会 302 到对象存储） */
    private fun open(url: String, headers: Map<String, String>): HttpURLConnection {
        var current = url
        repeat(6) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("User-Agent", "yuyan-ime-updater")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrEmpty()) throw IOException("跳转缺少 Location")
                current = URL(URL(current), loc).toString()
            } else {
                return conn
            }
        }
        throw IOException("跳转次数过多：$url")
    }

    private fun getJson(url: String, headers: Map<String, String>): JsonElement {
        val conn = open(url, headers)
        try {
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException(describeHttpError(conn, code, text))
            }
            return Json.parseToJsonElement(text)
        } finally {
            conn.disconnect()
        }
    }

    /** 403/429 说清楚原因：匿名 API 60 次/小时按出口 IP 算，共享出口很容易被吃光。 */
    private fun describeHttpError(conn: HttpURLConnection, code: Int, body: String): String {
        val remaining = conn.getHeaderField("X-RateLimit-Remaining")?.trim()
        val reset = conn.getHeaderField("X-RateLimit-Reset")?.trim()?.toLongOrNull()
        val resetAt = reset?.let {
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it * 1000))
        }
        val noToken = runCatching {
            AppPrefs.getInstance().internal.updaterGithubToken.getValue()
        }.getOrDefault("").isBlank()
        return when {
            code == 401 -> "GitHub Token 无效或过期（HTTP 401），请在「更新源」里重新填写"
            code == 403 && body.contains("rate limit", ignoreCase = true) ->
                "GitHub API 配额用尽（匿名只允许 60 次/小时，按出口 IP 计算" +
                    (if (noToken) "，你的代理出口 IP 可能已被别人用光" else "，已填 Token 上限 5000 次/小时") +
                    (resetAt?.let { "，约 $it 恢复" } ?: "") +
                    "）。可改用镜像加速、填 GitHub Token，或稍后重试"
            code == 403 ->
                "GitHub 拒绝访问（HTTP 403）：可能是代理/网络策略，或该 IP 被限制；" +
                    "浏览器能打开网页不代表 API 可用"
            code == 429 -> "请求过于频繁（HTTP 429）" + (resetAt?.let { "，约 $it 恢复" } ?: "")
            code == 404 -> "接口不存在（HTTP 404）"
            else -> "HTTP $code"
        }
    }


    private fun unzip(zip: File, dest: File) {
        val root = dest.canonicalPath
        ZipInputStream(BufferedInputStream(zip.inputStream())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (name.startsWith("__MACOSX/") || name.contains("../")) {
                    zis.closeEntry()
                    continue
                }
                val out = File(dest, name)
                if (!out.canonicalPath.startsWith(root + File.separator) && out.canonicalPath != root) {
                    throw IOException("压缩包内有非法路径：$name")
                }
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { fos -> zis.copyTo(fos, 64 * 1024) }
                    // 保留包内文件的原始修改时间（不是下载时间）：用户看目录时间才有意义
                    if (entry.time > 0) out.setLastModified(entry.time)
                }
                zis.closeEntry()
            }
        }
    }

    /** 整包只有一层目录时剥掉（CNB 词库包、分支归档都是这种包法）。 */
    private fun stripSingleWrapper(staging: File): File {
        val children = staging.listFiles() ?: return staging
        if (children.size != 1 || !children[0].isDirectory) return staging
        return children[0]
    }


    private fun mergeInto(src: File, dst: File, rel: String = ""): Int {
        var count = 0
        src.listFiles()?.forEach { f ->
            val r = if (rel.isEmpty()) f.name else "$rel/${f.name}"
            if (f.isDirectory) {
                if (r == "build" || r == "sync" || r == "userdb") return@forEach
                count += mergeInto(f, dst, r)
                return@forEach
            }
            if (skipFile(r)) return@forEach
            val dest = File(dst, r)
            // 用户数据：目标已存在就不动（和 snout 的默认排除规则一致）
            if (dest.isFile && isProtected(r)) return@forEach
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, dest.name + ".new")
            f.copyTo(tmp, overwrite = true)
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            // 落盘后把「包内原始时间」写回目标文件
            if (f.lastModified() > 0) dest.setLastModified(f.lastModified())
            count++
        }
        return count
    }

    private fun skipFile(rel: String): Boolean {
        val name = rel.substringAfterLast('/')
        if (name.isEmpty()) return true
        if (name == ".distribution") return true
        if (name.endsWith(".md", true) || name.endsWith(".jpg", true) ||
            name.endsWith(".png", true) || name.endsWith(".zip", true) ||
            name.endsWith(".ico", true) ||
            name in setOf("weasel.yaml", "squirrel.yaml", "ibus_rime.yaml") ||
            name.startsWith("LICENSE") ||
            name == ".DS_Store" || name == ".gitignore"
        ) return true
        // custom/ 里的是「方案切换模板」，语燕的导入会把 custom/*.yaml 提升到根目录，
        // 复制模板会把用户配置换成上游默认（自然码/直接辅助）。
        if (rel.startsWith("custom/") && name.endsWith(".custom.yaml")) return true
        return false
    }

    private fun isProtected(rel: String): Boolean {
        val name = rel.substringAfterLast('/')
        if (name.endsWith(".custom.yaml")) return true
        if (name in setOf(
                "user.yaml", "installation.yaml", "custom_phrase.txt", "default.yaml",
                // 极点五笔的用户词库模板：用户自己往里加词，不能覆盖
                "wubi86_jidian_user.dict.yaml", "wubi86_jidian_user_hamster.dict.yaml",
            )
        ) return true
        // 只认带点的 .userdb 产物，避免误伤 lua/wanxiang/userdb.lua
        return name.contains(".userdb")
    }


    /** 记录按安装目录分开存：切到 SD 模式时不能拿私有目录那次安装的记录比对 */
    private fun recordKey(spec: SchemeSpec, c: Component): String {
        val dir = if (RimeDirMode.isActiveSdCard(Launcher.instance.context)) "sdcard" else "private"
        return "${spec.key}.${c.name.lowercase()}@$dir"
    }

    private fun recordsFile(): File =
        File(Launcher.instance.context.filesDir, "schema_updater/records.json")

    private fun records(): Map<String, JsonObject> {
        val f = recordsFile()
        if (!f.isFile) return emptyMap()
        return runCatching {
            Json.parseToJsonElement(f.readText()).jsonObject.mapValues { it.value.jsonObject }
        }.getOrDefault(emptyMap())
    }

    private fun saveRecord(spec: SchemeSpec, c: Component, a: Asset, sha: String) {
        val all = records().toMutableMap()
        all[recordKey(spec, c)] = buildJsonObject {
            put("scheme", spec.key)
            put("name", a.name)
            put("source", a.source)
            put("tag", a.tag)
            put("updatedAt", a.date)
            put("sha256", sha)
            put(
                "appliedAt",
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
            )
        }
        val f = recordsFile()
        f.parentFile?.mkdirs()
        val json = Json { prettyPrint = true }
        f.writeText(json.encodeToString(JsonElement.serializer(), JsonObject(all)))
    }

    /** "2026-12-09T15:06:46Z" → 毫秒（用于把模型文件的 mtime 设成上游构建时间） */
    private fun parseIsoTime(iso: String): Long? = runCatching {
        if (iso.length < 19) return@runCatching null
        // 只取 "yyyy-MM-ddTHH:mm:ss"（UTC），不用 'X' 模式 —— 那个在 API 23 上会抛异常
        val core = iso.substring(0, 19)
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        var time = fmt.parse(core)?.time ?: return@runCatching null
        // CNB/GitHub 一般是 Z；若带 ±hh:mm 偏移就换算成 UTC
        Regex("([+-])(\\d{2}):(\\d{2})$").find(iso.trim())?.let { m ->
            val sign = if (m.groupValues[1] == "+") 1 else -1
            val offsetMin = sign * (m.groupValues[2].toInt() * 60 + m.groupValues[3].toInt())
            time -= offsetMin * 60_000L
        }
        time
    }.getOrNull()

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input: InputStream ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
