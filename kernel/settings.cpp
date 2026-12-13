// SPDX-License-Identifier: GPL-3.0-or-later

#include "settings.h"

#include <dirent.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <sys/inotify.h>
#include <sys/stat.h>
#include <sys/utsname.h>
#include <unistd.h>

#include <cerrno>
#include <climits>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>

#include "log.h"
#include "signals.h"

#ifndef IDROID_VERSION
#define IDROID_VERSION "unknown"
#endif

namespace idroid::settings {
namespace {

using std::string;
using std::vector;
using detail::Entry;

// Under the root.
constexpr const char* kTable = "/System/Library/Caches/idroid/settings.table";
constexpr const char* kTemplate = "/System/Library/Caches/idroid/settings.page";
constexpr const char* kPage = "/System/Library/PreferenceBundles/IDSExternalSettings.bundle/IDSExternalSettings.plist";
constexpr const char* kPrefsDir = "/private/var/mobile/Library/Preferences";
constexpr const char* kPrefsName = "dev.idroid.settings.plist";
// Ours, and all in this directory: `settings` is the plain file, `gpu-host` what that program
// says of itself. The others are the trial of new choices (decide()): `good` holds those iOS
// last came up with, `trying` those it is starting with now, `failed` those it did not come up
// with, `restart` tells the host that iOS ended for the sake of a setting.
constexpr const char* kDir = "/private/var/idroid";

// The Home Screen's program has run this long: iOS is up with these choices. Within the first
// seconds launchd itself can trap, whatever the choices: such an end counts against them only
// when it comes kQuickEnds times in a row.
constexpr int kUpSeconds = 30, kQuickSeconds = 15, kQuickEnds = 5;

constexpr size_t kMaxFile = 256 << 10, kMaxText = 64;

struct Setting {
  string key, type, fallback;
  vector<string> values;
};
struct Option {
  string key, value, program, option;
};

string g_root;
vector<Setting> g_settings;
vector<Option> g_options;
vector<Entry> g_now;  // what this start of iOS runs with
Host g_host{};
bool g_gpu = false;

string at(const char* path) { return g_root + path; }
string ours(const char* name) { return g_root + kDir + "/" + name; }

bool read_file(const string& path, string* out) {
  out->clear();
  int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
  if (fd < 0) return false;
  char buf[4096];
  ssize_t n;
  while ((n = read(fd, buf, sizeof buf)) > 0 && out->size() <= kMaxFile) out->append(buf, static_cast<size_t>(n));
  close(fd);
  return n == 0 && out->size() <= kMaxFile;
}

// A new file in the old one's place: a reader has the one or the other, never a part.
bool write_file(const string& path, const string& text, bool sync = false) {
  const string fresh = path + ".new" + std::to_string(getpid());
  int fd = open(fresh.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
  if (fd < 0) return false;
  bool ok = write(fd, text.data(), text.size()) == static_cast<ssize_t>(text.size());
  if (sync) ok = fsync(fd) == 0 && ok;
  close(fd);
  if (ok && rename(fresh.c_str(), path.c_str()) == 0) return true;
  unlink(fresh.c_str());
  return false;
}

vector<string> split(const string& line, char by) {
  vector<string> out;
  size_t from = 0;
  for (size_t to; (to = line.find(by, from)) != string::npos; from = to + 1) out.push_back(line.substr(from, to - from));
  out.push_back(line.substr(from));
  return out;
}

const string* find(const vector<Entry>& in, const string& key) {
  for (const Entry& e : in)
    if (e.key == key) return &e.value;
  return nullptr;
}

bool read_table() {
  g_settings.clear();
  g_options.clear();
  string text;
  if (!read_file(at(kTable), &text)) return false;
  for (const string& line : split(text, '\n')) {
    vector<string> f = split(line, '\t');
    if (f[0] == "setting" && f.size() >= 4)
      g_settings.push_back({f[1], f[2], f[3], vector<string>(f.begin() + 4, f.end())});
    else if (f[0] == "option" && f.size() == 5)
      g_options.push_back({f[1], f[2], f[3], f[4]});
  }
  return true;
}

// The choice stored for a setting where it is one, or the default.
string checked(const Setting& s, const string* stored) {
  if (!stored) return s.fallback;
  string v = *stored;
  if (s.type == "switch" && (v == "1" || v == "0")) v = v == "1" ? "on" : "off";
  if (s.type == "text") {
    for (char c : v)
      if (static_cast<unsigned char>(c) < 0x20 || c == 0x7f) return s.fallback;
    return v.empty() || v.size() > kMaxText ? s.fallback : v;
  }
  for (const string& known : s.values)
    if (v == known) return v;
  return s.fallback;
}

// What iOS stored: nothing where there is no file yet, or it cannot be read.
vector<Entry> stored() {
  vector<Entry> out;
  string raw;
  if (read_file(at(kPrefsDir) + "/" + kPrefsName, &raw) &&
      !detail::read_bplist(reinterpret_cast<const unsigned char*>(raw.data()), raw.size(), &out)) {
    logf("ikernel: settings: %s cannot be read: the defaults", kPrefsName);
    out.clear();
  }
  return out;
}

// An action is no choice: it is not among these.
vector<Entry> chosen(const vector<Entry>& from) {
  vector<Entry> out;
  for (const Setting& s : g_settings)
    if (s.type != "action") out.push_back({s.key, checked(s, find(from, s.key))});
  return out;
}

string as_text(const vector<Entry>& values) {
  string out;
  for (const Entry& e : values) out += e.key + "=" + e.value + "\n";
  return out;
}

string content(const char* name) {
  string text;
  return read_file(ours(name), &text) ? text : string();
}

// `trying`: a line "ENDS ARMED", how many starts with these choices have ended within seconds
// and whether the last one ran longer than that; then the choices.
struct Trial {
  int ends = 0, armed = 0;
  string choices;
};
Trial trial() {
  Trial t;
  string text = content("trying");
  size_t line = text.find('\n');
  if (line == string::npos || sscanf(text.c_str(), "%d %d", &t.ends, &t.armed) != 2) return {};
  t.choices = text.substr(line + 1);
  return t;
}
bool write_trial(const Trial& t) {
  char line[48];
  snprintf(line, sizeof line, "%d %d\n", t.ends, t.armed);
  return write_file(ours("trying"), line + t.choices, true);
}

void publish(const string& choices, bool fell_back) {
  string text = (fell_back ? "# iOS did not come up with the choices: the defaults\n" : "") + choices, old;
  if (read_file(ours("settings"), &old) && old == text) return;
  if (!write_file(ours("settings"), text))
    logf("ikernel: settings: cannot write %s: %s", ours("settings").c_str(), strerror(errno));
}

// Whether iOS starts with the choices or, where it did not come up with them, the defaults.
bool accept(const string& choices, const string& defaults) {
  if (choices == defaults) return true;
  if (content("failed") == choices) return false;
  unlink(ours("failed").c_str());
  const Trial t = trial();
  if (t.choices != choices || (!t.armed && t.ends < kQuickEnds)) return true;
  write_file(ours("failed"), choices, true);
  unlink(ours("trying").c_str());
  return false;
}

// Follows iOS's directory of preferences. Its daemon writes a new file and renames it.
void changed(const vector<Entry>& first) {
  const vector<Entry> raw = stored();
  const string now = as_text(chosen(raw));
  const string failed = content("failed");
  if (!failed.empty() && failed != now) unlink(ours("failed").c_str());
  // Written again with the choices iOS did not come up with, as any other change of the file does
  // it: iOS still runs with the defaults.
  const bool fell_back = !failed.empty() && failed == now;
  publish(fell_back ? as_text(chosen({})) : now, fell_back);
  for (const Setting& s : g_settings) {
    if (s.type != "action") continue;
    const string *was = find(first, s.key), *is = find(raw, s.key);
    if (!is || (was && *was == *is)) continue;
    if (is->substr(0, is->find('-')) != "restart") continue;
    logf("ikernel: settings: iOS restarts, as asked for in Settings");
    write_file(ours("restart"), now);
    usleep(1500 * 1000);             // time for the last files
    unlink(ours("trying").c_str());  // no failure of these choices
    g_host.restart();
  }
}

time_t seconds() {  // that no setting of the clock moves
  timespec ts{};
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return ts.tv_sec;
}

void* follow_main(void*) {
  const vector<Entry> first = stored();
  const string choices = as_text(g_now);
  int fd = inotify_init1(IN_CLOEXEC | IN_NONBLOCK);
  if (fd < 0 || inotify_add_watch(fd, at(kPrefsDir).c_str(), IN_MOVED_TO | IN_CLOSE_WRITE) < 0)
    logf("ikernel: settings: cannot follow %s: %s", kPrefsDir, strerror(errno));
  const time_t start = seconds();
  bool armed = false, up = false;
  int home = 0;
  time_t since = start;
  Trial t = trial();
  while (true) {
    pollfd p{fd, POLLIN, 0};
    // Once iOS is up this thread sleeps until there is a change.
    if (poll(&p, 1, up ? -1 : 1000) < 0 && errno != EINTR) {
      sleep(1);
      continue;
    }
    if (!up) {
      if (!armed && t.choices == choices && seconds() - start >= kQuickSeconds) {
        t.armed = 1;
        armed = write_trial(t);
      }
      const int now = g_host.home();
      if (!now || now != home) home = now, since = seconds();
      if (home && seconds() - since >= kUpSeconds) {
        up = true;
        if (content("good") != choices) write_file(ours("good"), choices, true);
        unlink(ours("trying").c_str());
      }
    }
    alignas(inotify_event) char buf[4096];
    bool ours_changed = false;
    for (ssize_t n; (n = read(fd, buf, sizeof buf)) > 0;)
      for (char* q = buf; q < buf + n;) {
        auto* e = reinterpret_cast<inotify_event*>(q);
        if (e->len && !strcmp(e->name, kPrefsName)) ours_changed = true;
        q += sizeof *e + e->len;
      }
    if (ours_changed) changed(first);
  }
}

// ---- the page ----

string first_line(const char* path) {
  string text;
  read_file(path, &text);
  return text.substr(0, text.find('\n'));
}

string memory() {
  string text;
  read_file("/proc/meminfo", &text);
  auto mib = [&](const char* name) {
    size_t i = text.find(name);
    return i == string::npos ? 0 : strtoul(text.c_str() + i + strlen(name), nullptr, 10) >> 10;
  };
  char out[64];
  snprintf(out, sizeof out, "%lu MB, %lu MB free", mib("MemTotal:"), mib("MemAvailable:"));
  return out;
}

// The processor's, where Linux has a sensor with such a name and lets this user read it.
string temperature() {
  long best = 0;
  if (DIR* d = opendir("/sys/class/thermal")) {
    while (dirent* e = readdir(d)) {
      if (strncmp(e->d_name, "thermal_zone", 12)) continue;
      const string zone = string("/sys/class/thermal/") + e->d_name;
      const string type = first_line((zone + "/type").c_str());
      if (type.find("cpu") == string::npos && type.find("CPU") == string::npos) continue;
      long t = strtol(first_line((zone + "/temp").c_str()).c_str(), nullptr, 10);
      if (t > 1000) t /= 1000;  // in thousandths, as nearly everywhere
      if (t > best && t < 150) best = t;
    }
    closedir(d);
  }
  if (!best) return "Not available";
  char out[32];
  snprintf(out, sizeof out, "%ld \xc2\xb0""C", best);
  return out;
}

string gpu() {
  if (!g_gpu) return "Drawn by the processor";
  const string version = first_line(ours("gpu-host").c_str());
  return version.empty() ? "Drawn by the GPU" : version;
}

void make_page() {
  string page;
  if (!read_file(at(kTemplate), &page)) return;
  const vector<Entry> raw = stored();
  vector<Entry> values;
  utsname u{};
  uname(&u);
  values.push_back({"ikernel", IDROID_VERSION});
  values.push_back({"gpu", gpu()});
  values.push_back({"linux", u.release});
  values.push_back({"memory", memory()});
  values.push_back({"temperature", temperature()});
  timespec ts{};
  clock_gettime(CLOCK_REALTIME, &ts);
  char now[32];
  snprintf(now, sizeof now, "%lld", static_cast<long long>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000);
  values.push_back({"now", now});
  const string failed = content("failed");
  values.push_back({"note", !failed.empty() && failed == as_text(chosen(raw))
                                ? "iOS did not reach the Home Screen with these choices, so it runs with the defaults. "
                                  "Change one of them to try again."
                                : ""});
  for (const Setting& s : g_settings)
    if (s.type == "action") {
      const string* v = find(raw, s.key);
      values.push_back({"idle." + s.key, v && !v->empty() ? *v : "none"});
    }
  write_file(at(kPage), detail::render(page, values));
}

}  // namespace

bool load(const char* root) {
  char real[PATH_MAX];  // as path::set_root has it
  g_root = realpath(root, real) ? real : root;
  g_now.clear();
  if (!read_table()) return false;
  mkdir(at(kDir).c_str(), 0755);
  unlink(ours("restart").c_str());
  const vector<Entry> choices = chosen(stored()), defaults = chosen({});
  const string text = as_text(choices), plain = as_text(defaults);
  const bool good = accept(text, plain);
  g_now = good ? choices : defaults;
  publish(good ? text : plain, !good);
  return true;
}

const char* value(const char* key) {
  const string* v = find(g_now, key);
  return v ? v->c_str() : "";
}

vector<string> options(const char* program) {
  vector<string> out;
  if (!strcmp(program, "gpu-host") && !g_settings.empty()) {  // where it says what it is
    unlink(ours("gpu-host").c_str());
    out = {"--env", "IDROID_ABOUT=" + ours("gpu-host")};
  }
  for (const Option& o : g_options) {
    if (o.program != program) continue;
    const string* v = find(g_now, o.key);
    if (!v || (o.value != "*" && o.value != *v)) continue;
    string option = o.option;
    if (o.value == "*") {
      if (v->empty()) continue;  // nothing typed: the program's own way
      if (size_t i = option.find('%'); i != string::npos) option.replace(i, 1, *v);
    }
    out.push_back(option);
  }
  return out;
}

CommandLine command_line(int argc, char* const* argv) {
  CommandLine c{argc};
  for (int i = 1; i < argc; i += 2) {
    if (argv[i][0] != '-') {
      c.program = i;
      break;
    }
    if (i + 1 == argc) break;
    if (!strcmp(argv[i], "--root")) c.root = argv[i + 1];
    else if (!strcmp(argv[i], "--settings")) c.settings = argv[i + 1];
    else if (!strcmp(argv[i], "--log")) c.log = true;
  }
  return c;
}

vector<string> options_before(const CommandLine& given) {
  vector<string> out = options("ikernel");
  if (given.log)
    for (size_t i = 0; i + 1 < out.size();) {
      const auto at = out.begin() + static_cast<ptrdiff_t>(i);
      if (out[i] == "--log") out.erase(at, at + 2);
      else ++i;
    }
  return out;
}

void begin() {
  if (g_settings.empty()) return;
  const string choices = as_text(g_now);
  if (choices == as_text(chosen({})) || content("good") == choices) unlink(ours("trying").c_str());
  else {
    Trial t = trial();
    if (t.choices != choices) t = {0, 0, choices};
    ++t.ends;
    t.armed = 0;
    write_trial(t);
  }
}

void follow(const Host& host) {
  if (g_settings.empty()) return;
  g_host = host;
  if (!content("failed").empty())
    logf("ikernel: settings: iOS did not come up with the choices made in Settings: the defaults");
  for (const Entry& e : g_now) logf("ikernel: settings: %s=%s", e.key.c_str(), e.value.c_str());
  pthread_t thread;
  if (int e = create_host_thread(&thread, nullptr, follow_main, nullptr))
    logf("ikernel: settings: no thread: %s", strerror(e));
}

void drawn_by_gpu() { g_gpu = true; }

void opening(const char* host_path) {
  const size_t n = g_root.size();
  if (n && !g_settings.empty() && !strncmp(host_path, g_root.c_str(), n) && !strcmp(host_path + n, kPage)) make_page();
}

namespace detail {
namespace {

struct Reader {
  const unsigned char* p;
  size_t n;  // up to the table of offsets
  const unsigned char* offsets;
  uint64_t objects;
  unsigned offset_size, ref_size;

  static uint64_t number(const unsigned char* q, unsigned size) {
    uint64_t v = 0;
    for (unsigned i = 0; i < size; ++i) v = v << 8 | q[i];
    return v;
  }
  // An object: its marker's two halves, and where what follows begins, with its length read.
  bool object(uint64_t ref, unsigned* kind, uint64_t* count, size_t* body) const {
    if (ref >= objects) return false;
    const uint64_t o = number(offsets + ref * offset_size, offset_size);
    if (o < 8 || o >= n) return false;
    *kind = p[o] >> 4;
    *count = p[o] & 15;
    size_t at = static_cast<size_t>(o) + 1;
    if (*count == 15 && *kind >= 4) {  // the length is a number object of its own
      if (at >= n || p[at] >> 4 != 1 || (p[at] & 15) > 3) return false;
      const unsigned size = 1u << (p[at] & 15);
      if (n - at - 1 < size) return false;
      *count = number(p + at + 1, size);
      at += 1 + size;
    }
    *body = at;
    return true;
  }
  bool text(uint64_t ref, string* out) const {
    unsigned kind;
    uint64_t count;
    size_t at;
    if (!object(ref, &kind, &count, &at)) return false;
    char num[24];
    switch (kind) {
      case 0:
        if (count != 8 && count != 9) return false;
        *out = count == 9 ? "on" : "off";
        return true;
      case 1:
        if (count > 3 || n - at < (1u << count)) return false;
        snprintf(num, sizeof num, "%lld", static_cast<long long>(number(p + at, 1u << count)));
        *out = num;
        return true;
      case 5:
        if (n - at < count) return false;
        out->assign(reinterpret_cast<const char*>(p + at), static_cast<size_t>(count));
        return true;
      case 6:  // UTF-16, which a typed text can be; as UTF-8
        if ((n - at) / 2 < count) return false;
        out->clear();
        for (uint64_t i = 0; i < count; ++i) {
          uint32_t c = static_cast<uint32_t>(number(p + at + 2 * i, 2));
          if (c >= 0xd800 && c < 0xdc00 && i + 1 < count) {
            const uint32_t d = static_cast<uint32_t>(number(p + at + 2 * (i + 1), 2));
            if (d < 0xdc00 || d > 0xdfff) return false;
            c = 0x10000 + ((c - 0xd800) << 10) + (d - 0xdc00);
            ++i;
          } else if (c >= 0xd800 && c < 0xe000) return false;
          if (c < 0x80) *out += static_cast<char>(c);
          else {
            if (c < 0x800) *out += static_cast<char>(0xc0 | c >> 6);
            else {
              if (c < 0x10000) *out += static_cast<char>(0xe0 | c >> 12);
              else {
                *out += static_cast<char>(0xf0 | c >> 18);
                *out += static_cast<char>(0x80 | (c >> 12 & 63));
              }
              *out += static_cast<char>(0x80 | (c >> 6 & 63));
            }
            *out += static_cast<char>(0x80 | (c & 63));
          }
        }
        return true;
      default: return false;
    }
  }
};

}  // namespace

bool read_bplist(const unsigned char* data, size_t size, vector<Entry>* out) {
  out->clear();
  if (size < 8 + 1 + 32 || memcmp(data, "bplist00", 8) != 0) return false;
  const unsigned char* end = data + size - 32;
  Reader r{data, 0, nullptr, Reader::number(end + 8, 8), end[6], end[7]};
  const uint64_t top = Reader::number(end + 16, 8), offsets = Reader::number(end + 24, 8);
  if (!r.offset_size || r.offset_size > 8 || !r.ref_size || r.ref_size > 8) return false;
  if (offsets < 9 || offsets > size - 32 || r.objects > (size - 32 - offsets) / r.offset_size) return false;
  r.n = static_cast<size_t>(offsets);
  r.offsets = data + offsets;
  unsigned kind;
  uint64_t count;
  size_t at;
  if (!r.object(top, &kind, &count, &at) || kind != 13 || count > (r.n - at) / r.ref_size / 2) return false;
  for (uint64_t i = 0; i < count; ++i) {
    Entry e;
    // A value of another kind is nobody's setting: left out.
    if (r.text(Reader::number(data + at + i * r.ref_size, r.ref_size), &e.key) &&
        r.text(Reader::number(data + at + (count + i) * r.ref_size, r.ref_size), &e.value))
      out->push_back(std::move(e));
  }
  return true;
}

string render(const string& page, const vector<Entry>& values) {
  string out;
  size_t from = 0;
  while (true) {
    const size_t a = page.find('@', from), b = a == string::npos ? a : page.find('@', a + 1);
    if (b == string::npos) return out + page.substr(from);
    const string* v = find(values, page.substr(a + 1, b - a - 1));
    if (!v) {  // an @ of the text
      out += page.substr(from, a + 1 - from);
      from = a + 1;
      continue;
    }
    out += page.substr(from, a - from);
    for (char c : *v) {
      if (c == '&') out += "&amp;";
      else if (c == '<') out += "&lt;";
      else if (c == '>') out += "&gt;";
      else if (static_cast<unsigned char>(c) >= 0x20) out += c;
    }
    from = b + 1;
  }
}

}  // namespace detail
}  // namespace idroid::settings
