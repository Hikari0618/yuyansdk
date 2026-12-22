// yuyan_test.cc — Linux 端验证工具（不依赖 Android）
// 用法:
//   yuyan_test <用户目录> [--deploy] [--schema ID] [--type 键序列] [--assoc 文本] [--select N]
#include <cstdio>
#include <cstring>
#include <chrono>
#include <sstream>
#include <thread>
#include <memory>
#include <string>
#include <vector>

#include <rime/common.h>
#include <rime/dict/dictionary.h>
#include <rime/dict/reverse_lookup_dictionary.h>
#include <rime/dict/table.h>
#include <rime/dict/vocabulary.h>

#include "yuyan_bridge.h"

/**
 * 从预编译 table.bin 生成 reverse.bin（供联想/反查使用）。
 * 只收单音节条目（词根读音），与 librime 源码编译时的 reverse 语义一致。
 */
static int GenReverse(const std::string& user_dir, const std::string& dict_name) {
  rime::DictionaryComponent dc;
  std::unique_ptr<rime::Dictionary> dict(dc.Create(dict_name, dict_name, {}));
  if (!dict || !dict->Load()) {
    fprintf(stderr, "[gen-reverse] cannot load dictionary '%s'\n", dict_name.c_str());
    return 1;
  }
  rime::Syllabary syllabary;
  if (!dict->primary_table()->GetSyllabary(&syllabary)) {
    fprintf(stderr, "[gen-reverse] cannot read syllabary\n");
    return 1;
  }
  rime::Vocabulary vocab;
  rime::DictEntryIterator iter;
  dict->LookupWords(&iter, "", true, 0);
  size_t total = 0;
  while (!iter.exhausted()) {
    auto e = iter.Peek();
    if (e && e->code.size() == 1) {
      auto& page = vocab[(int)e->code[0]];
      rime::ShortDictEntry se;
      se.text = e->text;
      se.code = e->code;
      se.weight = e->weight;
      page.entries.push_back(se);
    }
    total++;
    iter.Next();
  }
  std::string target = user_dir + "/build/" + dict_name + ".reverse.bin";
  rime::ReverseDb rev{rime::path(target)};
  rime::ReverseLookupTable stems;
  uint32_t checksum = dict->primary_table()->dict_file_checksum();
  if (!rev.Build(nullptr, syllabary, vocab, stems, checksum) || !rev.Save()) {
    fprintf(stderr, "[gen-reverse] failed to build %s\n", target.c_str());
    return 1;
  }
  printf("[gen-reverse] %s: %zu entries scanned, reverse db saved (%zu syllables)\n",
         dict_name.c_str(), total, vocab.size());
  return 0;
}

static void PrintContext() {
  yuyan::ContextInfo ctx;
  if (!yuyan::Engine::Instance().GetContext(&ctx)) {
    printf("[context] <null>\n");
    return;
  }
  printf("[preedit] %s\n", ctx.composition.preedit.c_str());
  printf("[menu] page=%d/%d last=%d count=%d\n", ctx.menu.page_no,
         ctx.menu.page_size, ctx.menu.is_last_page ? 1 : 0,
         (int)ctx.menu.candidates.size());
  for (size_t i = 0; i < ctx.menu.candidates.size(); i++) {
    printf("  %zu. %s\t%s\n", i, ctx.menu.candidates[i].text.c_str(),
           ctx.menu.candidates[i].comment.c_str());
  }
}

static void PrintStatus() {
  yuyan::StatusInfo s;
  if (!yuyan::Engine::Instance().GetStatus(&s)) {
    printf("[status] <null>\n");
    return;
  }
  printf("[status] schema=%s(%s) composing=%d ascii=%d\n", s.schema_id.c_str(),
         s.schema_name.c_str(), s.is_composing ? 1 : 0, s.is_ascii_mode ? 1 : 0);
}

static void CheckCommit() {
  std::string commit;
  if (yuyan::Engine::Instance().GetCommit(&commit)) {
    printf("[commit] %s\n", commit.c_str());
  }
}

int main(int argc, char** argv) {
  if (argc < 2) {
    fprintf(stderr,
            "usage: %s <user_dir> [--deploy] [--schema ID] [--type KEYS] "
            "[--page N] [--pagedown] [--assoc TEXT] [--select N]\n",
            argv[0]);
    return 2;
  }
  std::string user_dir = argv[1];
  std::string schema;
  std::string type_keys;
  std::string assoc;
  std::string gen_reverse;
  int bench_assoc = 0;
  int idle_seconds = 0;
  bool deploy = false;
  bool sync = false;
  int page = 0;
  bool page_down = false;
  int select = -1;
  int forget = -1;
  int select2 = -1;
  std::string setopt;
  std::string setopt_on;
  std::vector<std::string> opt_before;
  std::string seq;
  bool print_schemas = false;
  std::string set_schemas;

  for (int i = 2; i < argc; i++) {
    if (!strcmp(argv[i], "--deploy")) deploy = true;
    else if (!strcmp(argv[i], "--sync")) sync = true;
    else if (!strcmp(argv[i], "--schema") && i + 1 < argc) schema = argv[++i];
    else if (!strcmp(argv[i], "--type") && i + 1 < argc) type_keys = argv[++i];
    else if (!strcmp(argv[i], "--page") && i + 1 < argc) page = atoi(argv[++i]);
    else if (!strcmp(argv[i], "--pagedown")) page_down = true;
    else if (!strcmp(argv[i], "--assoc") && i + 1 < argc) assoc = argv[++i];
    else if (!strcmp(argv[i], "--select") && i + 1 < argc) select = atoi(argv[++i]);
    else if (!strcmp(argv[i], "--select2") && i + 1 < argc) select2 = atoi(argv[++i]);
    else if (!strcmp(argv[i], "--forget") && i + 1 < argc) forget = atoi(argv[++i]);
    else if (!strcmp(argv[i], "--setopt") && i + 1 < argc) setopt = argv[++i];
    else if (!strcmp(argv[i], "--setopt-on") && i + 1 < argc) setopt_on = argv[++i];
    else if (!strcmp(argv[i], "--opt") && i + 1 < argc) opt_before.push_back(argv[++i]);
    else if (!strcmp(argv[i], "--seq") && i + 1 < argc) seq = argv[++i];
    else if (!strcmp(argv[i], "--gen-reverse") && i + 1 < argc) gen_reverse = argv[++i];
    else if (!strcmp(argv[i], "--bench-assoc") && i + 1 < argc) bench_assoc = atoi(argv[++i]);
    else if (!strcmp(argv[i], "--idle") && i + 1 < argc) idle_seconds = atoi(argv[++i]);
    else if (!strcmp(argv[i], "--schemas")) print_schemas = true;
    else if (!strcmp(argv[i], "--set-schemas") && i + 1 < argc) set_schemas = argv[++i];
  }

  yuyan::Engine& engine = yuyan::Engine::Instance();
  yuyan::g_debug_log = true;  // host 测试：DebugLog 走 stderr
  engine.Startup(user_dir, user_dir, deploy);
  if (deploy) {
    printf("[deploy] done\n");
  }
  if (sync) {
    bool ok = engine.SyncUserData();
    printf("[sync] %s\n", ok ? "OK" : "FAILED");
    return ok ? 0 : 1;
  }
  if (!gen_reverse.empty()) {
    return GenReverse(user_dir, gen_reverse);
  }
  PrintStatus();

  // ---- 方案列表验证（librime levers/switcher API）----
  if (!set_schemas.empty()) {
    std::vector<std::string> ids;
    std::string cur;
    for (char c : set_schemas) {
      if (c == ',') {
        if (!cur.empty()) ids.push_back(cur);
        cur.clear();
      } else {
        cur.push_back(c);
      }
    }
    if (!cur.empty()) ids.push_back(cur);
    bool ok = engine.SetEnabledSchemas(ids);
    printf("[set-schemas] %zu 项 -> %s\n", ids.size(), ok ? "OK" : "FAILED");
  }
  if (print_schemas) {
    printf("[available]\n%s", engine.AvailableSchemas().c_str());
    printf("[enabled]\n%s", engine.EnabledSchemas().c_str());
  }

  if (!schema.empty()) {
    bool ok = engine.SelectSchema(schema);
    printf("[select-schema] %s -> %d\n", schema.c_str(), ok ? 1 : 0);
    PrintStatus();
  }
  if (argc > 2 && !strcmp(argv[argc - 1], "--switches")) {
    printf("[switches]\n%s", engine.GetSwitches().c_str());
    return 0;
  }
  if (page > 0) engine.SetPageSize(page);

  // 打字前先开的开关（--opt 可重复）
  for (const auto& o : opt_before) {
    engine.SetOption(o, true);
    printf("[opt] %s=true\n", o.c_str());
  }

  // --seq 按顺序执行多步：type:xxx / select:N / opt:name / ctx（逗号分隔）
  if (!seq.empty()) {
    std::stringstream ss(seq);
    std::string step;
    while (std::getline(ss, step, ',')) {
      auto colon = step.find(':');
      std::string cmd = step.substr(0, colon);
      std::string arg = colon == std::string::npos ? "" : step.substr(colon + 1);
      if (cmd == "type") {
        for (char c : arg) {
          engine.ProcessKey(static_cast<unsigned char>(c), 0);
          CheckCommit();
        }
        printf("[step] type '%s'\n", arg.c_str());
        PrintContext();
      } else if (cmd == "select") {
        int idx = atoi(arg.c_str());
        engine.SelectCandidate(idx);
        CheckCommit();
        printf("[step] select %d\n", idx);
        PrintContext();
      } else if (cmd == "opt") {
        engine.SetOption(arg, true);
        printf("[step] opt %s=true\n", arg.c_str());
      } else if (cmd == "group") {
        // group:<a+b+c+index> —— 用 '+' 代替逗号（seq 本身按逗号分段），最后一段是 index
        auto plus = arg.rfind('+');
        if (plus != std::string::npos) {
          std::string opts = arg.substr(0, plus);
          for (auto& c : opts) if (c == '+') c = ',';
          int idx = atoi(arg.substr(plus + 1).c_str());
          engine.SetOptionGroup(opts, idx);
          printf("[step] group %s -> %d\n", opts.c_str(), idx);
        }
      } else if (cmd == "sync") {
        bool ok = engine.SyncUserData();
        printf("[step] sync -> %d\n", ok ? 1 : 0);
        PrintStatus();
      } else if (cmd == "deployworkspace") {
        bool ok = engine.DeployWorkspace();
        printf("[step] deployworkspace -> %d\n", ok ? 1 : 0);
        PrintStatus();
      } else if (cmd == "ctx") {
        PrintContext();
      } else if (cmd == "forget") {
        int idx = atoi(arg.c_str());
        bool ok = engine.DeleteCandidate(idx);
        printf("[step] forget %d -> %d\n", idx, ok ? 1 : 0);
      } else if (cmd == "release") {
        engine.ReleaseInactiveSessions();
        printf("[step] release inactive sessions\n");
      } else if (cmd == "schema") {
        bool ok = engine.SelectSchema(arg);
        printf("[step] schema %s -> %d\n", arg.c_str(), ok ? 1 : 0);
        PrintStatus();
        PrintContext();
      } else if (cmd == "optq") {
        printf("[step] option %s = %d\n", arg.c_str(),
               engine.GetOption(arg) ? 1 : 0);
      }
    }
    return 0;
  }

  for (char c : type_keys) {
    engine.ProcessKey(static_cast<unsigned char>(c), 0);
    CheckCommit();
  }
  if (!type_keys.empty()) PrintContext();

  if (page_down) {
    engine.ProcessKey(engine.GetKeycodeByName("Page_Down"), 0);
    PrintContext();
  }
  if (select >= 0) {
    engine.SelectCandidate(select);
    CheckCommit();
    PrintContext();
  }
  if (select2 >= 0) {
    engine.SelectCandidate(select2);
    CheckCommit();
    PrintContext();
  }
  if (forget >= 0) {
    // 复现「忘记该词」：模拟 app 的做法 —— 删词 → 取输入 → 清空 → 用按键路径重放。
    // 判据：重放后候选列表里那个词应该【当场消失】。
    bool ok = engine.DeleteCandidate(forget);
    printf("[forget] delete index=%d -> %d\n", forget, ok ? 1 : 0);
    std::string input = engine.GetInput();
    printf("[forget] input='%s'\n", input.c_str());
    if (!input.empty()) {
      // 用户实测的刷新法：退一格 + 把那个字符补回去（走 speller 的 PopInput → 发 update_notifier_ → 重建菜单）
      engine.ProcessKey(engine.GetKeycodeByName("BackSpace"), 0);
      engine.ProcessKey(static_cast<unsigned char>(input.back()), 0);
      printf("[forget] 退格+补回 '%c'\n", input.back());
    }
    PrintContext();
  }
  if (!setopt.empty()) {
    // 把选项设成【当前值】——值不变、行为不变，但 Context::set_option 无条件发
    // option_update_notifier_ → ConcreteEngine::OnOptionUpdate →（组合中）RefreshNonConfirmedComposition
    // → update_notifier_ → Compose(ctx) 重建候选列表。这就是「删完让候选栏当场刷新」的开关。
    bool cur = false;  // 测试里该选项本来就是 false；值不重要——set_option 无条件发通知
    engine.SetOption(setopt, cur);
    printf("[setopt] %s=%d (值不变，仅触发重建)\n", setopt.c_str(), cur ? 1 : 0);
    PrintContext();
  }
  if (!setopt_on.empty()) {
    engine.SetOption(setopt_on, true);
    printf("[setopt-on] %s=true\n", setopt_on.c_str());
    PrintContext();
  }
  if (!assoc.empty()) {
    auto words = engine.AssociateList(assoc);
    printf("[assoc] %s -> %zu words\n", assoc.c_str(), words.size());
    for (size_t i = 0; i < words.size(); i++) {
      printf("  %zu. %s\n", i, words[i].c_str());
    }
    if (!words.empty()) {
      engine.SelectAssociate(0);
      CheckCommit();
    }
  }
  if (bench_assoc > 0) {
    for (int i = 0; i < bench_assoc; i++) {
      auto t0 = std::chrono::steady_clock::now();
      auto words = engine.AssociateList(assoc.empty() ? "你好" : assoc);
      auto t1 = std::chrono::steady_clock::now();
      double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
      printf("[bench-assoc] %d: %.2f ms (%zu words)\n", i, ms, words.size());
    }
  }
  if (idle_seconds > 0) {
    printf("[idle] sleeping %d s ...\n", idle_seconds);
    std::this_thread::sleep_for(std::chrono::seconds(idle_seconds));
    printf("[idle] done\n");
  }
  return 0;
}
