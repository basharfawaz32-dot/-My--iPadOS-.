// SPDX-License-Identifier: GPL-3.0-or-later

// Host test for vm::make_shareable and vm::share_at on sparse anonymous mappings:
// verifies populated pages preserve their contents and share future writes across aliases,
// while untouched pages remain unpopulated sparse holes instead of faulting in the full range.
//   scripts/test-host.sh
#include <sys/mman.h>
#include <unistd.h>

#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

#include "../../kernel/identity.h"
#include "../../kernel/log.h"
#include "../../kernel/memobj.h"
#include "../../kernel/shm.h"
#include "../../kernel/vm.h"

namespace idroid {

uint32_t g_log_mask = 0;
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
  abort();
}

namespace identity {
bool mac() { return false; }
}  // namespace identity

namespace memobj {
bool prepare_write(uint64_t, uint64_t) { return false; }
void forget_region(uint64_t, uint64_t) {}
void on_unmap(uint64_t, uint64_t) {}
void on_protect(uint64_t, uint64_t, int) {}
void reset_local() {}
}  // namespace memobj

}  // namespace idroid

using namespace idroid;

static int g_fails = 0;
static void check(bool ok, const char* what) {
  printf("  %-62s %s\n", what, ok ? "ok" : "FAIL");
  if (!ok) ++g_fails;
}

int main() {
  printf("shareabletest:\n");
  constexpr uint64_t kLen = 32ull << 20;  // 32 MiB sparse anonymous region
  const long hpage_raw = sysconf(_SC_PAGESIZE);
  const size_t hpage = hpage_raw > 0 ? static_cast<size_t>(hpage_raw) : 4096u;

  void* src_p = mmap(nullptr, kLen, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  void* dst_p = mmap(nullptr, kLen, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
  check(src_p != MAP_FAILED && dst_p != MAP_FAILED, "reserve 32 MiB source and destination ranges");
  if (src_p == MAP_FAILED || dst_p == MAP_FAILED) return 1;

  const uint64_t src = reinterpret_cast<uint64_t>(src_p);
  const uint64_t dst = reinterpret_cast<uint64_t>(dst_p);

  // Touch only 3 scattered pages out of 32 MiB.
  auto* b_src = static_cast<volatile uint8_t*>(src_p);
  b_src[0] = 0x5A;
  b_src[16 * vm::kPage + 123] = 0xC3;
  b_src[kLen - 7] = 0xE7;

  check(vm::make_shareable(src, kLen, PROT_READ | PROT_WRITE), "make_shareable succeeds on 32 MiB sparse mapping");
  check(vm::share_at(src, kLen, dst), "share_at remaps shared memfd to alias");

  // Count resident host pages via mincore: untouched pages must remain unallocated holes.
  const size_t npages = kLen / hpage;
  std::vector<unsigned char> vec(npages, 0);
  int mc = mincore(src_p, kLen, vec.data());
  size_t resident = 0;
  for (unsigned char v : vec)
    if (v & 1u) ++resident;
  // 3 touched guest pages span at most 3 * (16 KiB / 4 KiB) = 12 host pages (plus any kernel fault-around <= 64).
  check(mc == 0 && resident > 0 && resident <= 128,
        "untouched holes stay sparse after make_shareable");

  auto* b_dst = static_cast<volatile uint8_t*>(dst_p);
  check(b_dst[0] == 0x5A && b_dst[16 * vm::kPage + 123] == 0xC3 && b_dst[kLen - 7] == 0xE7 &&
            b_dst[8 * vm::kPage] == 0,
        "populated bytes and untouched zero holes match in alias");

  // Writes to both populated pages and previously untouched sparse holes propagate both ways.
  b_src[16 * vm::kPage + 123] = 0x19;
  b_dst[64 * vm::kPage + 9] = 0x8D;
  check(b_dst[16 * vm::kPage + 123] == 0x19 && b_src[64 * vm::kPage + 9] == 0x8D,
        "writes to populated and sparse pages are shared across both mappings");

  munmap(dst_p, kLen);
  munmap(src_p, kLen);
  printf("shareabletest: %s\n", g_fails ? "FAILED" : "all ok");
  return g_fails ? 1 : 0;
}
