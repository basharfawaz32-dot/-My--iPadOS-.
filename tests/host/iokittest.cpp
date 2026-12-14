// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of IOKit's registry and property tables (kernel/iokit.cpp): a registry made
// from a small tree answers the registry MIG routines as XNU's IOUserClient does.
//   scripts/test-host.sh
#include <pthread.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <utility>
#include <vector>

#include "../../kernel/battery.h"
#include "../../kernel/commpage.h"
#include "../../kernel/gpu.h"
#include "../../kernel/hostlink.h"
#include "../../kernel/identity.h"
#include "../../kernel/iokit.h"
#include "../../kernel/ipc.h"
#include "../../kernel/iosurface.h"
#include "../../kernel/log.h"
#include "../../kernel/mig.h"
#include "../../kernel/path.h"
#include "../../kernel/proc.h"
#include "../../kernel/shm.h"
#include "../../kernel/vm.h"

// The rest of the kernel is not part of this unit: the host hooks iokit.cpp links against
// are stubbed here; the shared arena and its lock are the real ones (kernel/shm.cpp), and
// so is path resolution (kernel/path.cpp), which finds the registry.
namespace idroid {

int create_host_thread(pthread_t*, const pthread_attr_t*, void* (*)(void*), void*) { return 0; }

namespace vm {
int map_anon(uint64_t* addr, uint64_t size, uint64_t, uint32_t, int) {
  static uint32_t queues[4][0x10000 / sizeof(uint32_t)];
  static unsigned used;
  if (size != sizeof queues[0] || used == std::size(queues)) return 1;
  *addr = reinterpret_cast<uint64_t>(queues[used++]);
  return 0;
}
int deallocate(uint64_t, uint64_t) { return 0; }
}  // namespace vm

namespace identity {
unsigned display_scale() { return 2; }
bool mac() { return false; }
const Identity& get() {
  static Identity i;
  return i;
}
}  // namespace identity

namespace proc {
Transfers& transfers() {
  static Transfers t{};
  return t;
}
}  // namespace proc

namespace commpage {
static int time_reads;
uint64_t absolute_time() { ++time_reads; return 0; }
}  // namespace commpage

namespace gpu {
bool available = false, excluded = false;
bool present() { return available; }
bool kept_from(const char* name) { return excluded && !strcmp(name, "cameracaptured"); }
bool kept_from_here() { return false; }
int32_t open(uint32_t) { return 0; }
void close(uint32_t) {}
int32_t method(uint32_t, uint32_t, const std::vector<uint64_t>&, const std::string&, uint64_t,
               std::vector<uint64_t>&, std::vector<uint8_t>&) { return 0; }
uint64_t event_port_open() { return 0; }
int32_t event_method(uint64_t, uint32_t, const std::vector<uint64_t>&, std::vector<uint64_t>&) { return 0; }
bool event_wait(uint64_t, uint64_t, uint32_t) { return true; }
void event_signal(uint64_t, uint64_t) {}
bool present_surface(uint32_t, bool*, uint64_t, uint64_t) { return false; }
}  // namespace gpu

namespace hostlink {
int g_refresh_hz = 60;
static InputSink deliver_input;
void start(InputSink sink) { deliver_input = sink; }
void power(bool) {}
void sensor_interval(Sensor, uint32_t) {}
void set_scanout(bool (*)(Picture*), void (*)()) {}
void changed(InputSink sink, bool) { start(sink); }
}  // namespace hostlink

namespace battery {
bool current(Report*, int64_t*) { return false; }
uint64_t add_interest(uint32_t, const uint64_t[8], uint64_t) { return 0; }
}  // namespace battery

namespace wifi {
bool enabled() { return false; }
}  // namespace wifi

namespace iosurface {
bool hold(uint32_t, Props*, void**) { return false; }
void unhold(uint32_t) {}
void cpu_reads(uint32_t) {}
int32_t method(uint32_t, const std::vector<uint64_t>&, const std::string&, const Props*,
               std::vector<uint64_t>&, std::vector<uint8_t>&) { return -1; }
uint64_t trap(uint32_t, const uint64_t*) { return 0; }
}  // namespace iosurface

namespace ipc {
constexpr uint32_t kConnectionBase = 0x10000000;
constexpr uint32_t kIteratorBase = 0x20000000;
std::vector<uint64_t> mouse_objects;
mig::Kobj kobject_of(uint32_t name, uint64_t* data) {
  if (name >= kIteratorBase) {
    if (data) *data = name - kIteratorBase;
    return mig::Kobj::kIoIterator;
  }
  if (name >= kConnectionBase) {
    if (data) *data = name - kConnectionBase;
    return mig::Kobj::kIoConnect;
  }
  if (name >= 0x8000 && name - 0x8000 < mouse_objects.size()) {
    if (data) *data = mouse_objects[name - 0x8000];
    return mig::Kobj::kIoObject;
  }
  if (name >= 0x4000 && name < 0x8000) {
    if (data) *data = name - 0x4000;
    return mig::Kobj::kIoObject;
  }
  return mig::Kobj::kNone;
}
uint32_t kobject_port(mig::Kobj kind, uint64_t data) {
  const uint32_t base = kind == mig::Kobj::kIoIterator ? kIteratorBase : kConnectionBase;
  return base + static_cast<uint32_t>(data);
}
uint32_t io_object_port(uint64_t object) {
  if (!(object >> 32)) return 0x4000 + static_cast<uint32_t>(object);
  for (size_t i = 0; i < mouse_objects.size(); ++i)
    if (mouse_objects[i] == object) return 0x8000 + i;
  mouse_objects.push_back(object);
  return 0x8000 + mouse_objects.size() - 1;
}
uint64_t kernel_send(uint32_t, uint32_t, const uint8_t*, uint32_t, uint64_t) { return 0; }
uint64_t io_matching_create(uint32_t, uint64_t iterator) { return iterator; }
uint64_t io_interest_create(uint32_t, uint64_t node) { return node; }
bool io_notifier_alive(uint64_t) { return true; }
std::vector<std::pair<uint64_t, uint32_t>> notifications;
bool io_interest_notify(uint64_t key, uint32_t id, const void* body, uint32_t size) {
  uint32_t type = 0;
  if (id == 53 && size >= 8) memcpy(&type, static_cast<const uint8_t*>(body) + 4, 4);
  notifications.push_back({key, type});
  return true;
}
}  // namespace ipc

}  // namespace idroid

using namespace idroid;

// ---- a small OSSerializeBinary writer, for the registry file ------------------------------
// The format kernel/iokit.cpp reads (tools/fwprep/registry.go writes it): a 0xd3
// signature, then objects whose tag word is the type, the length and, on the last object
// of a collection, the end bit. A number's payload is always 8 bytes (XNU's
// OSSerializeBinary), a symbol's length counts its NUL, and payloads pad to 4.

struct Val {
  enum Kind { kStr, kNum, kBool, kData, kDict, kArr } kind = kStr;
  std::string s;
  uint64_t n = 0;
  bool b = false;
  std::vector<std::pair<std::string, Val>> dict;
  std::vector<Val> arr;
  Val() = default;
  explicit Val(const char* x) : kind(kStr), s(x) {}
  Val(std::string x) : kind(kStr), s(std::move(x)) {}
  Val(uint64_t x) : kind(kNum), n(x) {}
  Val(int x) : kind(kNum), n(static_cast<uint64_t>(x)) {}
  Val(bool x) : kind(kBool), b(x) {}
  static Val data(std::string x) { Val v; v.kind = kData; v.s = std::move(x); return v; }
  static Val dictOf(std::vector<std::pair<std::string, Val>> x) { Val v; v.kind = kDict; v.dict = std::move(x); return v; }
  static Val arrOf(std::vector<Val> x) { Val v; v.kind = kArr; v.arr = std::move(x); return v; }
};

static void put32(std::string& o, uint32_t w) { o.append(reinterpret_cast<const char*>(&w), 4); }
static void putBytes(std::string& o, const char* p, size_t n) {
  o.append(p, n);
  while (o.size() & 3) o.push_back(0);
}

static void encode(const Val& v, bool last, std::string& o) {
  const uint32_t end = last ? 0x80000000u : 0;
  switch (v.kind) {
    case Val::kStr:
      put32(o, 0x09000000u | end | static_cast<uint32_t>(v.s.size()));
      putBytes(o, v.s.data(), v.s.size());
      break;
    case Val::kData:
      put32(o, 0x0a000000u | end | static_cast<uint32_t>(v.s.size()));
      putBytes(o, v.s.data(), v.s.size());
      break;
    case Val::kNum:
      put32(o, 0x04000000u | end | 64);
      o.append(reinterpret_cast<const char*>(&v.n), 8);
      break;
    case Val::kBool:
      put32(o, 0x0b000000u | end | (v.b ? 1u : 0u));
      break;
    case Val::kDict:
      // The last value of a collection carries the end bit, and so does a collection
      // that is itself the last object of its parent (XNU OSSerializeBinary).
      put32(o, 0x01000000u | end | static_cast<uint32_t>(v.dict.size()));
      for (size_t i = 0; i < v.dict.size(); ++i) {
        put32(o, 0x08000000u | static_cast<uint32_t>(v.dict[i].first.size() + 1));
        putBytes(o, v.dict[i].first.c_str(), v.dict[i].first.size() + 1);
        encode(v.dict[i].second, i + 1 == v.dict.size(), o);
      }
      break;
    case Val::kArr:
      put32(o, 0x02000000u | end | static_cast<uint32_t>(v.arr.size()));
      for (size_t i = 0; i < v.arr.size(); ++i) encode(v.arr[i], i + 1 == v.arr.size(), o);
      break;
  }
}

// ---- requests -----------------------------------------------------------------------------

static void putCStr(std::string& o, const char* x) {
  put32(o, 0);
  put32(o, static_cast<uint32_t>(strlen(x) + 1));
  o.append(x, strlen(x) + 1);
  while (o.size() & 3) o.push_back(0);
}

static int32_t ask(uint32_t id, uint64_t kobj_data, const std::string& data, std::string* payload = nullptr,
                   mig::Kobj kind = mig::Kobj::kIoObject, uint32_t* port = nullptr, uint64_t* notifier = nullptr) {
  mig::Request rq{};
  rq.id = id;
  rq.kobj_data = kobj_data;
  rq.data = reinterpret_cast<const uint8_t*>(data.data());
  rq.data_size = static_cast<uint32_t>(data.size());
  if (notifier) {
    rq.nports = 1;
    rq.ports[0] = 42;
  }
  mig::ReplySpec out;
  if (!iokit::serve(kind, rq, out)) return 0x7fffffff;
  if (payload) payload->assign(out.payload.begin(), out.payload.end());
  if (port) *port = out.ports.empty() ? UINT32_MAX : out.ports.front();
  if (notifier) *notifier = out.reply_notifier;
  return out.ret;
}

static uint32_t u32At(const std::string& s, size_t at) {
  uint32_t v = 0;
  memcpy(&v, s.data() + at, 4);
  return v;
}

static int failures;

static void expect(const char* what, int32_t got, int32_t want) {
  if (got != want) {
    printf("FAIL %s: %#x, want %#x\n", what, static_cast<uint32_t>(got), static_cast<uint32_t>(want));
    ++failures;
  } else {
    printf("ok   %s: %#x\n", what, static_cast<uint32_t>(got));
  }
}

static constexpr int32_t kIOReturnIPCError = static_cast<int32_t>(0xe00002bf);
static constexpr int32_t kIOReturnNoResources = static_cast<int32_t>(0xe00002be);
static constexpr int32_t kIOReturnNoDevice = static_cast<int32_t>(0xe00002c0);

static Val usage_pair(int usage) {
  return Val::dictOf({{"DeviceUsagePage", Val(1)}, {"DeviceUsage", Val(usage)}});
}

static Val hid_node(const char* name, int id, int page, int usage, bool mouse = false) {
  auto props = Val::dictOf({{"PrimaryUsagePage", Val(page)}, {"PrimaryUsage", Val(usage)}});
  if (mouse) props.dict.emplace_back("DeviceUsagePairs", Val::arrOf({usage_pair(2), usage_pair(1)}));
  return Val::dictOf({
      {"name", Val(name)},
      {"class", Val("IOHIDEventDriver")},
      {"chain", Val::arrOf({Val("IOHIDEventDriver"), Val("IOHIDEventService"), Val("IOService")})},
      {"id", Val(id)},
      {"planes", Val(1)},
      {"props", std::move(props)},
  });
}

static mig::ReplySpec hid_request(uint32_t routine, mig::Kobj kind, uint64_t obj, uint32_t arg = 0) {
  mig::Request rq{};
  rq.id = routine;
  rq.kobj_data = obj;
  rq.data = reinterpret_cast<const uint8_t*>(&arg);
  rq.data_size = sizeof arg;
  if (routine == 2818) {
    rq.nports = 1;
    rq.ports[0] = 42;
  }
  mig::ReplySpec out;
  if (!iokit::serve(kind, rq, out)) out.ret = 0x7fffffff;
  return out;
}

static bool open_hid_service(uint64_t node, uint64_t& conn) {
  const auto opened = hid_request(2862, mig::Kobj::kIoObject, node, 0x65737563 /* esuc */);
  return !opened.ret && opened.ports.size() == 1 &&
         ipc::kobject_of(opened.ports[0], &conn) == mig::Kobj::kIoConnect;
}

static uint32_t* map_hid_queue(uint64_t conn) {
  auto mapped = hid_request(2863, mig::Kobj::kIoConnect, conn);
  if (mapped.ret || mapped.payload.size() < 16) return nullptr;
  uint64_t addr;
  memcpy(&addr, mapped.payload.data(), sizeof addr);
  return reinterpret_cast<uint32_t*>(addr);
}

static uint32_t* open_hid_queue(uint64_t node, uint64_t& conn) {
  return open_hid_service(node, conn) ? map_hid_queue(conn) : nullptr;
}

// Each queue record starts with a size word, a 28-byte event header and a 48-byte pointer report.
static bool pointer_report(const uint32_t* queue, uint32_t& offset, uint32_t mask, uint64_t sender = 0) {
  constexpr uint32_t kMinReportBytes = 28 + 48;
  constexpr uint32_t kButtonMaskWord = (28 + 40) / sizeof(uint32_t);
  const uint32_t end = queue[2];
  if (end - offset < sizeof(uint32_t) + kMinReportBytes) return false;
  const uint32_t* entry = queue + 3 + offset / sizeof(uint32_t);
  const uint32_t size = entry[0];
  if (size < kMinReportBytes || size % sizeof(uint32_t) || size > end - offset - sizeof(uint32_t)) return false;
  uint64_t actual_sender;
  memcpy(&actual_sender, entry + 3, sizeof actual_sender);
  offset += sizeof(uint32_t) + size;
  return entry[1 + kButtonMaskWord] == mask && (!sender || actual_sender == sender);
}

static bool scroll_report(const uint32_t* queue, uint32_t& offset, int32_t dx, int32_t dy, uint64_t sender) {
  constexpr uint32_t kScrollBytes = 28 + 28;
  if (queue[2] - offset < sizeof(uint32_t) + kScrollBytes) return false;
  const uint32_t* entry = queue + 3 + offset / sizeof(uint32_t);
  if (entry[0] != kScrollBytes || entry[9] != 6) return false;
  uint64_t actual_sender;
  memcpy(&actual_sender, entry + 3, sizeof actual_sender);
  offset += sizeof(uint32_t) + kScrollBytes;
  return actual_sender == sender && static_cast<int32_t>(entry[12]) == dx * 65536 &&
         static_cast<int32_t>(entry[13]) == dy * 65536;
}

static void test_touch_startup() {
  using Input = hostlink::Input;
  uint64_t pointer_conn, touch_conn;
  const auto* pointer = open_hid_queue(2, pointer_conn);
  if (!pointer || !hostlink::deliver_input || hid_request(2818, mig::Kobj::kIoConnect, pointer_conn).ret) {
    expect("open and arm pointer queue", 0, 1);
    return;
  }
  auto send = [](Input::Kind kind, int source, uint32_t finger, uint32_t phase, uint64_t time_ns = 0) {
    hostlink::deliver_input({.kind = kind, .source = source, .a = finger, .b = phase,
                             .x = .5f, .y = .5f, .time_ns = time_ns});
  };
  auto tap_trackpad = [&](uint64_t down_ns) {
    uint32_t offset = pointer[2];
    send(Input::kTrackpad, 2, 0, 0, down_ns);
    const bool quiet_on_down = pointer[2] == offset;
    send(Input::kTrackpad, 2, 0, 2, down_ns + 50'000'000);
    if (!quiet_on_down) return false;

    return pointer_report(pointer, offset, 1) && pointer_report(pointer, offset, 0) && offset == pointer[2];
  };

  // Keep the taps a second apart so the second cannot start a tap-and-drag.
  send(Input::kTouch, 1, 1, 0);  // touchscreen exists but isn't open yet
  expect("explicit trackpad tap works before touchscreen opens", tap_trackpad(1'000'000'000), 1);
  const auto* touch = open_hid_queue(3, touch_conn);
  if (!touch) {
    expect("open touchscreen queue", 0, 1);
    return;
  }
  send(Input::kTouch, 1, 0, 0);  // even an open queue is not ready before its notification port
  expect("arm touchscreen queue", hid_request(2818, mig::Kobj::kIoConnect, touch_conn).ret, 0);
  send(Input::kTouch, 1, 0, 1);
  send(Input::kTouch, 1, 0, 2);
  send(Input::kTouch, 1, 1, 3);
  expect("discarded direct downs produce no orphan moves, ups or cancels", touch[2], 0);
  expect("trackpad still emits a left-click after the early touch ends", tap_trackpad(2'000'000'000), 1);
  uint32_t pointer_tail = pointer[2];
  send(Input::kTouch, 1, 0, 0);
  uint32_t touch_down_tail = touch[2];
  send(Input::kTouch, 1, 0, 2);
  expect("ready touchscreen receives both down and up", touch_down_tail != 0 && touch[2] > touch_down_tail, 1);
  expect("ready direct touch does not move the trackpad queue", pointer[2], pointer_tail);

  const uint32_t saved = g_log_mask;
  for (bool trace : {false, true}) {
    g_log_mask = trace ? static_cast<uint32_t>(Log::kFrames) : 0;
    commpage::time_reads = 0;
    for (uint32_t phase : {0u, 1u, 2u}) send(Input::kTouch, 1, 0, phase);
    expect(trace ? "only a move samples arrival time" : "one timestamp per touch event",
           commpage::time_reads, trace ? 4 : 3);
  }
  g_log_mask = saved;
}

// A request that answers with one port: what it names.
static uint64_t ask_port(uint32_t id, mig::Kobj kind, uint64_t kobj_data, const std::string& data = {}) {
  mig::Request rq{};
  rq.id = id;
  rq.kobj_data = kobj_data;
  rq.data = reinterpret_cast<const uint8_t*>(data.data());
  rq.data_size = static_cast<uint32_t>(data.size());
  mig::ReplySpec out;
  if (!iokit::serve(kind, rq, out) || out.ret || out.ports.size() != 1) return ~0ull;
  uint64_t result;
  return ipc::kobject_of(out.ports[0], &result) == mig::Kobj::kNone ? ~0ull : result;
}

// Threads that look services up and open them all at once, from the process's first call on, which
// loads the registry: each gets its own iterator and its own connection, to the service it asked for.
static constexpr int kThreads = 8, kRounds = 4000;
static std::atomic<int> g_ready{0}, g_wrong_match{0}, g_wrong_connection{0};
static void* use_services(void* arg) {
  const uint64_t node = reinterpret_cast<uintptr_t>(arg) & 1;  // the root or the service
  std::string match, type;
  putCStr(match, "<dict><key>IOProviderClass</key><string>TestService</string></dict>");
  put32(type, 0);
  g_ready.fetch_add(1);
  while (g_ready.load() < kThreads) {}
  for (int i = 0; i < kRounds; ++i) {
    const uint64_t iter = ask_port(2804, mig::Kobj::kIoObject, 0, match);  // io_service_get_matching_services
    if (ask_port(2802, mig::Kobj::kIoIterator, iter) != 1) ++g_wrong_match;  // io_iterator_next
    const uint64_t conn = ask_port(2862, mig::Kobj::kIoObject, node, type);  // io_service_open_extended
    if (ask_port(2817, mig::Kobj::kIoConnect, conn) != node) ++g_wrong_connection;  // io_connect_get_service
  }
  return nullptr;
}

static void test_mouse_hotplug() {
  using mig::Kobj;
  using Input = hostlink::Input;
  auto send = [](Input::Kind kind, int source, uint32_t a = 0, uint32_t b = 0) {
    hostlink::deliver_input({.kind = kind, .source = source, .a = a, .b = b});
  };
  auto query = [](const char* name) {
    std::string req;
    putCStr(req, (std::string("<dict><key>IONameMatch</key><string>") + name + "</string></dict>").c_str());
    uint32_t port;
    int ret = ask(2873, 0, req, nullptr, Kobj::kIoMain, &port);
    return ret ? 0u : port;
  };
  auto subscribe = [](const char* type, const char* match) {
    std::string req;
    putCStr(req, type);
    putCStr(req, match);
    put32(req, 0);
    uint64_t key;
    return ask(2868, 0, req, nullptr, Kobj::kIoMain, nullptr, &key) ? 0 : key;
  };
  auto next = [](uint64_t iterator) {
    uint32_t port;
    return ask(2802, iterator, {}, nullptr, Kobj::kIoIterator, &port) ? UINT32_MAX : port;
  };
  auto registry_id = [](uint32_t port) {
    uint64_t obj, id = 0;
    std::string reply;
    if (ipc::kobject_of(port, &obj) == Kobj::kIoObject && !ask(2871, obj, {}, &reply) && reply.size() == sizeof id)
      memcpy(&id, reply.data(), sizeof id);
    return id;
  };
  expect("no mouse shows up at boot", query("mouse"), 0);
  const uint32_t trackpad = query("pointer");
  const uint64_t trackpad_id = registry_id(trackpad);
  const uint64_t publish = subscribe("IOServicePublish",
      "<dict><key>IOPathMatch</key><string>IOService:/mouse-device/mouse</string></dict>");
  const uint64_t terminate = subscribe("IOServiceTerminate",
      "<dict><key>IOProviderClass</key><string>IOHIDDevice</string>"
      "<key>DeviceUsagePairs</key><array><dict><key>DeviceUsagePage</key><integer>1</integer>"
      "<key>DeviceUsage</key><integer>1</integer></dict></array></dict>");
  if (!trackpad_id || !publish || !terminate || !hostlink::deliver_input) {
    expect("register notifications before any mouse is present", 0, 1);
    return;
  }
  expect("publication iterator starts empty", next(publish), 0);
  expect("termination iterator starts empty", next(terminate), 0);
  using Notification = std::pair<uint64_t, uint32_t>;
  constexpr uint32_t mouse = hostlink::kPointerMouse;
  send(Input::kMousePresent, 42, 1);
  send(Input::kPointer, 42, 4, mouse);
  hostlink::deliver_input({.kind = Input::kWheel, .source = 42, .b = mouse, .x = -2.f, .y = 3.f});
  send(Input::kPointer, 42, 0, mouse);
  hostlink::deliver_input({.kind = Input::kPointer, .source = 42, .a = 5,
                           .b = mouse | hostlink::kPointerAbsolute, .x = .25f, .y = .75f});
  const uint32_t first = query("mouse"), first_provider = query("mouse-device");
  const uint64_t first_id = registry_id(first), first_provider_id = registry_id(first_provider);
  expect("plugging in wakes the path subscriber", ipc::notifications == std::vector<Notification>{{publish, 100}}, 1);
  expect("published event service is the mouse", first && next(publish) == first, 1);
  expect("draining the publication rearms it", next(publish), 0);
  const std::string parent_match = "<dict><key>IOParentMatch</key><dict><key>IORegistryEntryID</key><integer>" +
      std::to_string(first_provider_id) + "</integer></dict></dict>";
  const uint64_t parent_publish = subscribe("IOServicePublish", parent_match.c_str());
  expect("parent ID subscription sees the current mouse", parent_publish && next(parent_publish) == first, 1);
  expect("draining the parent ID subscription rearms it", next(parent_publish), 0);

  uint64_t first_object, first_conn;
  if (ipc::kobject_of(first, &first_object) != Kobj::kIoObject) {
    expect("published mouse has an IOKit object", 0, 1);
    return;
  }
  const uint32_t* first_queue = open_hid_queue(first_object, first_conn);
  if (!first_queue) {
    expect("map mouse queue", 0, 1);
    return;
  }
  if (hid_request(2818, Kobj::kIoConnect, first_conn).ret) {
    expect("arm mouse queue", 0, 1);
    return;
  }
  uint32_t offset = 0;
  expect("arming replays a click and the intervening scroll in order",
         pointer_report(first_queue, offset, 4, first_id) && scroll_report(first_queue, offset, -2, 3, first_id) &&
         pointer_report(first_queue, offset, 0, first_id), 1);
  const uint32_t held_offset = offset;
  const bool got_held_report = pointer_report(first_queue, offset, 5, first_id);
  double position[2]{};
  if (got_held_report) memcpy(position, first_queue + (held_offset + 16 + 28 + 16) / 4, sizeof position);
  expect("arming delivers current buttons and position without a fresh Android event",
         got_held_report && offset == first_queue[2] && (first_queue[held_offset / 4 + 8] & 1) &&
         position[0] == .25 && position[1] == .75, 1);
  std::string interest;
  putCStr(interest, "IOGeneralInterest");
  put32(interest, 0);
  uint64_t notifier = 0;
  expect("register interest for this mouse publication",
         !ask(2869, first_object, interest, nullptr, Kobj::kIoObject, nullptr, &notifier) && notifier, 1);

  ipc::notifications.clear();
  send(Input::kMousePresent, 42, 1);
  send(Input::kMousePresent, 43, 1);
  expect("another report of presence keeps the live service", query("mouse"), first);
  expect("another report of presence sends no notification", ipc::notifications.empty(), 1);
  send(Input::kPointer, 43, 0, mouse);
  send(Input::kPointer, 43, 2, mouse);
  send(Input::kMousePresent, 42);
  expect("removing one reporting link keeps the mouse published", query("mouse"), first);
  send(Input::kDisconnected, 43);
  expect("each source keeps its buttons through another source's motion or removal",
         pointer_report(first_queue, offset, 5, first_id) &&
         pointer_report(first_queue, offset, 7, first_id) && pointer_report(first_queue, offset, 2, first_id) &&
         pointer_report(first_queue, offset, 0, first_id), 1);
  expect("last removal sends termination and hides the mouse", query("mouse") == 0 &&
         ipc::notifications == std::vector<Notification>{{notifier, 160}, {terminate, 102}}, 1);

  ipc::notifications.clear();
  send(Input::kMousePresent, 44, 1);
  const uint32_t second = query("mouse");
  const uint64_t second_id = registry_id(second);
  expect("replugging gives the mouse a distinct port and registry ID",
         second && second != first && second_id && second_id != first_id, 1);
  expect("retained mouse handle keeps its old registry ID", registry_id(first) == first_id && first_id, 1);
  expect("delayed termination reports the retired provider",
         next(terminate) == first_provider && registry_id(first_provider) == first_provider_id && first_provider_id, 1);
  expect("old service handle cannot open the replacement",
         hid_request(2862, Kobj::kIoObject, first_object, 0x65737563 /* esuc */).ret, kIOReturnNoDevice);
  expect("replug notification identifies the replacement", next(publish), second);
  expect("publication iterator drains after replug", next(publish), 0);
  expect("old parent ID subscription stays empty after replug", next(parent_publish), 0);
  expect("termination iterator drains after replug", next(terminate), 0);

  uint64_t second_object, second_conn;
  if (ipc::kobject_of(second, &second_object) != Kobj::kIoObject) {
    expect("replacement mouse has an IOKit object", 0, 1);
    return;
  }
  if (!open_hid_service(second_object, second_conn) || hid_request(2818, Kobj::kIoConnect, second_conn).ret) {
    expect("arm replacement mouse before mapping", 0, 1);
    return;
  }
  send(Input::kMousePresent, 45, 1);
  send(Input::kPointer, 45, 4, mouse);
  hostlink::deliver_input({.kind = Input::kWheel, .source = 45, .b = mouse, .y = 9.f});
  send(Input::kPointer, 44, 2, mouse);
  send(Input::kPointer, 44, 0, mouse);
  send(Input::kDisconnected, 45);
  for (int i = 0; i < 64; ++i)
    hostlink::deliver_input({.kind = Input::kWheel, .source = 44, .b = mouse, .x = 1.f, .y = -4.f});
  send(Input::kPointer, 44, 1, mouse);
  const auto* second_queue = map_hid_queue(second_conn);
  if (!second_queue) {
    expect("map replacement mouse queue", 0, 1);
    return;
  }
  offset = 0;
  expect("a full scroll buffer preserves both edges of an earlier click",
         pointer_report(second_queue, offset, 2, second_id) && pointer_report(second_queue, offset, 0, second_id), 1);
  bool scroll_ok = true;
  for (int i = 0; i < 61 && scroll_ok; ++i)
    scroll_ok = scroll_report(second_queue, offset, 1, -4, second_id);
  expect("mapping replays retained scroll only from the connected source, then the held button",
         scroll_ok && pointer_report(second_queue, offset, 1, second_id) && offset == second_queue[2], 1);
  hid_request(2816, Kobj::kIoConnect, first_conn);
  send(Input::kDisconnected, 44);
  expect("closing the retired connection leaves the replacement queue live", first_queue != second_queue &&
         pointer_report(second_queue, offset, 0, second_id), 1);
  expect("retired interest does not receive the replacement's termination",
         ipc::notifications == std::vector<Notification>{{publish, 100}, {terminate, 102}}, 1);
  expect("hotplug leaves the independent trackpad present", query("pointer") == trackpad &&
         registry_id(trackpad) == trackpad_id, 1);

  expect("termination iterator reports the second mouse", next(terminate) != 0, 1);
  expect("termination iterator is ready for the next removal", next(terminate), 0);
  // A panel process that dies leaves the registry in the arena but loses its connections.
  pid_t panel = fork();
  if (panel == 0) {
    iokit::reset_after_fork();
    send(Input::kMousePresent, 46, 1);
    _exit(0);
  }
  int status = 0;
  if (panel < 0 || waitpid(panel, &status, 0) != panel || status != 0) {
    expect("old panel process published a mouse and exited", 0, 1);
    return;
  }
  const uint32_t stale = query("mouse"), stale_provider = query("mouse-device");
  expect("mouse publication outlives the old panel process", stale && stale_provider, 1);
  ipc::notifications.clear();
  send(Input::kDisconnected, 46);
  expect("unrelated disconnect leaves the shared mouse published", query("mouse") == stale &&
         ipc::notifications.empty(), 1);
  send(Input::kMousePresent, 47, 0);
  send(Input::kMousePresent, 47, 0);
  expect("first absence report after restart hides the mouse and sends one termination",
         query("mouse") == 0 && ipc::notifications == std::vector<Notification>{{terminate, 102}}, 1);
  expect("restart termination identifies the stale provider", next(terminate), stale_provider);
  expect("restart termination iterator drains", next(terminate), 0);
}

int main() {
  const char* tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  char root[path::kMax];
  snprintf(root, sizeof root, "%s/iokittest.XXXXXX", tmp);
  if (!mkdtemp(root)) {
    perror("mkdtemp");
    return 2;
  }
  char dir[path::kMax], file[path::kMax];
  snprintf(dir, sizeof dir, "%s/System/Library/Caches/idroid", root);
  std::string mk = std::string("mkdir -p ") + dir;
  if (system(mk.c_str()) != 0) {
    fprintf(stderr, "mkdir -p failed\n");
    return 2;
  }
  snprintf(file, sizeof file, "%s/registry.bin", dir);

  // A property fixture, the desktop HID services and the Camera2 bridge, in registry iterator order.
  Val service = Val::dictOf({
      {"name", Val("chosen")},
      {"class", Val("TestService")},
      {"chain", Val::arrOf({Val("TestService"), Val("IOService"), Val("IORegistryEntry"), Val("OSObject")})},
      {"id", Val(2)},
      {"planes", Val(1)},
      {"props", Val::dictOf({
          {"display-scale", Val::data(std::string("\x03\0\0\0", 4))},
          {"Numeric", Val(100)},
          {"Flag", Val(true)},
          {"Text", Val("hello")},
          {"Blob", Val::data(std::string("\x01\x02", 2))},
      })},
      {"children", Val::arrOf({})},
  });
  Val mouseDevice = Val::dictOf({
      {"name", Val("mouse-device")},
      {"class", Val("IOHIDDevice")},
      {"id", Val(5)},
      {"planes", Val(1)},
      {"props", Val::dictOf({{"DeviceUsagePairs", Val::arrOf({usage_pair(2), usage_pair(1)})}})},
      {"children", Val::arrOf({hid_node("mouse", 6, 1, 2, true)})},
  });
  Val camera = Val::dictOf({
      {"name", Val("iDroidCamera")}, {"class", Val("AppleCamera")}, {"id", Val(7)},
      {"chain", Val::arrOf({Val("AppleCamera"), Val("IOService")})},
  });
  Val rootVal = Val::dictOf({
      {"name", Val("Root")},
      {"class", Val("IORegistryEntry")},
      {"chain", Val::arrOf({Val("IORegistryEntry"), Val("OSObject")})},
      {"id", Val(1)},
      {"planes", Val(3)},
      {"props", Val::dictOf({})},
      {"children", Val::arrOf({service, hid_node("pointer", 3, 1, 2),
                               hid_node("touchscreen", 4, 0xD, 4), mouseDevice, camera})},
  });
  std::string registry = std::string("\xd3\x00\x00\x00", 4);
  encode(rootVal, true, registry);
  if (FILE* f = fopen(file, "wb")) {
    fwrite(registry.data(), 1, registry.size(), f);
    fclose(f);
  } else {
    fprintf(stderr, "cannot write %s\n", file);
    return 2;
  }

  shm::init();
  iokit::init();
  path::set_root(root);

  // The registry loads once per process. Check the camera's class chain on
  // separate boots, including a GPU available only to wallpaper providers.
  std::string cameraClass;
  putCStr(cameraClass, "AppleCamera");
  constexpr int32_t notFound = static_cast<int32_t>(0xe00002f0);
  for (bool excluded : {false, true}) {
    pid_t child = fork();
    if (child == 0) {
      gpu::available = true;
      gpu::excluded = excluded;
      _exit(ask(2860, 0, cameraClass) == (excluded ? notFound : 0) ? 0 : 1);
    }
    int status = 0;
    expect(excluded ? "camera excluded" : "camera accelerated",
           child > 0 && waitpid(child, &status, 0) == child && status == 0, 1);
  }

  // Run before the parent's first IOKit call so these threads race on load().
  pthread_t threads[kThreads];
  for (int i = 0; i < kThreads; ++i)
    pthread_create(&threads[i], nullptr, use_services, reinterpret_cast<void*>(static_cast<uintptr_t>(i)));
  for (pthread_t t : threads) pthread_join(t, nullptr);
  expect("threads at once: matches of another's iterator", g_wrong_match.load(), 0);
  expect("threads at once: connections to another's service", g_wrong_connection.load(), 0);

  expect("camera without GPU", ask(2860, 0, cameraClass), notFound);

  std::string payload;
  // io_registry_entry_get_property_bytes (2812): a bool is "Yes"/"No", as XNU's
  // is_io_registry_entry_get_property_bytes makes it; a missing property is
  // kIOReturnNoResources; a buffer too small is kIOReturnIPCError, with nothing copied.
  std::string flag;
  putCStr(flag, "Flag");
  put32(flag, 16);
  expect("get_property_bytes bool", ask(2812, 1, flag, &payload), 0);
  if (payload.size() < 4 || u32At(payload, 0) != 4 || payload.substr(4, 4) != std::string("Yes\0", 4)) {
    printf("FAIL get_property_bytes bool: the payload is not Yes\\0\n");
    ++failures;
  }
  std::string scale;
  putCStr(scale, "display-scale");
  put32(scale, 4);
  expect("chosen display-scale", ask(2812, 1, scale, &payload), 0);
  if (payload.size() < 8 || u32At(payload, 0) != 4 || u32At(payload, 4) != 2) {
    printf("FAIL chosen display-scale: expected 2x\n");
    ++failures;
  }
  std::string miss;
  putCStr(miss, "Missing");
  put32(miss, 16);
  expect("get_property_bytes missing", ask(2812, 1, miss), kIOReturnNoResources);
  std::string text;
  putCStr(text, "Text");
  put32(text, 2);
  expect("get_property_bytes short buffer", ask(2812, 1, text), kIOReturnIPCError);

  test_touch_startup();

  auto matchMouse = [&](std::vector<Val> pairs) {
    std::string matching("\xd3\0\0\0", 4);
    encode(Val::dictOf({{"IOProviderClass", Val("IOHIDEventService")},
                        {"DeviceUsagePairs", Val::arrOf(std::move(pairs))}}), true, matching);
    std::string inband;
    put32(inband, matching.size());
    inband += matching;
    int ret = ask(2882, 5, inband, &payload);
    return ret ? ret : static_cast<int>(u32At(payload, 0));
  };
  expect("mouse matches its secondary Mouse usage", matchMouse({usage_pair(1)}), 1);
  expect("mouse does not match Keyboard", matchMouse({usage_pair(6)}), 0);
  expect("mouse matches one of the requested usages", matchMouse({usage_pair(6), usage_pair(2)}), 1);

  std::string missingClass;
  const char* missingXml = "<dict><key>IOProviderClass</key><string>BNBMouseDevice</string></dict>";
  putCStr(missingClass, missingXml);
  uint32_t port;
  expect("get_matching_services accepts an absent class", ask(2804, 0, missingClass, nullptr, mig::Kobj::kIoMain, &port), 0);
  expect("get_matching_services returns a null iterator for an absent class", port, 0);
  std::string notify;
  putCStr(notify, "IOServiceFirstMatch");
  notify += missingClass;
  expect("notification accepts an absent class", ask(2849, 0, notify, nullptr, mig::Kobj::kIoMain, &port), 0);
  expect("notification keeps its iterator even without current matches", port != 0 && port != UINT32_MAX, 1);

  test_mouse_hotplug();

  std::string rm = std::string("rm -rf ") + root;
  system(rm.c_str());

  printf(failures ? "FAILED\n" : "done\n");
  return failures != 0;
}
