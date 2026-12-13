// SPDX-License-Identifier: GPL-3.0-or-later

#include "wallpaper_jpeg.h"

#ifdef IDROID_EMBEDDED_WALLPAPER_JPEG

#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <sys/mman.h>
#include <unistd.h>

#include "../guest/wallpaper/jpeg_abi.h"
#include "loader.h"
#include "log.h"
#include "path.h"
#include "vm.h"

extern "C" const unsigned char wallpaper_jpeg_start[], wallpaper_jpeg_end[];

namespace idroid::wallpaper_jpeg {
namespace {

constexpr char kProvider[] =
    "/System/Library/ExtensionKit/Extensions/PhotosPosterProvider.appex/PhotosPosterProvider";

// The little-endian metadata from tools/fwprep/cache.go. It is read once per
// shared-cache mapping and inherited by processes that reuse that mapping.
struct Metadata {
  char magic[8];
  uint8_t uuid[16];
  uint64_t base, proxy, exporter;
  WallpaperJpegAPI api;
  uint32_t proxy_words[3], padding;
};
static_assert(sizeof(Metadata) == 264);
Metadata patch{};

}  // namespace

void load_metadata(const char* cache_dir) {
  patch = {};
  char filename[path::kMax];
  int length = snprintf(filename, sizeof filename, "%s/idroid-wallpaper-jpeg", cache_dir);
  if (length < 0 || static_cast<size_t>(length) >= sizeof filename) return;
  int fd = open(filename, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
  if (fd < 0) return;
  Metadata candidate{};
  ssize_t n = read(fd, &candidate, sizeof candidate);
  char extra;
  bool exact = n == sizeof candidate && read(fd, &extra, 1) == 0;
  close(fd);
  if (!exact || memcmp(candidate.magic, "IDRJPEG1", sizeof candidate.magic) ||
      memcmp(candidate.uuid, loader::g_cache.uuid, sizeof candidate.uuid) ||
      candidate.base != loader::g_cache.base || (candidate.proxy | candidate.exporter) & 3 ||
      !loader::cache_readonly_range(candidate.proxy, sizeof candidate.proxy_words) ||
      !loader::cache_readonly_range(candidate.exporter, 4 * sizeof(uint32_t)))
    return;
  uint64_t addresses[sizeof candidate.api / sizeof(uint64_t)];
  memcpy(addresses, &candidate.api, sizeof addresses);
  for (uint64_t address : addresses)
    if (address < candidate.base || address - candidate.base >= loader::g_cache.size)
      return;
  patch = candidate;
}

bool applies(const char* path) {
  return patch.exporter && strcmp(path, kProvider) == 0;
}

void install(const char* path) {
  if (!applies(path)) return;
  const size_t code_size = wallpaper_jpeg_end - wallpaper_jpeg_start;
  constexpr size_t trampoline_size = 2 * sizeof(uint32_t);
  const size_t api_offset = (trampoline_size + code_size + 7) & ~size_t{7};
  const size_t size = api_offset + sizeof patch.api;
  uint64_t helper = 0;
  if (!code_size || size > vm::kPage || vm::map_anon(&helper, size, 0, 1, PROT_READ | PROT_WRITE))
    return;

  // The trampoline supplies the fourth argument and tail-calls the helper.
  // The guest's original three arguments and return address are preserved.
  const uint32_t offset = static_cast<uint32_t>(api_offset);
  const uint32_t trampoline[] = {
      0x10000003 | (offset & 3) << 29 | (offset >> 2) << 5,  // adr x3, api
      0x14000001,  // b helper_body
  };
  auto* memory = reinterpret_cast<char*>(helper);
  memcpy(memory, trampoline, sizeof trampoline);
  memcpy(memory + trampoline_size, wallpaper_jpeg_start, code_size);
  memcpy(memory + api_offset, &patch.api, sizeof patch.api);
  if (vm::protect(helper, size, PROT_READ | PROT_EXEC)) {
    vm::deallocate(helper, size);
    return;
  }
  __builtin___clear_cache(memory, memory + size);

  // Private RX mappings keep the on-disk cache and other clients intact.
  const uint32_t jump[] = {
      0xd2800010 | static_cast<uint32_t>((helper & 0xffff) << 5),
      0xf2a00010 | static_cast<uint32_t>(((helper >> 16) & 0xffff) << 5),
      0xf2c00010 | static_cast<uint32_t>(((helper >> 32) & 0xffff) << 5),
      0xd61f0200,  // br x16
  };
  uint32_t original[sizeof jump / sizeof jump[0]];
  memcpy(original, reinterpret_cast<const void*>(patch.exporter), sizeof original);
  if (!vm::write_code(patch.exporter, jump, sizeof jump)) {
    vm::deallocate(helper, size);
    return;
  }
  if (!vm::write_code(patch.proxy, patch.proxy_words, sizeof patch.proxy_words)) {
    if (vm::write_code(patch.exporter, original, sizeof original))
      vm::deallocate(helper, size);
    return;
  }
  ILOG(kLoad, "PhotosPosterProvider: installed static JPEG wallpaper encoder");
}

}  // namespace idroid::wallpaper_jpeg

#else

namespace idroid::wallpaper_jpeg {

// Firmware-free host tests compile the kernel sources without the embedded encoder.
void load_metadata(const char*) {}
bool applies(const char*) { return false; }
void install(const char*) {}

}  // namespace idroid::wallpaper_jpeg

#endif
