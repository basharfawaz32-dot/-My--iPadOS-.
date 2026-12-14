// SPDX-License-Identifier: GPL-3.0-or-later
// Build with app/surface_avc.cpp -Iapp -lEGL -lGLESv2 -landroid -lmediandk -llog -ldl
// Usage: surface_avc_bench [output.h264] [paced|fast] [frames] [queue depth 1..3]
// Picture quadrants: red, green, blue, white. A black marker at the top
// cycles through x=32, 192, 352 to expose dropped or reordered pictures.
#include "surface_avc.h"

#include <android/hardware_buffer.h>
#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <memory>
#include <poll.h>
#include <thread>
#include <unistd.h>

namespace {
using Clock = std::chrono::steady_clock;
constexpr int width = 1920, height = 1080;
struct Source {
  AHardwareBuffer* buffer = nullptr;
  int fence = -1;
  bool ready() {
    if (fence < 0) return true;
    pollfd p{fence, POLLIN, 0};
    const int n = poll(&p, 1, 1000);
    close(fence);
    fence = -1;
    return n == 1 && p.revents == POLLIN;
  }
  ~Source() {
    if (fence >= 0) close(fence);
    if (buffer) AHardwareBuffer_release(buffer);
  }
  bool init(int slot) {
    AHardwareBuffer_Desc d{};
    d.width = width;
    d.height = height;
    d.layers = 1;
    d.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    d.usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
    if (AHardwareBuffer_allocate(&d, &buffer)) return false;
    AHardwareBuffer_describe(buffer, &d);
    void* data = nullptr;
    if (AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY, -1, nullptr, &data))
      return false;
    for (int y = 0; y < height; ++y) {
      auto* row = static_cast<uint32_t*>(data) + y * d.stride;
      std::fill_n(row, width/2, y < height/2 ? 0xff0000ffu : 0xffff0000u);
      std::fill_n(row + width/2, width/2, y < height/2 ? 0xff00ff00u : 0xffffffffu);
      if (y >= 32 && y < 160) std::fill_n(row + 32 + slot * 160, 128, 0xff000000u);
    }
    return AHardwareBuffer_unlock(buffer, nullptr) == 0;
  }
};

double ms(Clock::duration d) { return std::chrono::duration<double, std::milli>(d).count(); }
}  // namespace

int main(int argc, char** argv) {
  void* binder = dlopen("libbinder_ndk.so", RTLD_NOW);
  if (binder) {
    auto start = reinterpret_cast<void (*)()>(dlsym(binder, "ABinderProcess_startThreadPool"));
    if (start) start();
  }
  const bool paced = argc > 2 && !strcmp(argv[2], "paced");
  const int count = argc > 3 ? atoi(argv[3]) : 360;
  const int depth = argc > 4 ? atoi(argv[4]) : 3;
  if (count < 3 || count > 36000 || depth < 1 || depth > 3) return 1;
  std::unique_ptr<FILE, decltype(&fclose)> file(fopen(argc > 1 ? argv[1] : "/dev/null", "wb"), fclose);
  if (!file) return 2;
  Source sources[3];
  for (int i = 0; i < 3; ++i) if (!sources[i].init(i)) return 3;
  SurfaceAvc codec;
  if (!codec.open(width, height)) return 4;
  printf("%s %dx%d paced=%d depth=%d\n", codec.name(), width, height, paced, depth);
  std::vector<uint8_t> output;
  std::vector<double> submits, waits;
  int next = 0, fences = 0;
  auto start = Clock::now();
  auto receive = [&] {
    auto t = Clock::now();
    if (!codec.receive(100 + next, output, 1000) || output.empty()) {
      fprintf(stderr, "receive failed: %d\n", next);
      return false;
    }
    if (next++) waits.push_back(ms(Clock::now() - t));
    return fwrite(output.data(), 1, output.size(), file.get()) == output.size();
  };
  for (int i = 0; i < count; ++i) {
    if (i - next == depth && !receive()) return 5;
    int64_t pts = int64_t(i) * 1000000 / 60;
    if (paced) std::this_thread::sleep_until(start + std::chrono::microseconds(pts));
    Source& src = sources[i % 3];
    if (!src.ready()) return 6;
    auto t = Clock::now();
    if (!codec.submit(src.buffer, pts, i % 90 == 0, 100 + i, &src.fence)) {
      fprintf(stderr, "submit failed: %d\n", i);
      return 7;
    }
    if (src.fence >= 0) ++fences;
    if (i) submits.push_back(ms(Clock::now() - t));
  }
  while (next < count) if (!receive()) return 8;
  for (auto& src : sources) if (!src.ready()) return 9;
  double elapsed = ms(Clock::now() - start);
  std::sort(submits.begin(), submits.end());
  std::sort(waits.begin(), waits.end());
  printf("%d frames in %.3f ms (%.2f fps) fences=%d submit ms p50=%.3f p95=%.3f max=%.3f "
         "receive wait ms p50=%.3f p95=%.3f max=%.3f\n", next, elapsed, next*1000.0/elapsed, fences,
         submits[submits.size()/2], submits[submits.size()*95/100], submits.back(),
         waits[waits.size()/2], waits[waits.size()*95/100], waits.back());
  return fflush(file.get()) != 0;
}
