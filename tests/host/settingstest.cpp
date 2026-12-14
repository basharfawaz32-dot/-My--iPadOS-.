// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of kernel/settings.cpp (scripts/test-host.sh): what iOS stored is read, damaged or
// not; choices that iOS does not come up with give way to the defaults; a change is said on at
// once, and "Restart Now" restarts. It needs nothing of Android or iOS.
#include <fcntl.h>
#include <ftw.h>
#include <pthread.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <string>
#include <utility>
#include <vector>

#include "../../kernel/settings.h"

namespace idroid {
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
}
int create_host_thread(pthread_t* t, const pthread_attr_t* attr, void* (*fn)(void*), void* arg) {
  return pthread_create(t, attr, fn, arg);
}
}  // namespace idroid

using namespace idroid;
using std::string;

static int failures = 0;
static void check(bool ok, const char* what) {
  if (ok) return;
  ++failures;
  printf("FAIL %s\n", what);
}

static string root;
static const char* kPrefs = "/private/var/mobile/Library/Preferences/dev.idroid.settings.plist";
static const char* kPage = "/System/Library/PreferenceBundles/IDSExternalSettings.bundle/IDSExternalSettings.plist";

static void put(const string& path, const string& text) {
  const string full = root + path, fresh = full + ".fresh";
  for (size_t i = 1; (i = full.find('/', i)) != string::npos; ++i) mkdir(full.substr(0, i).c_str(), 0755);
  FILE* f = fopen(fresh.c_str(), "w");
  if (!f || fwrite(text.data(), 1, text.size(), f) != text.size()) abort();
  fclose(f);
  if (rename(fresh.c_str(), full.c_str()) != 0) abort();
}
static string get(const string& path) {
  string out;
  if (FILE* f = fopen((root + path).c_str(), "r")) {
    char buf[4096];
    for (size_t n; (n = fread(buf, 1, sizeof buf, f)) > 0;) out.append(buf, n);
    fclose(f);
  }
  return out;
}
static bool there(const string& path) { return access((root + path).c_str(), F_OK) == 0; }
static string plain() { return get("/private/var/idroid/settings"); }

// A binary property list as cfprefsd writes one: a dictionary of strings and booleans. With
// `wide` the strings are UTF-16, as they are with a letter outside of ASCII.
static string bplist(const std::vector<std::pair<string, string>>& in, bool wide = false) {
  string out = "bplist00";
  std::vector<size_t> at;
  auto text = [&](const string& s) {
    at.push_back(out.size());
    const char kind = wide ? 0x60 : 0x50;
    if (s.size() < 15) out += static_cast<char>(kind | s.size());
    else {
      out += static_cast<char>(kind | 15);
      out += '\x10';
      out += static_cast<char>(s.size());
    }
    for (char c : s) {
      if (wide) out += '\0';
      out += c;
    }
  };
  at.push_back(out.size());
  const size_t n = in.size();
  if (n < 15) out += static_cast<char>(0xd0 | n);
  else {
    out += '\xdf';
    out += '\x10';
    out += static_cast<char>(n);
  }
  for (size_t i = 0; i < 2 * n; ++i) out += static_cast<char>(i + 1);
  for (auto& e : in) text(e.first);
  for (auto& e : in) {
    if (e.second == "true" || e.second == "false") {
      at.push_back(out.size());
      out += e.second == "true" ? '\x09' : '\x08';
    } else text(e.second);
  }
  const size_t table = out.size();
  for (size_t o : at) {
    out += static_cast<char>(o >> 8);
    out += static_cast<char>(o);
  }
  out += string(6, '\0');
  out += '\x02';
  out += '\x01';
  auto number = [&](uint64_t v) {
    for (int i = 56; i >= 0; i -= 8) out += static_cast<char>(v >> i);
  };
  number(at.size());
  number(0);
  number(table);
  return out;
}

static std::vector<settings::detail::Entry> read(const string& b, bool* ok) {
  std::vector<settings::detail::Entry> out;
  *ok = settings::detail::read_bplist(reinterpret_cast<const unsigned char*>(b.data()), b.size(), &out);
  return out;
}

static void lists() {
  bool ok;
  auto e = read(bplist({{"A", "true"}, {"B", "false"}, {"A long name, over fifteen", "b"}}), &ok);
  check(ok && e.size() == 3 && e[0].value == "on" && e[1].value == "off" && e[2].key == "A long name, over fifteen" &&
            e[2].value == "b", "a list is read");
  e = read(bplist({{"A", "b"}}, true), &ok);
  check(ok && e.size() == 1 && e[0].key == "A" && e[0].value == "b", "UTF-16 is read");
  std::vector<std::pair<string, string>> many;
  for (int i = 0; i < 40; ++i) many.push_back({"Key" + std::to_string(i), i & 1 ? "true" : "x"});
  e = read(bplist(many), &ok);
  check(ok && e.size() == 40 && e[39].key == "Key39" && e[39].value == "on", "forty keys are read");
  // Damaged anywhere, it is refused or read as something else, and nothing outside of it is.
  const string good = bplist({{"Switch", "true"}, {"List", "b"}, {"A long name, over fifteen", "b"}});
  for (size_t i = 0; i <= good.size(); ++i) {
    string* cut = new string(good, 0, i);
    cut->shrink_to_fit();
    read(*cut, &ok);
    check(!ok || i == good.size(), "a list cut short is refused");
    delete cut;
  }
  srand(1);
  for (int i = 0; i < 200000; ++i) {
    string bad = good;
    for (int k = rand() % 4; k >= 0; --k) bad[static_cast<size_t>(rand()) % bad.size()] = static_cast<char>(rand());
    read(bad, &ok);
  }
}

static void pages() {
  check(settings::detail::render("<a>@x@</a> a@b.c @y@ @x@", {{"x", "1 < 2 & 3"}}) ==
            "<a>1 &lt; 2 &amp; 3</a> a@b.c @y@ 1 &lt; 2 &amp; 3", "a page's places are filled in");
  check(settings::detail::render("@x", {{"x", "1"}}) == "@x" && settings::detail::render("", {}).empty(), "a page's end");
}

static const char* kTable =
    "setting\tFast\tswitch\toff\toff\ton\n"
    "option\tFast\ton\tikernel\t--fast\n"
    "option\tFast\ton\tgpu-host\t--env\n"
    "option\tFast\ton\tgpu-host\tFAST=1\n"
    "setting\tLook\tlist\ta\ta\tb\n"
    "option\tLook\tb\tikernel\t--look b\n"
    "setting\tName\ttext\t\n"
    "option\tName\t*\tikernel\t--name=%\n"
    "setting\tRestart\taction\t\trestart\n";

static string joined(const char* program) {
  string out;
  for (auto& o : settings::options(program)) out += "[" + o + "]";
  return out;
}

static void choices() {
  put("/private/var/tmp/x", "");  // a Data volume
  check(!settings::load(root.c_str()), "no table, no settings");
  check(settings::options("ikernel").empty() && !*settings::value("Fast"), "and no options");
  put("/System/Library/Caches/idroid/settings.table", kTable);
  check(settings::load(root.c_str()) && plain() == "Fast=off\nLook=a\nName=\n", "the defaults");
  check(joined("ikernel").empty(), "no options for the defaults");
  put(kPrefs, bplist({{"Fast", "true"}, {"Look", "b"}, {"Name", "x y"}, {"Other", "true"}, {"Restart", "restart-1"}}));
  settings::load(root.c_str());
  check(plain() == "Fast=on\nLook=b\nName=x y\n", "the choices");
  check(settings::on("Fast") && !settings::on("Look") && !strcmp(settings::value("Look"), "b"), "a value");
  check(joined("ikernel") == "[--fast][--look b][--name=x y]", "ikernel's options");
  check(joined("gpu-host") == "[--env][IDROID_ABOUT=" + root + "/private/var/idroid/gpu-host][--env][FAST=1]", "another program's options");
  put(kPrefs, bplist({{"Fast", "maybe"}, {"Look", "c"}, {"Name", "a\nb"}}));
  settings::load(root.c_str());
  check(plain() == "Fast=off\nLook=a\nName=\n", "what is no choice is the default");
  put(kPrefs, "not a list");
  check(settings::load(root.c_str()) && plain() == "Fast=off\nLook=a\nName=\n", "a broken file is the defaults");
}

static settings::CommandLine line(std::vector<const char*> args) {
  args.insert(args.begin(), "ikernel");
  return settings::command_line(static_cast<int>(args.size()), const_cast<char* const*>(args.data()));
}

// ikernel's own options end at the guest's program, and a given --log is the only one.
static void command_lines() {
  settings::CommandLine c = line({"--root", "/r", "--log", "frames", "/sbin/launchd", "-v"});
  check(c.program == 5 && !strcmp(c.root, "/r") && c.log && !c.settings, "a start of iOS");
  c = line({"--root", "/r", "/bin/hello", "--settings", "gpu-host", "--log", "x", "--root", "/s"});
  check(c.program == 3 && !strcmp(c.root, "/r") && !c.settings && !c.log, "the program's arguments are its own");
  c = line({"--root", "/r", "-e", "--log", "--only", "/sbin/launchd", "/bin/hello"});
  check(c.program == 7 && !c.log, "an operand is no option and no program");
  c = line({"--root", "/r", "--settings", "gpu-host"});
  check(c.program == 5 && c.settings && !strcmp(c.settings, "gpu-host"), "another program's options are asked for");
  check(line({"--root"}).program == 2 && !line({"--root"}).root && line({}).program == 1, "a line cut short");

  put("/System/Library/Caches/idroid/settings.table",
      "setting\tLogs\tswitch\ton\toff\ton\noption\tLogs\ton\tikernel\t--log\noption\tLogs\ton\tikernel\tmissing\n"
      "setting\tBeat\tswitch\ton\toff\ton\noption\tBeat\ton\tikernel\t--refresh\noption\tBeat\ton\tikernel\t30\n");
  settings::load(root.c_str());
  check(settings::options_before(line({"--root", "/r", "/sbin/launchd"})) ==
            std::vector<string>({"--log", "missing", "--refresh", "30"}), "the options chosen");
  check(settings::options_before(line({"--log", "frames", "/sbin/launchd"})) == std::vector<string>({"--refresh", "30"}),
        "a given --log takes the place of the chosen one");
  put("/System/Library/Caches/idroid/settings.table", kTable);
  settings::load(root.c_str());
}

static int home_is = 0;
static int home() { return home_is; }
static void restart() { _exit(42); }

// A start of iOS, as ikernel makes one, which ends after `seconds`: 0, or 42 for a restart.
static int start_ios(int seconds, bool comes_up, const string& change = "") {
  fflush(stdout);
  const pid_t pid = fork();
  if (pid == 0) {
    settings::load(root.c_str());  // for the GPU's host, as it is started first
    settings::load(root.c_str());
    settings::begin();
    home_is = comes_up ? 7 : 0;
    settings::follow({home, restart});
    if (!change.empty()) {
      sleep(1);
      put(kPrefs, change);
    }
    sleep(static_cast<unsigned>(seconds));
    _exit(0);
  }
  int st = 0;
  waitpid(pid, &st, 0);
  return WIFEXITED(st) ? WEXITSTATUS(st) : -1;
}

static void trial(bool slow) {
  const string fast = bplist({{"Fast", "true"}});
  put(kPrefs, fast);
  // launchd trapping in its first second is no reason: up to the fifth time the choices stay.
  for (int i = 0; i < 5; ++i) {
    settings::load(root.c_str());
    check(settings::on("Fast"), "a quick end is forgiven");
    start_ios(0, false);
  }
  settings::load(root.c_str());
  check(!settings::on("Fast") && plain() == "# iOS did not come up with the choices: the defaults\nFast=off\nLook=a\nName=\n",
        "five quick ends are not");
  settings::load(root.c_str());
  check(!settings::on("Fast"), "and it stays so");
  // The file written again with the same choices: iOS still runs with the defaults.
  check(start_ios(9, true, bplist({{"Fast", "true"}, {"Restart", "restart-5"}})) == 42, "a restart without another choice");
  check(plain() == "# iOS did not come up with the choices: the defaults\nFast=off\nLook=a\nName=\n",
        "does not say the failed choices on");
  // Another choice is another trial, and so are the same ones when they are chosen again.
  put(kPrefs, bplist({{"Fast", "true"}, {"Look", "b"}}));
  settings::load(root.c_str());
  check(settings::on("Fast") && !there("/private/var/idroid/failed"), "another choice is tried");
  put(kPrefs, fast);
  settings::load(root.c_str());
  check(settings::on("Fast"), "the first ones too, after it");
  if (!slow) return;
  start_ios(17, false);
  settings::load(root.c_str());
  check(!settings::on("Fast"), "an end after that counts at once");
  put(kPrefs, bplist({{"Look", "b"}}));
  start_ios(33, true);
  check(get("/private/var/idroid/good") == "Fast=off\nLook=b\nName=\n" && !there("/private/var/idroid/trying"),
        "iOS came up with the choices");
  start_ios(0, false);
  check(!there("/private/var/idroid/trying"), "which are on trial no more");
}

static void follows() {
  put(kPrefs, bplist({{"Restart", "restart-1"}}));
  check(start_ios(3, true) == 0, "an old restart is no restart");
  check(start_ios(2, true, bplist({{"Restart", "restart-1"}, {"Look", "b"}})) == 0, "a choice does not restart");
  check(plain() == "Fast=off\nLook=b\nName=\n", "a choice is said at once");
  check(start_ios(9, true, bplist({{"Restart", "restart-2"}, {"Look", "a"}})) == 42, "a new restart is one");
  check(there("/private/var/idroid/restart") && !there("/private/var/idroid/trying"), "and it is said so");
  settings::load(root.c_str());
  check(!there("/private/var/idroid/restart"), "until the next start");
}

static void opened() {
  put("/System/Library/Caches/idroid/settings.page", "<x>@linux@|@idle.Restart@|@now@|@gpu@|@temperature@|@note@</x>");
  put("/private/var/idroid/gpu-host", "Some GPU\nsecond line\n");
  put(kPrefs, bplist({{"Restart", "restart-2"}}));
  settings::load(root.c_str());
  settings::drawn_by_gpu();
  settings::opening((root + "/etc/hosts").c_str());
  settings::opening((root + kPage + "x").c_str());
  check(!there(kPage), "another file is no page");
  mkdir((root + "/System/Library/PreferenceBundles").c_str(), 0755);
  mkdir((root + "/System/Library/PreferenceBundles/IDSExternalSettings.bundle").c_str(), 0755);
  settings::opening((root + kPage).c_str());
  const string page = get(kPage);
  check(page.find("|restart-2|") != string::npos && page.find("|Some GPU|") != string::npos &&
            page.find("@now@") == string::npos && page.find("|</x>") != string::npos, "the page");
  puts(page.c_str());
}

int main(int argc, char** argv) {
  char dir[] = "./settingstest-XXXXXX", real[4096];
  if (!mkdtemp(dir) || !realpath(dir, real)) return 1;
  root = real;
  lists();
  pages();
  choices();
  command_lines();
  trial(argc > 1 && !strcmp(argv[1], "slow"));
  follows();
  opened();
  nftw(dir, [](const char* path, const struct stat*, int, FTW*) { return remove(path); }, 16, FTW_DEPTH | FTW_PHYS);
  printf("settingstest: %d failures\n", failures);
  return failures != 0;
}
