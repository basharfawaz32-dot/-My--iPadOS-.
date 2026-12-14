// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <atomic>
#include <cstdint>

namespace idroid::avc {
inline bool requested = false;
inline std::atomic<bool> registered{false};
inline constexpr char kService[] = "/usr/libexec/videocodecd";
inline constexpr char kDevice[] = "/dev/idroid-avc";

// iPhone14,7 24B156. VTRegisterVideoDecoderWithInfo and dlsym are guest exports.
// The avc1 factory is the registration argument observed on this cache. Never
// assume the same entry points or decoder ABI on another release or device.
inline constexpr uint64_t kCacheFingerprint = 0x8f9fb4f80a791a26ull;  // FNV-1a of the release cache UUID
inline constexpr uintptr_t kRegistration = 0x18e93db08;
inline constexpr uintptr_t kFactory = 0x245fc5234;
inline constexpr uintptr_t kResolve = 0x18046058c;

// Called in guest context, with the VideoToolbox decoder factory ABI.
int create(unsigned codec, void* allocator, void** decoder);
}  // namespace idroid::avc
