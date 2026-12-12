// SPDX-License-Identifier: GPL-3.0-or-later

// The display link: the panel's pictures as the buffers the GPU drew them into, handed to the
// program that shows them with no copy. The GPU's host process draws each presented frame into
// an AHardwareBuffer (a Vulkan swapchain image) and sends the buffer's handle; the Android app
// gives it to SurfaceFlinger as its panel layer's buffer and says when it is off the screen, so
// the swapchain takes it back.
//
// A SOCK_SEQPACKET unix socket the app listens on, in the abstract namespace (IDROID_DISPLAY_LINK_NAME):
// one message a packet, 32-bit little-endian words. An app and a host of different users (a
// host run from adb's shell) cannot connect to each other; then a relay of the app's user
// carries the packets and their file descriptors between them (tools/display-relay.c).
//
// Host to app:
//   a buffer:  'IDBF', id low, id high, width, height. The next packet is the buffer's handle,
//              as AHardwareBuffer_sendHandleToUnixSocket writes it. Sent once a buffer, before
//              its first frame.
//   a frame:   'IDFR', id low, id high, sequence, flags. Bit 0 says the packet carries an
//              acquire fence. Bit 1 says this host accepts release fences and retains frames
//              until they are released even if the app's layer goes away.
// App to host:
//   released:  'IDRL', sequence, flags. Bit 0 says exactly one release fence is attached.
//              With flags 0 the frame is already safe to reuse. A mismatched packet never
//              releases the frame.
//   showing:   'IDSH', 1 or 0, supports release fences (1 or 0). Sent at connection, at
//              each surface change, and when the display refresh rate changes. Word c is the
//              protocol version (kDisplayVersion). Version 1 apps mark attached release fences
//              and acknowledge only after release. Word d is the panel refresh rate in
//              millihertz (0 if unspecified, in which case the host keeps its 60 Hz default).
//              A host that requires version 1 uses the copied panel link with older apps.
//
// Plain C, so the app's native side, the relay and the host all include it.
#pragma once
#include <stdint.h>

#define IDROID_DISPLAY_LINK_NAME "idroid-display"

enum {
  kDisplayBuffer = 0x46424449,    // 'IDBF'
  kDisplayFrame = 0x52464449,     // 'IDFR'
  kDisplayReleased = 0x4c524449,  // 'IDRL'
  kDisplayShowing = 0x48534449,   // 'IDSH'
};

enum {
  kDisplayAcquireFence = 1u << 0,
  kDisplayReleaseFences = 1u << 1,
  kDisplayReleaseFence = 1u << 0,
};

enum { kDisplayVersion = 1 };

struct DisplayPacket {
  uint32_t magic;
  uint32_t a, b, c, d;  // as the message's kind says, in its order
};

// Shared LRU slot selection for the app's cached AHardwareBuffer table.
// Picks (1) the existing slot for `id`, (2) the first empty slot, or (3) the least-recently-used
// non-active slot (protecting `active_id` when `has_active` is nonzero).
struct DisplayCacheEntry {
  uint64_t id;
  uint64_t last_used;
  int occupied;
};

static inline int display_cache_select_slot(const struct DisplayCacheEntry* entries, int count, uint64_t id,
                                            int has_active, uint64_t active_id) {
  int empty = -1;
  int lru = -1;
  uint64_t lru_used = UINT64_MAX;
  for (int i = 0; i < count; ++i) {
    if (entries[i].occupied) {
      if (entries[i].id == id) return i;
      if (has_active && entries[i].id == active_id) continue;
      if (lru < 0 || entries[i].last_used < lru_used) {
        lru = i;
        lru_used = entries[i].last_used;
      }
    } else if (empty < 0) {
      empty = i;
    }
  }
  if (empty >= 0) return empty;
  return lru >= 0 ? lru : 0;
}

// Computes the ADPF target work duration (in nanoseconds) for the app's display link thread
// from the guest-requested rate and the Android display's observed active refresh rate.
// Clamps to [10 Hz, 240 Hz] and defaults to 60 Hz when neither rate is valid.
static inline int64_t display_hint_target_ns(float requested_hz, float display_hz) {
  float hz = 0.0f;
  const int has_req = requested_hz >= 10.0f && requested_hz <= 240.0f;
  const int has_disp = display_hz >= 10.0f && display_hz <= 240.0f;
  if (has_req && has_disp) {
    hz = requested_hz < display_hz ? requested_hz : display_hz;
  } else if (has_req) {
    hz = requested_hz;
  } else if (has_disp) {
    hz = display_hz;
  } else {
    hz = 60.0f;
  }
  return (int64_t)(1000000000.0 / (double)hz);
}

// Adjusts the reported ADPF work duration after an idle gap (> 250 ms) so the governor ramps
// CPU frequencies immediately on gesture start instead of dropping the first frames.
static inline int64_t display_hint_effective_work_ns(int64_t work_ns, int64_t target_ns, int64_t idle_gap_ns) {
  const int64_t kIdleGapNs = 250000000LL;
  if (work_ns <= 0) return 0;
  if (idle_gap_ns > kIdleGapNs && target_ns > 0) {
    const int64_t boost = target_ns + target_ns / 2;
    return work_ns > boost ? work_ns : boost;
  }
  return work_ns;
}
