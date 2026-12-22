// yuyan_bridge.cc
// 语燕输入法 Rime 引擎桥接层实现
//
// 基于 librime 1.17 标准 API（rime_get_api），附加：
//  - 大分页模拟（兼容旧引擎 setRimePageSize 语义）
//  - 联想词（反查词根 + 词典预测式查询）
//  - 部署 / 用户数据同步
#include "yuyan_bridge.h"

#include <rime_api.h>
// levers 模块（custom_settings / switcher_settings）：方案列表与启用清单的官方接口，
// 同文输入法 librime_jni/levers.cc 用的就是这套。
#include <rime_levers_api.h>
// 整句预览要读 Composition 内部各段（C API 的 get_candidate_preview 对未选中段
// 只返回原始输入），所以直接用 C++ 的 Service/Context。
#include <rime/candidate.h>
#include <rime/composition.h>
#include <rime/context.h>
#include <rime/deployer.h>
#include <rime/service.h>

// 强制链接 librime-lua / librime-octagram 的模块注册对象：
// RIME_REGISTER_MODULE 生成的 rime_require_module_* 符号必须被引用，
// 否则静态库的无引用对象被链接器丢弃，lua_processor/lua_translator/
// lua_filter/grammar 等组件无法注册（万象的 lua 流水线会全部失效）。
// 注意：这些符号是 C++ 链接（宏在 C++ 单元展开），不能用 extern "C"。
void rime_require_module_lua();
void rime_require_module_grammar();
void rime_require_module_octagram();
__attribute__((used)) static const void* const kForceLinkModules[] = {
    (const void*)(void (*)(void))&rime_require_module_lua,
    (const void*)(void (*)(void))&rime_require_module_grammar,
    (const void*)(void (*)(void))&rime_require_module_octagram,
};

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstring>
#include <malloc.h>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <thread>
#include <vector>
#include <sys/stat.h>

#include <rime/config.h>
#include <rime/context.h>
#include <rime/schema.h>
#include <rime/service.h>
#include <rime/key_table.h>
#include <rime/dict/dictionary.h>
#include <rime/dict/reverse_lookup_dictionary.h>

#include <cstdarg>

namespace yuyan {

bool g_debug_log = false;

void DebugLog(const char* fmt, ...) {
  if (!g_debug_log) return;
  va_list ap;
  va_start(ap, fmt);
  FILE* f = fopen("/sdcard/yuyan/ime.log", "a");
  if (f) {
    vfprintf(f, fmt, ap);
    fclose(f);
  }
#if !defined(__ANDROID__)
  // host 测试工具没有 /sdcard/yuyan，同步打到 stderr 方便验证
  vfprintf(stderr, fmt, ap);
#endif
  va_end(ap);
}

namespace {


std::mutex g_mutex;

#if defined(__ANDROID__)
// mallopt 在 NDK 头里是 API 26 才声明的，而本库 minSdk 23；用弱符号引用：
// 26+ 解析到 libc 实现，23~25 上是 nullptr（跳过，行为等同于没优化）。
extern "C" int mallopt(int option, int value) __attribute__((weak));
#ifndef M_PURGE
#define M_PURGE (-1001)
#endif
#endif

// 把 malloc 里已经空闲的页还给系统。部署（full_check 编译方案）会短时间内吃掉上百 MB，
// 之后即使释放，分配器也常把这些页留在自己的缓存里 —— Native Heap private dirty 会一直虚高。
// Scudo 用 mallopt(M_PURGE) 清空缓存；老平台没有该选项时返回失败，无害。
void PurgeNativeHeap() {
#if defined(__ANDROID__)
  // 注意：声明在匿名命名空间里，这里不能写 ::mallopt（全局没有这个名字）
  if (mallopt) mallopt(M_PURGE, 0);
#endif
}

// 联想词用到的反查词典/词典缓存。创建 + Load 开销极大（pinyin.table.bin 68MB），
// 且整个过程持着 g_mutex；此前每次调用都重建，于是光标一变
// （含系统返回手势转场时的聚焦变化）就把主线程卡住数秒，
// 表现为「侧滑返回失效」。这里按方案词典名缓存，方案不变即复用。
std::string g_assoc_dict_name;
std::unique_ptr<rime::ReverseLookupDictionary> g_assoc_rev;
std::unique_ptr<rime::Dictionary> g_assoc_dict;

void ResetAssociateCache() {
  g_assoc_rev.reset();
  g_assoc_dict.reset();
  g_assoc_dict_name.clear();
}

RimeApi* rime() {
  static RimeApi* api = rime_get_api();
  return api;
}

// ---- 方案列表：librime levers / switcher API（同文输入法同款机制）----
//
// 方案清单不该由 App 写死，也不该由 App 手写 default.custom.yaml。
// librime 的 levers 是独立模块（RIME_REGISTER_CUSTOM_MODULE(levers)），
// 用 rime_get_api()->find_module("levers") 取到，官方接口：
//   switcher_settings_init() + load_settings()  → 读 default.custom.yaml 的 schema_list
//   get_available_schema_list()  → 引擎扫到的全部可用方案（含用户自行导入的）
//   get_selected_schema_list()   → 当前生效的启用清单
//   select_schemas() + save_settings() → 由 librime 自己把清单写回 default.custom.yaml
// 同文输入法的方案管理（SchemaListFragment）就是这么实现，见其 librime_jni/levers.cc。
RimeLeversApi* LeversApi() {
  static RimeLeversApi* api = []() -> RimeLeversApi* {
    RimeApi* r = rime();
    if (!r || !r->find_module) return nullptr;
    RimeModule* module = r->find_module("levers");
    return module ? reinterpret_cast<RimeLeversApi*>(module->get_api()) : nullptr;
  }();
  return api;
}

// SwitcherSettings 的 RAII 包装：构造时 init + load_settings，析构时 destroy。
// 必须在引擎 Startup（setup + initialize）之后调用 —— user_data_dir 由 traits 决定。
class SwitcherScope {
 public:
  SwitcherScope() {
    levers_ = LeversApi();
    if (!levers_ || !levers_->switcher_settings_init) return;
    settings_ = levers_->switcher_settings_init();
    if (settings_ && levers_->load_settings &&
        !levers_->load_settings(reinterpret_cast<RimeCustomSettings*>(settings_))) {
      // 不致命：首次运行、default.custom.yaml 还不存在时会失败。
      DebugLog("[schemas] load_settings 失败（首次运行可忽略）\n");
    }
  }
  ~SwitcherScope() {
    if (levers_ && settings_ && levers_->custom_settings_destroy) {
      levers_->custom_settings_destroy(
          reinterpret_cast<RimeCustomSettings*>(settings_));
    }
  }
  SwitcherScope(const SwitcherScope&) = delete;
  SwitcherScope& operator=(const SwitcherScope&) = delete;

  bool ok() const { return levers_ && settings_; }

  // available=true 取「全部可用」，false 取「当前启用」
  std::vector<std::pair<std::string, std::string>> List(bool available) {
    std::vector<std::pair<std::string, std::string>> out;
    if (!ok()) return out;
    RimeSchemaList list{};
    Bool got = available ? levers_->get_available_schema_list(settings_, &list)
                         : levers_->get_selected_schema_list(settings_, &list);
    if (!got) return out;
    for (size_t i = 0; i < list.size; ++i) {
      const RimeSchemaListItem& item = list.list[i];
      out.emplace_back(item.schema_id ? item.schema_id : "",
                       item.name ? item.name : "");
    }
    if (levers_->schema_list_destroy) levers_->schema_list_destroy(&list);
    return out;
  }

  // 覆盖写启用清单并落盘（librime 自己维护 default.custom.yaml 的格式与生成头注释）
  bool Select(const std::vector<std::string>& ids) {
    if (!ok() || !levers_->select_schemas || !levers_->save_settings) return false;
    std::vector<const char*> ptrs;
    ptrs.reserve(ids.size());
    for (const auto& id : ids) ptrs.push_back(id.c_str());
    if (!levers_->select_schemas(settings_, ptrs.data(),
                                 static_cast<int>(ptrs.size()))) {
      return false;
    }
    // save_settings 才真正落盘 —— 必须调用（同文 selectSchemas 里也是这么写的）
    return levers_->save_settings(
               reinterpret_cast<RimeCustomSettings*>(settings_)) != 0;
  }

 private:
  RimeLeversApi* levers_ = nullptr;
  RimeSwitcherSettings* settings_ = nullptr;
};

// 输出格式：每行 "schema_id\t方案名"（沿用 GetSwitches 的制表符约定）
std::string FormatSchemaList(
    const std::vector<std::pair<std::string, std::string>>& items) {
  std::string out;
  for (const auto& item : items) {
    out += item.first;
    out += '\t';
    out += item.second;
    out += '\n';
  }
  return out;
}

// 词根反查结果按空格拆分（多音字多个读音）
std::vector<std::string> SplitWords(const std::string& s) {
  std::vector<std::string> out;
  std::string cur;
  for (char c : s) {
    if (c == ' ' || c == '\t' || c == ',') {
      if (!cur.empty()) out.push_back(cur);
      cur.clear();
    } else {
      cur.push_back(c);
    }
  }
  if (!cur.empty()) out.push_back(cur);
  return out;
}

// 声调/附加符号归一化：hào → hao、lǜ → lv（反查读音转为拼写前缀查询）
std::string NormalizeSpelling(const std::string& s) {
  static const std::pair<const char*, const char*> kMap[] = {
      {"ā", "a"}, {"á", "a"}, {"ǎ", "a"}, {"à", "a"}, {"ē", "e"}, {"é", "e"},
      {"ě", "e"}, {"è", "e"}, {"ī", "i"}, {"í", "i"}, {"ǐ", "i"}, {"ì", "i"},
      {"ō", "o"}, {"ó", "o"}, {"ǒ", "o"}, {"ò", "o"}, {"ū", "u"}, {"ú", "u"},
      {"ǔ", "u"}, {"ù", "u"}, {"ǖ", "v"}, {"ǘ", "v"}, {"ǚ", "v"}, {"ǜ", "v"},
      {"ü", "v"}, {"ń", "n"}, {"ň", "n"}, {"ǹ", "n"}, {"ḿ", "m"},
  };
  std::string out;
  size_t i = 0;
  while (i < s.size()) {
    bool matched = false;
    for (const auto& p : kMap) {
      size_t len = strlen(p.first);
      if (s.compare(i, len, p.first) == 0) {
        out += p.second;
        i += len;
        matched = true;
        break;
      }
    }
    if (matched) continue;
    unsigned char c = static_cast<unsigned char>(s[i]);
    // 去掉组合声调符号（U+0304/U+0301/U+030C/U+0300）
    if (c == 0xCC && i + 1 < s.size() &&
        (s[i + 1] == 0x84 || s[i + 1] == 0x81 || s[i + 1] == 0x8C ||
         s[i + 1] == 0x80)) {
      i += 2;
      continue;
    }
    if (c >= '1' && c <= '5') {  // 数字声调
      i++;
      continue;
    }
    out.push_back(static_cast<char>(c));
    i++;
  }
  return out;
}

// 取字符串最后一个 UTF-8 字符
std::string LastUtf8Char(const std::string& s) {
  if (s.empty()) return "";
  size_t i = s.size() - 1;
  while (i > 0 && (static_cast<unsigned char>(s[i]) & 0xC0) == 0x80) --i;
  return s.substr(i);
}

std::string EscapeKeySequence(const std::string& key) {
  std::string out;
  for (char c : key) {
    if (c == '{' || c == '}' || c == '\\') out.push_back('\\');
    out.push_back(c);
  }
  return out;
}

// 读一个会话里现有的开关（context options）。
std::map<std::string, bool> ReadSessionOptions(unsigned long session_id) {
  std::map<std::string, bool> out;
  if (!session_id) return out;
  auto session = rime::Service::instance().GetSession(session_id);
  if (!session) return out;
  rime::Context* ctx = session->context();
  if (ctx) out = ctx->options();
  return out;
}

// 遍历 schema switches 里的开关名（name: 单开关 / options: 开关组成员）；fn(name, has_reset)
template <typename Fn>
void ForEachSwitchOption(rime::Schema* schema, Fn fn) {
  if (!schema || !schema->config()) return;
  rime::an<rime::ConfigList> list = schema->config()->GetList("switches");
  if (!list) return;
  for (size_t i = 0; i < list->size(); ++i) {
    rime::an<rime::ConfigMap> item =
        rime::As<rime::ConfigMap>(list->GetAt(i));
    if (!item) continue;
    int rv = -1;
    rime::an<rime::ConfigValue> reset =
        rime::As<rime::ConfigValue>(item->Get("reset"));
    const bool has_reset = reset && reset->GetInt(&rv) && rv >= 0;
    rime::an<rime::ConfigValue> name =
        rime::As<rime::ConfigValue>(item->Get("name"));
    if (name && !name->str().empty()) fn(name->str(), has_reset);
    rime::an<rime::ConfigList> opts =
        rime::As<rime::ConfigList>(item->Get("options"));
    if (opts) {
      for (size_t k = 0; k < opts->size(); ++k) {
        rime::an<rime::ConfigValue> v =
            rime::As<rime::ConfigValue>(opts->GetAt(k));
        if (v && !v->str().empty()) fn(v->str(), has_reset);
      }
    }
  }
}

// 把旧会话的开关应用到新会话：带 reset 的与 '_' 临时选项不搬（同 librime 换方案语义）。
void ApplyOptionsToSession(unsigned long session_id,
                           const std::map<std::string, bool>& options) {
  if (!session_id || options.empty()) return;
  auto session = rime::Service::instance().GetSession(session_id);
  if (!session) return;
  rime::Context* ctx = session->context();
  if (!ctx) return;
  std::set<std::string> reset_opts;
  ForEachSwitchOption(session->schema(), [&](const std::string& n, bool has_reset) {
    if (has_reset) reset_opts.insert(n);
  });
  for (const auto& kv : options) {
    if (kv.first.empty() || kv.first[0] == '_') continue;
    if (reset_opts.count(kv.first)) continue;
    ctx->set_option(kv.first, kv.second);
  }
}

// 换新会话时把旧会话的开关带过去（librime 同会话换方案时 context options 是保留的）。
void CarryOverOptions(unsigned long from_id, unsigned long to_id) {
  ApplyOptionsToSession(to_id, ReadSessionOptions(from_id));
}

// 开关面板改过的 switches 成员写进 user.yaml 的 var/option/<name> 并记进内存 map，
// 会话/引擎重建后可回填（万象「弹出预测」user_predict_post 靠这个）。
void AutoSaveOptionLocked(unsigned long session_id,
                          const std::string& name,
                          bool value,
                          std::map<std::string, bool>* saved) {
  if (!session_id || name.empty() || name[0] == '_') return;
  auto session = rime::Service::instance().GetSession(session_id);
  if (!session) return;
  bool is_switch = false;
  ForEachSwitchOption(session->schema(), [&](const std::string& n, bool) {
    if (n == name) is_switch = true;
  });
  if (!is_switch) return;
  if (saved) (*saved)[name] = value;
  bool yaml_ok = false;
  rime::the<rime::Config> user_config(
      rime::Config::Require("user_config")->Create("user"));
  if (user_config) {
    user_config->SetBool("var/option/" + name, value);
    yaml_ok = user_config->Save();  // 立刻落盘：ConfigData 只在析构时自动保存
  }
  DebugLog("[bridge] option %s=%d saved(mem=1 yaml=%d)\n", name.c_str(),
           value ? 1 : 0, yaml_ok ? 1 : 0);
}

// 从 user.yaml 的 var/option/* 恢复开关（内存里记过的优先）；带 reset 的也照 saved 回填，
// 因为能存下的都是用户自己切过的值（万象发布包给 user_predict 组带 reset: 1）。
void ApplySavedOptionsToSession(unsigned long session_id,
                                const std::map<std::string, bool>& saved) {
  if (!session_id) return;
  auto session = rime::Service::instance().GetSession(session_id);
  if (!session) return;
  rime::Context* ctx = session->context();
  if (!ctx) return;
  rime::the<rime::Config> user_config(
      rime::Config::Require("user_config")->Create("user"));
  int applied = 0;
  std::string detail;
  ForEachSwitchOption(session->schema(), [&](const std::string& n, bool has_reset) {
    bool value = false;
    bool have = false;
    if (user_config && user_config->GetBool("var/option/" + n, &value)) {
      have = true;
    }
    auto it = saved.find(n);
    if (it != saved.end()) {
      value = it->second;
      have = true;
    }
    if (have) {
      ctx->set_option(n, value);
      ++applied;
      detail += " ";
      detail += n;
      detail += value ? "=1" : "=0";
    }
  });
  DebugLog("[bridge] saved options applied=%d (user_predict_post=%d)%s\n", applied,
           ctx->get_option("user_predict_post") ? 1 : 0, detail.c_str());
}

}  // namespace

Engine& Engine::Instance() {
  static Engine engine;
  return engine;
}

void Engine::Startup(const std::string& shared_dir,
                     const std::string& user_dir,
                     bool full_check) {
  shared_dir_ = shared_dir;
  user_dir_ = user_dir;
  {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!initialized_) {
      RIME_STRUCT(RimeTraits, traits)
      traits.shared_data_dir = shared_dir_.c_str();
      traits.user_data_dir = user_dir_.c_str();
      // 引擎日志写 /sdcard/yuyan/logs（部署失败的真实原因都在这里，
      // 比如 "error building config: default" / "schema list not defined"）；
      // 无权限时退回空（只输出 stderr）
      ::mkdir("/sdcard/yuyan", 0770);
      static const char* kLogDir = "/sdcard/yuyan/logs";
      traits.log_dir = (::mkdir(kLogDir, 0770) == 0 || errno == EEXIST) ? kLogDir : "";
      traits.app_name = "rime.yuyan";
      traits.distribution_name = "YuyanIme";
      traits.distribution_code_name = "yuyan";
      traits.distribution_version = "1.0";
      // deployer 组含 core+dict+levers（部署/同步任务），gears 是翻译组件，
      // lua/octagram 是万象等方案的脚本与语言模型组件
      static const char* kModules[] = {"deployer", "gears", "lua", "octagram",
                                       nullptr};
      traits.modules = kModules;
      rime()->setup(&traits);
      rime()->initialize(&traits);
      initialized_ = true;
      session_id_ = 0;
      ResetAssociateCache();
    }
    if (full_check) {
      if (session_id_) {
        rime()->destroy_session(session_id_);
        session_id_ = 0;
      }
      // 预览会话也要一起销毁：它绑定的是旧方案，留着会在重新部署后指向失效数据
      if (preview_session_id_) {
        rime()->destroy_session(preview_session_id_);
        preview_session_id_ = 0;
      }
      preview_schema_.clear();
      DestroyCachedSessionsLocked();
      ResetPaging();
    }
  }
  if (full_check) {
    // 完整部署：重新编译方案文件。编译可达分钟级，必须在锁外等待，
    // 否则期间所有按键/JNI 调用被阻塞（表现为打不出字、系统侧滑卡顿）。
    rime()->start_maintenance(True);
    rime()->join_maintenance_thread();
    std::lock_guard<std::mutex> lock(g_mutex);
    ResetPaging();
    EnsureSession();
    // 部署期间撑起来的临时页（编词典可达数百 MB）已经没人用了，立刻还给系统，
    // 否则 Native Heap private dirty 会一直挂着，看起来就像"部署完内存涨了一大截"
    PurgeNativeHeap();
    return;
  }
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  // 普通启动也 purge：重建引擎（部署后 destroy + startup(false)）时，finalize 释放的
  // 几十 MB 只是回到分配器缓存，不还页的话 Native Heap 一样下不来。
  PurgeNativeHeap();
}

void Engine::Shutdown() {
  std::lock_guard<std::mutex> lock(g_mutex);
  if (!initialized_) return;
  if (session_id_) {
    rime()->destroy_session(session_id_);
    session_id_ = 0;
  }
  if (preview_session_id_) {
    rime()->destroy_session(preview_session_id_);
    preview_session_id_ = 0;
  }
  preview_schema_.clear();
  DestroyCachedSessionsLocked();
  rime()->finalize();
  initialized_ = false;
  ResetAssociateCache();
  ResetPaging();
  // finalize 会把整个 Rime Service（含部署留下的状态）拆掉，释放的页先回分配器缓存，
  // 这里再推一把，把空闲页真正还给内核。
  PurgeNativeHeap();
}

void Engine::EnsureSession() {
  if (!initialized_) return;
  // 只在没有会话时创建。此前还会用 find_session 探活并在"失效"时重建，
  // 但 find_session 在 Android 上会误判导致每键重建新会话——组合输入
  // （preedit）随之每键清空、候选永远为 0（打不出字）。
  // 会话真失效时 processKey 会返回 false，由上层重新初始化来恢复。
  if (!session_id_) {
    session_id_ = rime()->create_session();
    ResetPaging();
    DebugLog("[bridge] session created id=%d\n", (int)session_id_);
    // 新会话按 previously_selected_schema 自动恢复方案，但 InitializeOptions 只设 reset 开关
    ApplySavedOptionsToSession(session_id_, saved_options_);
  }
}

void Engine::ResetPaging() {
  page_offset_ = 0;
  associate_words_.clear();
}

bool Engine::SelectSchema(const std::string& schema_id) {
  if (schema_id.empty()) return false;
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return false;
  const std::string cur = CurrentSchemaLocked();
  if (cur == schema_id) {
    // 会话已自动恢复成同名方案时也要回填开关（否则重建会话后弹出预测丢失）
    ApplySavedOptionsToSession(session_id_, saved_options_);
    ResetPaging();
    return true;
  }
  // 1) 切走的方案还在缓存里 → 直接换回会话（免加载词典/lua）
  for (auto it = cached_sessions_.begin(); it != cached_sessions_.end(); ++it) {
    if (it->schema != schema_id) continue;
    const unsigned long target = it->id;
    cached_sessions_.erase(it);
    if (!cur.empty()) {
      // 切走前清掉旧会话的残余组合，切回来是干净状态
      if (rime()->clear_composition) rime()->clear_composition(session_id_);
      cached_sessions_.push_back({session_id_, cur});
    } else if (session_id_) {
      rime()->destroy_session(session_id_);
    }
    session_id_ = target;
    ResetPaging();
    pending_commit_.clear();
    DebugLog("[bridge] select schema %s from cache\n", schema_id.c_str());
    return true;
  }
  // 2) 没缓存：新建会话加载目标方案；旧会话放进缓存，开关随新会话带过去
  RimeSessionId new_id = rime()->create_session();
  if (!new_id) return false;
  const bool ok = rime()->select_schema(new_id, schema_id.c_str()) != 0;
  if (!ok) {
    rime()->destroy_session(new_id);
    return false;
  }
  // 先从 user.yaml 恢复这个方案上次保存的开关，再用当前会话的开关覆盖（当前会话里刚改的优先）
  ApplySavedOptionsToSession(new_id, saved_options_);
  CarryOverOptions(session_id_, new_id);
  if (!cur.empty()) {
    if (rime()->clear_composition) rime()->clear_composition(session_id_);
    cached_sessions_.push_back({session_id_, cur});
    // 最多留 2 个缓存会话：切多了别无限堆内存
    while (cached_sessions_.size() > 2) {
      if (cached_sessions_.front().id)
        rime()->destroy_session(cached_sessions_.front().id);
      cached_sessions_.erase(cached_sessions_.begin());
    }
  } else if (session_id_) {
    rime()->destroy_session(session_id_);
  }
  session_id_ = new_id;
  ResetPaging();
  pending_commit_.clear();
  DebugLog("[bridge] select schema %s loaded (cached=%zu)\n", schema_id.c_str(),
           cached_sessions_.size());
  return true;
}

std::string Engine::CurrentSchemaLocked() {
  if (!session_id_) return "";
  char buffer[256] = {0};
  if (rime()->get_current_schema(session_id_, buffer, sizeof(buffer))) {
    return buffer;
  }
  return "";
}

std::string Engine::CurrentSchema() {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  return CurrentSchemaLocked();
}

bool Engine::GetOption(const std::string& name) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return false;
  rime::an<rime::Session> session =
      rime::Service::instance().GetSession(session_id_);
  if (!session) return false;
  rime::Context* ctx = session->context();
  return ctx && ctx->get_option(name);
}

void Engine::DestroyCachedSessionsLocked() {
  if (cached_sessions_.empty()) return;
  for (const auto& c : cached_sessions_) {
    if (c.id) rime()->destroy_session(c.id);
  }
  DebugLog("[bridge] release %zu cached schema session(s)\n",
           cached_sessions_.size());
  cached_sessions_.clear();
  PurgeNativeHeap();
}

void Engine::ReleaseInactiveSessions() {
  std::lock_guard<std::mutex> lock(g_mutex);
  if (!initialized_) return;
  DestroyCachedSessionsLocked();
}

bool Engine::ProcessKey(int keycode, int mask) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return false;
  (void)mask;  // 旧引擎语义：软键盘传 event.action，不作为修饰键
  if (keycode <= 0 || keycode == 0xffffff) return false;

  // 模拟大分页：拦截翻页键，按 page_size_ 步进
  if (keycode == GetKeycodeByName("Page_Down") ||
      keycode == GetKeycodeByName("Page_Up")) {
    ContextInfo probe;
    bool backward = (keycode == GetKeycodeByName("Page_Up"));
    int target = page_offset_ + (backward ? -page_size_ : page_size_);
    if (target < 0) target = 0;
    if (target != page_offset_) {
      // 仅当目标页有候选时翻页
      RimeCandidateListIterator iter{};
      bool has = false;
      if (rime()->candidate_list_from_index(session_id_, &iter, target)) {
        has = rime()->candidate_list_next(&iter) != 0;
        rime()->candidate_list_end(&iter);
      }
      if (has) page_offset_ = target;
    }
    return true;
  }

  ResetPaging();
  return rime()->process_key(session_id_, keycode, 0) != 0;
}

bool Engine::ReplaceKey(int caret_pos, int length, const std::string& key) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return false;
  if (length < 0) return false;
  ResetPaging();
  rime()->set_caret_pos(session_id_, static_cast<size_t>(caret_pos + length));
  int backspace = GetKeycodeByName("BackSpace");
  for (int i = 0; i < length; i++) {
    rime()->process_key(session_id_, backspace, 0);
  }
  if (!key.empty()) {
    std::string seq = EscapeKeySequence(key);
    rime()->simulate_key_sequence(session_id_, seq.c_str());
  }
  return true;
}

void Engine::ClearComposition() {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return;
  ResetPaging();
  rime()->clear_composition(session_id_);
}

bool Engine::GetCommit(std::string* out) {
  std::lock_guard<std::mutex> lock(g_mutex);
  if (!pending_commit_.empty()) {
    *out = pending_commit_;
    pending_commit_.clear();
    return true;
  }
  EnsureSession();
  if (!session_id_) return false;
  RIME_STRUCT(RimeCommit, commit)
  if (rime()->get_commit(session_id_, &commit)) {
    if (commit.text) *out = commit.text;
    rime()->free_commit(&commit);
    return true;
  }
  return false;
}

bool Engine::GetContext(ContextInfo* out) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return false;
  RIME_STRUCT(RimeContext, ctx)
  if (!rime()->get_context(session_id_, &ctx)) {
    return false;
  }
  out->composition.length = ctx.composition.length;
  out->composition.cursor_pos = ctx.composition.cursor_pos;
  out->composition.sel_start = ctx.composition.sel_start;
  out->composition.sel_end = ctx.composition.sel_end;
  if (ctx.composition.preedit) out->composition.preedit = ctx.composition.preedit;
  if (ctx.commit_text_preview) out->commit_preview = ctx.commit_text_preview;

  // 全局候选 + 自模拟分页
  out->menu.page_size = page_size_;
  out->menu.page_no = page_size_ > 0 ? page_offset_ / page_size_ : 0;
  out->menu.highlighted_index = 0;
  out->menu.candidates.clear();
  RimeCandidateListIterator iter{};
  if (rime()->candidate_list_from_index(session_id_, &iter, page_offset_)) {
    while ((int)out->menu.candidates.size() < page_size_ &&
           rime()->candidate_list_next(&iter)) {
      CandidateInfo item;
      if (iter.candidate.text) item.text = iter.candidate.text;
      if (iter.candidate.comment) item.comment = iter.candidate.comment;
      out->menu.candidates.push_back(item);
    }
    rime()->candidate_list_end(&iter);
  }
  out->menu.is_last_page = (int)out->menu.candidates.size() < page_size_;

  // select_labels 数量与 rime 自身 page_size 对应
  if (ctx.select_labels) {
    for (int i = 0; i < ctx.menu.page_size; i++) {
      if (ctx.select_labels[i]) out->select_labels.push_back(ctx.select_labels[i]);
    }
  }
  rime()->free_context(&ctx);
  return true;
}

bool Engine::GetStatus(StatusInfo* out) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return false;
  RIME_STRUCT(RimeStatus, status)
  if (!rime()->get_status(session_id_, &status)) {
    return false;
  }
  if (status.schema_id) out->schema_id = status.schema_id;
  if (status.schema_name) out->schema_name = status.schema_name;
  out->is_disable = status.is_disabled != 0;
  out->is_composing = status.is_composing != 0;
  out->is_ascii_mode = status.is_ascii_mode != 0;
  out->is_full_shape = status.is_full_shape != 0;
  out->is_simplified = status.is_simplified != 0;
  out->is_traditional = status.is_traditional != 0;
  out->is_ascii_punch = status.is_ascii_punct != 0;
  rime()->free_status(&status);
  return true;
}

void Engine::SetOption(const std::string& name, bool value) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return;
  bool old = false;
  if (auto s = rime::Service::instance().GetSession(session_id_)) {
    if (s->context()) old = s->context()->get_option(name);
  }
  rime()->set_option(session_id_, name.c_str(), value ? True : False);
  // 只有值真的变了才写 user.yaml（避免每次切方案 nativeUpdateImeOption 都写盘）
  if (old != value) AutoSaveOptionLocked(session_id_, name, value, &saved_options_);
}

void Engine::SetOptionGroup(const std::string& options, int index) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return;
  // options 是逗号分隔的开关名（schema 里的开关组），index 为要打开的那一项
  std::vector<std::string> items;
  std::string cur;
  for (char ch : options) {
    if (ch == ',') {
      if (!cur.empty()) items.push_back(cur);
      cur.clear();
    } else {
      cur += ch;
    }
  }
  if (!cur.empty()) items.push_back(cur);
  for (size_t i = 0; i < items.size(); ++i) {
    bool on = static_cast<int>(i) == index;
    DebugLog("[switches] group %s -> %s\n", items[i].c_str(), on ? "1" : "0");
    bool old = false;
    if (auto s = rime::Service::instance().GetSession(session_id_)) {
      if (s->context()) old = s->context()->get_option(items[i]);
    }
    rime()->set_option(session_id_, items[i].c_str(), on ? True : False);
    if (old != on) AutoSaveOptionLocked(session_id_, items[i], on, &saved_options_);
  }
}

bool Engine::SetCaretPos(int pos) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return false;
  rime()->set_caret_pos(session_id_, static_cast<size_t>(pos < 0 ? 0 : pos));
  return true;
}

std::string Engine::GetSwitches() {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  std::string out;
  auto dbg = [](const std::string& m) { DebugLog("[switches] %s\n", m.c_str()); };
  // 照同文/引擎自己的做法：直接用 C++ 接口拿当前 session 的 schema 配置。
  // 之前用 get_status + RimeStatus 结构体（以及 schema_open/config_* 这套过时
  // C API）在真机上会踩内存、崩在函数返回处。CurrentSchema() 走字符缓冲的
  // get_current_schema 一直很稳，这里同样避开结构体。
  if (!session_id_) return out;
  rime::an<rime::Session> session =
      rime::Service::instance().GetSession(session_id_);
  if (!session) { dbg("no session"); return out; }
  rime::Schema* schema = session->schema();
  if (!schema) { dbg("no schema"); return out; }
  rime::Config* cfg = schema->config();
  if (!cfg) { dbg("no config"); return out; }
  dbg("enter schema=" + schema->schema_id());
  // 用引擎自己的 C++ 配置对象读 switches（同文也是这么读的），
  // 不再碰 config_begin_list/config_get_cstring 那套过时 C API
  rime::an<rime::ConfigList> list = cfg->GetList("switches");
  if (!list) { dbg("no switches"); return out; }
  dbg("count=" + std::to_string(list->size()));
  for (size_t i = 0; i < list->size(); ++i) {
    rime::an<rime::ConfigMap> item = rime::As<rime::ConfigMap>(list->GetAt(i));
    if (!item) continue;
    // 两种写法：普通开关用 name:（2 态），开关组用 options: [a,b,c]（多态）
    std::string key;
    std::vector<std::string> opts;
    rime::an<rime::ConfigValue> nameVal =
        rime::As<rime::ConfigValue>(item->Get("name"));
    if (nameVal && !nameVal->str().empty()) {
      key = nameVal->str();
      opts.push_back(key);
    } else {
      rime::an<rime::ConfigList> optList =
          rime::As<rime::ConfigList>(item->Get("options"));
      if (!optList) continue;
      for (size_t k = 0; k < optList->size(); ++k) {
        rime::an<rime::ConfigValue> v =
            rime::As<rime::ConfigValue>(optList->GetAt(k));
        if (!v) continue;
        std::string o = v->str();
        if (o.empty()) continue;
        if (!key.empty()) key += ",";
        key += o;
        opts.push_back(o);
      }
      if (key.empty()) continue;
    }
    // states 全部带上（原来只带 2 个，三态/四态开关表达不出来）
    std::vector<std::string> states;
    rime::an<rime::ConfigList> stList =
        rime::As<rime::ConfigList>(item->Get("states"));
    if (stList) {
      for (size_t k = 0; k < stList->size(); ++k) {
        rime::an<rime::ConfigValue> v =
            rime::As<rime::ConfigValue>(stList->GetAt(k));
        states.push_back(v ? v->str() : std::string());
      }
    }
    // 当前状态：开关组取第一个为 true 的项下标，普通开关取 0/1
    rime::Context* ctx = session->context();
    int cur = 0;
    if (ctx) {
      if (opts.size() > 1) {
        for (size_t k = 0; k < opts.size(); ++k) {
          if (ctx->get_option(opts[k])) {
            cur = static_cast<int>(k);
            break;
          }
        }
      } else {
        cur = ctx->get_option(opts[0]) ? 1 : 0;
      }
    }
    out += key;
    for (size_t k = 0; k < states.size(); ++k) {
      out += "\t";
      out += states[k];
    }
    out += "\t";
    out += std::to_string(cur);
    out += "\n";
  }
  dbg("done bytes=" + std::to_string(out.size()));
  return out;
}

// ---- 方案列表（实现见文件开头 LeversApi / SwitcherScope 的说明）----

std::string Engine::AvailableSchemas() {
  std::lock_guard<std::mutex> lock(g_mutex);
  // 引擎没起来时不能碰 levers：switcher_settings_init 会用到未初始化的 Service
  if (!initialized_) return {};
  return FormatSchemaList(SwitcherScope().List(true));
}

std::string Engine::EnabledSchemas() {
  std::lock_guard<std::mutex> lock(g_mutex);
  if (!initialized_) return {};
  return FormatSchemaList(SwitcherScope().List(false));
}

bool Engine::SetEnabledSchemas(const std::vector<std::string>& ids) {
  std::lock_guard<std::mutex> lock(g_mutex);
  if (!initialized_) return false;
  SwitcherScope switcher;
  if (!switcher.ok()) {
    DebugLog("[schemas] levers 不可用，无法写启用清单\n");
    return false;
  }
  bool ok = switcher.Select(ids);
  DebugLog("[schemas] SetEnabledSchemas %zu 项 -> %s\n", ids.size(),
           ok ? "OK" : "FAILED");
  return ok;
}

bool Engine::SelectCandidate(int index) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return false;
  ResetPaging();
  return rime()->select_candidate(session_id_, static_cast<size_t>(index)) != 0;
}

// 「忘记该词」：librime 的 delete_candidate（rime_api.h）会从用户词库删掉该候选。
//
// ⚠️ 它【不会重建当前候选列表】—— librime 自己的 context.cc:DeleteCandidate 里就写着
//    "CAVEAT: this doesn't mean anything is deleted for sure"，它只把 seg.selected_index 指过去
//    再 fire 一个 delete_notifier_，菜单是【按键驱动】重建的（每次按键才重跑 speller/translator）。
//    所以用户会看到「删了但候选栏里那个词还在，要把拼音删掉重新打才消失」。
//
// 「重建菜单」那一步【不在这里做】：实测在持锁状态下直接调 rime()->clear_composition /
// rime()->process_key 都不生效（clear 后 get_input 仍是原值、按键也进不去）。
// 改由 Kotlin 侧用 app 自己的按键路径（Rime.clearComposition + Rime.processKey）重放，
// 见 Rime.deleteCandidate。
bool Engine::DeleteCandidate(int index) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return false;
  return rime()->delete_candidate(session_id_, static_cast<size_t>(index)) != 0;
}

// 引擎版本串：1.18 的 RimeApi 一直有 get_version（返回 RIME_VERSION）
std::string Engine::Version() {
  std::lock_guard<std::mutex> lock(g_mutex);
  auto* api = rime();
  if (!api || !api->get_version) return "";
  const char* v = api->get_version();
  return v ? v : "";
}

void Engine::CleanupStaleSessions() {
  std::lock_guard<std::mutex> lock(g_mutex);
  auto* api = rime();
  if (!api || !api->cleanup_stale_sessions) return;
  // 缓存里的方案会话不是「僵尸」：先刷一下活跃时间，免得被当残留会话清掉
  for (const auto& c : cached_sessions_) {
    if (c.id) rime::Service::instance().GetSession(c.id);
  }
  api->cleanup_stale_sessions();
}

// 预选候选：只改 Composition 里的 selected_index（librime 的 Highlight 不置 kSelected），
// 所以不会改 preedit、更不会提交；仅让 GetCandidatePreview 能算「选它之后」的整句。
bool Engine::HighlightCandidate(int index) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return false;
  auto* api = rime();
  if (!api || !api->highlight_candidate) return false;
  return api->highlight_candidate(session_id_, static_cast<size_t>(index)) != 0;
}

// 把一段原始输入送进临时 session，贪心取首候选逐段上屏，得到整句中文。
// 整句预览用：librime 自带的 get_candidate_preview 对「当前候选没覆盖到的输入」
// 只返回原始字母，所以后面那截得自己再过一遍引擎。
//
// ★ 临时会话按方案缓存 ★ 建会话 = 再加载一遍整个方案（万象 pro 是 88MB 表 + 17 个
// lua 状态），每次预览都建一次是纯浪费；同方案复用，换方案才重建。常驻的那一份由
// 上层 onTrimMemory 调 ReleasePreviewSession() 回收。
std::string Engine::ConvertRawInput(const std::string& input,
                                    const char* schema_id) {
  auto* api = rime();
  if (!api || !schema_id || input.empty()) return "";
  if (preview_session_id_ && preview_schema_ != schema_id) {
    api->destroy_session(preview_session_id_);
    preview_session_id_ = 0;
  }
  if (!preview_session_id_) {
    preview_session_id_ = api->create_session();
    if (!preview_session_id_) return "";
    api->select_schema(preview_session_id_, schema_id);
    preview_schema_ = schema_id;
  } else if (api->clear_composition) {
    // 复用前清掉上一次残留的组合，否则会接着上次的输入继续长
    api->clear_composition(preview_session_id_);
  }
  RimeSessionId tmp = preview_session_id_;
  for (char c : input) {
    if (c == ' ' || c == '\'') continue;  // 音节分隔符不是输入
    api->process_key(tmp, static_cast<int>(static_cast<unsigned char>(c)), 0);
  }
  std::string out;
  for (int guard = 0; guard < 32; ++guard) {
    RimeContext ctx;
    RIME_STRUCT_INIT(RimeContext, ctx);
    if (!api->get_context(tmp, &ctx) || ctx.menu.num_candidates == 0) break;
    const char* t = ctx.menu.candidates[0].text;
    if (!t || !*t) break;
    out += t;
    if (!api->select_candidate(tmp, 0)) break;
  }
  // 实在转换不出来的尾巴原样补上，别丢字
  RimeContext rest;
  RIME_STRUCT_INIT(RimeContext, rest);
  if (api->get_context(tmp, &rest) && rest.composition.length > 0 &&
      rest.composition.length <= input.size()) {
    out += input.substr(input.size() - rest.composition.length);
  }
  return out;
}

// onTrimMemory 时回收预览会话：它等于一整份额外的方案实例，闲着就该还回去
void Engine::ReleasePreviewSession() {
  std::lock_guard<std::mutex> lock(g_mutex);
  if (preview_session_id_ && initialized_) {
    rime()->destroy_session(preview_session_id_);
    DebugLog("[bridge] preview session released\n");
    // 一整份方案（词典 + 17 个 lua 状态）刚被销毁，顺手把空闲页还给系统
    PurgeNativeHeap();
  }
  preview_session_id_ = 0;
  preview_schema_.clear();
}

// 等维护线程（部署/同步）跑完。RimeSyncUserData() 里 StartMaintenance() 是异步的，
// 返回时任务还在跑；不等它就直接 destroy/切目录，会把导出（Backup）打断 ——
// 表现就是「切换后用户词典没合并过来」，而 sync_dir 其实是同一个。
bool Engine::WaitForMaintenance(int timeout_ms) {
  auto& dep = rime::Service::instance().deployer();
  const auto deadline =
      std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
  while (dep.IsWorking()) {
    if (std::chrono::steady_clock::now() >= deadline) return false;
    std::this_thread::sleep_for(std::chrono::milliseconds(20));
  }
  return true;
}

bool Engine::GetCandidatePreview(std::string* before, std::string* selected,
                                 std::string* after) {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return false;
  auto session = rime::Service::instance().GetSession(session_id_);
  if (!session) return false;
  auto* ctx = session->context();
  if (!ctx) return false;
  const auto& comp = ctx->composition();
  if (comp.empty()) return false;
  auto* api = rime();
  // rime 在光标处补一个空段，真正的当前段是最后一个非空段
  size_t active = comp.size() - 1;
  while (active > 0 && comp[active].start >= comp[active].end) --active;
  const std::string& input = comp.input();
  // 每段的文字：已选中段用它选中的词；未选中段取段首候选。
  // librime 自带的 get_candidate_preview 对未选中段只给原始输入（拼音），
  // 所以整句预览里后面一长串还是字母 —— 这里补一层「段首候选」，才算整句。
  auto seg_text = [&](const rime::Segment& seg) -> std::string {
    if (auto c = seg.GetSelectedCandidate()) return c->text();
    if (auto c0 = seg.GetCandidateAt(0)) {
      if (!c0->text().empty()) return c0->text();
    }
    return input.substr(seg.start, seg.end - seg.start);
  };
  std::string pre, sel, tail;
  for (size_t i = 0; i < active; ++i) pre += seg_text(comp.at(i));
  const rime::Segment& cur = comp.at(active);
  size_t sel_end = cur.end;
  if (auto c = cur.GetSelectedCandidate()) {
    if (!c->text().empty()) {
      sel = c->text();
      sel_end = c->end();
    }
  }
  if (sel.empty()) sel = input.substr(cur.start, cur.end - cur.start);
  // 候选只覆盖当前段的一部分时，剩下的输入先按原始字母取出，稍后过一遍引擎转成中文
  std::string raw_tail;
  if (sel_end < cur.end) raw_tail = input.substr(sel_end, cur.end - sel_end);
  for (size_t i = active + 1; i < comp.size(); ++i) tail += seg_text(comp.at(i));
  if (!raw_tail.empty()) {
    char schema[128] = {0};
    std::string conv;
    if (api && api->get_current_schema &&
        api->get_current_schema(session_id_, schema, sizeof(schema))) {
      conv = ConvertRawInput(raw_tail, schema);
    }
    tail = (conv.empty() ? raw_tail : conv) + tail;
  }
  if (before) *before = pre;
  if (selected) *selected = sel;
  if (after) *after = tail;
  return true;
}

// 当前输入串（原始按键，如小鹤双拼的 "ifykqi"）。
// 用于「忘记该词」后重放输入以重建候选列表。
std::string Engine::GetInput() {
  std::lock_guard<std::mutex> lock(g_mutex);
  EnsureSession();
  if (!session_id_) return "";
  const char* raw = rime()->get_input(session_id_);
  return raw ? std::string(raw) : "";
}

int Engine::GetKeycodeByName(const std::string& name) {
  return RimeGetKeycodeByName(name.c_str());
}

std::string Engine::DictName() {
  auto session = rime::Service::instance().GetSession(session_id_);
  if (!session || !session->schema() || !session->schema()->config()) return "";
  std::string dict_name;
  if (!session->schema()->config()->GetString("translator/dictionary", &dict_name)) {
    return "";
  }
  return dict_name;
}

std::vector<std::string> Engine::AssociateList(const std::string& text) {
  std::lock_guard<std::mutex> lock(g_mutex);
  associate_words_.clear();
  if (text.empty()) return associate_words_;
  EnsureSession();
  if (!session_id_) return associate_words_;

  std::string stem = LastUtf8Char(text);
  std::string dict_name = DictName();
  if (dict_name.empty()) return associate_words_;

  // 词典/反查词典只在方案变化时构建一次（见 g_assoc_* 的注释）
  if (g_assoc_dict_name != dict_name || !g_assoc_rev || !g_assoc_dict) {
    ResetAssociateCache();
    rime::ReverseLookupDictionaryComponent rev_component;
    std::unique_ptr<rime::ReverseLookupDictionary> rev(rev_component.Create(dict_name));
    if (!rev || !rev->Load()) return associate_words_;
    rime::DictionaryComponent dict_component;
    std::unique_ptr<rime::Dictionary> dict(dict_component.Create(dict_name, dict_name, {}));
    if (!dict || !dict->Load()) return associate_words_;
    g_assoc_rev = std::move(rev);
    g_assoc_dict = std::move(dict);
    g_assoc_dict_name = dict_name;
  }

  // 反查词根读音
  std::string codes;
  if (!g_assoc_rev->ReverseLookup(stem, &codes)) return associate_words_;

  // 用读音做前缀预测式查询，取以词根开头的组词
  rime::Dictionary* dict = g_assoc_dict.get();

  std::vector<std::string> raw;
  for (const auto& code : SplitWords(codes)) {
    rime::DictEntryIterator iter;
    dict->LookupWords(&iter, NormalizeSpelling(code), true, 200);
    while (!iter.exhausted()) {
      auto entry = iter.Peek();
      if (entry) raw.push_back(entry->text);
      iter.Next();
    }
    if (raw.size() >= 200) break;
  }

  // 优先返回以词根开头的词，不足时补充同音词
  std::vector<std::string> prefixed;
  std::vector<std::string> others;
  for (const auto& w : raw) {
    if (w == stem) continue;
    if (w.rfind(stem, 0) == 0) {
      if (std::find(prefixed.begin(), prefixed.end(), w) == prefixed.end())
        prefixed.push_back(w);
    } else {
      if (std::find(others.begin(), others.end(), w) == others.end())
        others.push_back(w);
    }
    if (prefixed.size() >= 20) break;
  }
  associate_words_ = prefixed;
  for (const auto& w : others) {
    if (associate_words_.size() >= 20) break;
    associate_words_.push_back(w);
  }
  return associate_words_;
}

bool Engine::SelectAssociate(int index) {
  std::lock_guard<std::mutex> lock(g_mutex);
  if (index < 0 || index >= (int)associate_words_.size()) return false;
  pending_commit_ = associate_words_[index];
  return true;
}

bool Engine::SyncUserData() {
  std::lock_guard<std::mutex> lock(g_mutex);
  if (!initialized_) return false;
  // 同步要销毁/重建会话：记住当前方案和开关，结束时恢复（否则无方案/开关回默认）
  const std::string schema_before = CurrentSchemaLocked();
  const std::map<std::string, bool> options_before =
      ReadSessionOptions(session_id_);
  if (session_id_) {
    rime()->destroy_session(session_id_);
    session_id_ = 0;
  }
  DestroyCachedSessionsLocked();  // 快照合并后词典变了，缓存会话过期
  // 同步执行部署任务（installation_update 重建 sync 目录信息、
  // backup_config_files 备份配置、user_dict_sync 导出+合并用户词典快照）
  bool ok = rime()->run_task("installation_update") != 0;
  ok = (rime()->run_task("backup_config_files") != 0) && ok;
  ok = (rime()->run_task("user_dict_sync") != 0) && ok;
  ResetAssociateCache();  // 用户词典快照被合并，旧缓存必须失效
  EnsureSession();
  RestoreSchemaAndOptionsLocked(schema_before, options_before);
  return ok;
}

bool Engine::DeployWorkspace() {
  std::lock_guard<std::mutex> lock(g_mutex);
  if (!initialized_) return false;
  const std::string schema_before = CurrentSchemaLocked();
  const std::map<std::string, bool> options_before =
      ReadSessionOptions(session_id_);
  if (session_id_) {
    rime()->destroy_session(session_id_);
    session_id_ = 0;
  }
  // 重新部署后旧方案会话里的词典/配置都过期了
  DestroyCachedSessionsLocked();
  Bool ok = rime()->deploy();
  ResetAssociateCache();  // 词典已被重新编译，旧缓存必须失效
  EnsureSession();
  RestoreSchemaAndOptionsLocked(schema_before, options_before);
  ResetPaging();
  return ok != 0;
}

// 会话重建（同步/部署）后选回原方案并带回开关；要求已持有 g_mutex。
void Engine::RestoreSchemaAndOptionsLocked(
    const std::string& schema,
    const std::map<std::string, bool>& options) {
  if (!session_id_) return;
  if (!schema.empty() && schema != ".default") {
    rime()->select_schema(session_id_, schema.c_str());
  }
  ApplySavedOptionsToSession(session_id_, saved_options_);
  ApplyOptionsToSession(session_id_, options);
}

void Engine::SetPageSize(int page_size) {
  std::lock_guard<std::mutex> lock(g_mutex);
  if (page_size > 0 && page_size != page_size_) {
    page_size_ = page_size;
    page_offset_ = 0;
  }
}

}  // namespace yuyan
