// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

// Temporary instrumented builds only. At the top of iokit.cpp include this
// header. In deliver_reports construct carplay_touch_load::Source load before
// the loop and replace the pop/wait section with:
//   auto report = load.next(*g_user_reports);
// Set IDROID_TOUCH_TEST to a dedicated, absent absolute path. With the
// external Settings list visible, touch that file as the app UID. Never arm
// the test on an unknown screen. This exercises guest HID delivery, rendering,
// encoding and projection, not the receiver's upstream input transport.

#include "../../kernel/commpage.h"
#include "../../kernel/hid_digitizer.h"
#include "../../kernel/log.h"
#include "../../kernel/shm.h"

#include <cstdlib>
#include <sys/stat.h>
#include <unistd.h>

namespace carplay_touch_load {

constexpr unsigned hz = 120, samples = 12 * hz;
constexpr uint64_t ticks = idroid::commpage::kFrequency / hz;
static_assert(ticks * hz == idroid::commpage::kFrequency);

// One continuous finger. Use a triangle wave so that even at the ends
// there is no dwell, repeated tap or slow approach to bias the frame count.
constexpr digitizer::Report position(unsigned sample, uint64_t timestamp) {
  constexpr unsigned half = hz / 2;
  const unsigned p = sample % hz;
  const unsigned travel = p <= half ? p : hz - p;
  const auto y = uint16_t(7000 - (4100 * travel + half / 2) / half);
  return {timestamp, false, {1, 10000, 10000}, {{true, 4500, y}, {}}};
}
static_assert(position(0, 1).contacts[0].y == 7000);
static_assert(position(hz / 2, 1).contacts[0].y == 2900);
static_assert(position(hz, 1).contacts[0].y == 7000);

class Source {
 public:
  template <class Shared>
  digitizer::Report next(Shared& shared) {
    for (;;) {
      const auto seen = shared.changed.load();
      bool interrupted = false;
      {
        idroid::shm::Hold hold(shared.lock);
        if (shared.queue.count) {
          // Leave the real report queued until the test finger is cancelled.
          if (running_) {
            interrupted = true;
          } else {
            digitizer::Report r{};
            shared.queue.pop(r);
            if (r.screen.count) physical_ = !r.cancel && r.active();
            return r;
          }
        }
      }
      if (interrupted) return stop(true);
      if (!running_) {
        if (!marker_ || marker_[0] != '/' || physical_) {
          idroid::shm::wait(&shared.changed, seen, -1);
          continue;
        }
        if (!claim()) {
          idroid::shm::wait(&shared.changed, seen, 100000000);
          continue;
        }
        marker_ = nullptr;  // once per process, even on interruption
        running_ = true;
        start_ = idroid::commpage::absolute_time();
        idroid::logf("CP-LOAD start ticks=%llu", (unsigned long long)start_);
      }
      const uint64_t now = idroid::commpage::absolute_time();
      const uint64_t elapsed = now - start_;
      if (elapsed >= samples * ticks) return stop(false);
      if (elapsed < next_ * ticks) {
        const uint64_t delay = next_ * ticks - elapsed;
        const int64_t ns = (delay * 1000000000ull + idroid::commpage::kFrequency - 1) /
                           idroid::commpage::kFrequency;
        idroid::shm::wait(&shared.changed, seen, ns);
        continue;
      }
      // Skip missed deadlines rather than replaying a burst of late moves.
      const unsigned sample = static_cast<unsigned>(elapsed / ticks);
      next_ = sample + 1;
      ++sent_;
      return position(sample, now);
    }
  }

 private:
  bool claim() const {
    struct stat s{};
    return !lstat(marker_, &s) && S_ISREG(s.st_mode) && s.st_uid == geteuid() &&
           !s.st_size && s.st_nlink == 1 && !unlink(marker_);
  }

  digitizer::Report stop(bool interrupted) {
    running_ = false;
    const auto now = idroid::commpage::absolute_time();
    idroid::logf("CP-LOAD %s ticks=%llu elapsed_ms=%.1f reports=%u",
                 interrupted ? "interrupted" : "done", (unsigned long long)now,
                 (now - start_) * 1000.0 / idroid::commpage::kFrequency, sent_);
    // Cancel rather than lift, including on a scheduler stall after down.
    return {now, false, {1, 10000, 10000}, {}, true};
  }

  const char* marker_ = std::getenv("IDROID_TOUCH_TEST");
  uint64_t start_ = 0;
  unsigned next_ = 0, sent_ = 0;
  bool running_ = false, physical_ = false;
};
}  // namespace carplay_touch_load
