// SPDX-License-Identifier: GPL-3.0-or-later

// AVC decoder for the simulated iPhone. The callbacks below run on guest threads
// with guest TLS. Keep this translation unit freestanding: no host system calls,
// C++ runtime initialization, or host allocator. Ikernel provides the device fd.
//
// ABI sources: the CoreMedia, CoreVideo and VideoToolbox SDK interfaces and the
// CMBaseObject / VTVideoDecoder SPI declarations published by WebKit (r268805).
// On this arm64e cache CMBaseClassVersion is pointer-aligned. The emulator only
// selects this implementation for the cache and registration in kernel/avc.h.
#include "avc.h"

namespace idroid::avc {
namespace {
using Ref = void*;
using Size = unsigned long;
struct Dimensions {
  int width, height;
};
struct Table;
struct Video;
constexpr int kBadData = -12909, kUnsupported = -12910, kFailed = -12911;
constexpr unsigned kMaxBytes = 4 * 1024 * 1024, kCapacity = 64, k420v = 0x34323076;
constexpr unsigned kDoNotOutput = 2, kAsynchronous = 1, kDropped = 2;

using Factory = int (*)(unsigned, Ref, Ref*);
static auto original() { return reinterpret_cast<Factory>(kFactory); }

template <class F>
F symbol(const char* name) {
  auto resolve = reinterpret_cast<Ref (*)(Ref, const char*)>(kResolve);
  return reinterpret_cast<F>(resolve(reinterpret_cast<Ref>(-2), name));  // RTLD_DEFAULT
}

// Resolve once at creation. A missing interface leaves the original factory in charge.
struct Api {
  int (*open)(const char*, int);
  long (*send)(int, const void*, Size, int);
  long (*read)(int, void*, Size);
  int (*close)(int);
  Ref (*malloc)(Size);
  void (*free)(Ref);
  Ref (*CFRetain)(Ref);
  void (*CFRelease)(Ref);
  Ref (*CFNumberCreate)(Ref, long, const void*);
  Ref (*CFDictionaryCreate)(Ref, Ref*, Ref*, long, Ref, Ref);
  Ref kCFTypeDictionaryKeyCallBacks, kCFTypeDictionaryValueCallBacks;
  Ref *kCVPixelBufferWidthKey, *kCVPixelBufferHeightKey, *kCVPixelBufferPixelFormatTypeKey;
  Ref* kCVPixelBufferIOSurfacePropertiesKey;
  int (*CMDerivedObjectCreate)(Ref, const Table*, Ref, Ref*);
  Video* (*CMBaseObjectGetDerivedStorage)(Ref);
  Dimensions (*CMVideoFormatDescriptionGetDimensions)(Ref);
  int (*CMVideoFormatDescriptionGetH264ParameterSetAtIndex)(Ref, Size, const uint8_t**, Size*, Size*, int*);
  Ref (*CMSampleBufferGetDataBuffer)(Ref);
  Size (*CMBlockBufferGetDataLength)(Ref);
  int (*CMBlockBufferCopyDataBytes)(Ref, Size, Size, void*);
  Ref (*VTVideoDecoderGetClassID)();
  int (*VTDecoderSessionSetPixelBufferAttributes)(Ref, Ref);
  Ref (*VTDecoderSessionGetPixelBufferPool)(Ref);
  int (*VTDecoderSessionEmitDecodedFrame)(Ref, Ref, int, unsigned, Ref);
  int (*CVPixelBufferPoolCreatePixelBuffer)(Ref, Ref, Ref*);
  unsigned (*CVPixelBufferGetPixelFormatType)(Ref);
  Size (*CVPixelBufferGetPlaneCount)(Ref);
  int (*CVPixelBufferLockBaseAddress)(Ref, Size);
  uint8_t* (*CVPixelBufferGetBaseAddressOfPlane)(Ref, Size);
  Size (*CVPixelBufferGetBytesPerRowOfPlane)(Ref, Size);
  Size (*CVPixelBufferGetHeightOfPlane)(Ref, Size);
  int (*CVPixelBufferUnlockBaseAddress)(Ref, Size);

  bool load() {
#define RESOLVE(fn) \
  if (!(fn = symbol<decltype(fn)>(#fn))) return false
    RESOLVE(open);
    RESOLVE(send);
    RESOLVE(read);
    RESOLVE(close);
    RESOLVE(malloc);
    RESOLVE(free);
    RESOLVE(CFRetain);
    RESOLVE(CFRelease);
    RESOLVE(CFNumberCreate);
    RESOLVE(CFDictionaryCreate);
    RESOLVE(kCFTypeDictionaryKeyCallBacks);
    RESOLVE(kCFTypeDictionaryValueCallBacks);
    RESOLVE(kCVPixelBufferWidthKey);
    RESOLVE(kCVPixelBufferHeightKey);
    RESOLVE(kCVPixelBufferPixelFormatTypeKey);
    RESOLVE(kCVPixelBufferIOSurfacePropertiesKey);
    RESOLVE(CMDerivedObjectCreate);
    RESOLVE(CMBaseObjectGetDerivedStorage);
    RESOLVE(CMVideoFormatDescriptionGetDimensions);
    RESOLVE(CMVideoFormatDescriptionGetH264ParameterSetAtIndex);
    RESOLVE(CMSampleBufferGetDataBuffer);
    RESOLVE(CMBlockBufferGetDataLength);
    RESOLVE(CMBlockBufferCopyDataBytes);
    RESOLVE(VTVideoDecoderGetClassID);
    RESOLVE(VTDecoderSessionSetPixelBufferAttributes);
    RESOLVE(VTDecoderSessionGetPixelBufferPool);
    RESOLVE(VTDecoderSessionEmitDecodedFrame);
    RESOLVE(CVPixelBufferPoolCreatePixelBuffer);
    RESOLVE(CVPixelBufferGetPixelFormatType);
    RESOLVE(CVPixelBufferGetPlaneCount);
    RESOLVE(CVPixelBufferLockBaseAddress);
    RESOLVE(CVPixelBufferGetBaseAddressOfPlane);
    RESOLVE(CVPixelBufferGetBytesPerRowOfPlane);
    RESOLVE(CVPixelBufferGetHeightOfPlane);
    RESOLVE(CVPixelBufferUnlockBaseAddress);
#undef RESOLVE
    return true;
  }

  int connect() const { return open(kDevice, 2); }  // O_RDWR
};

struct Pending {
  Ref frame;
  unsigned tag, flags;
};

struct Video {
  Api api;
  Ref session, format;
  int fd;
  bool stopped;
  unsigned width, height, submitted, delivered;
  uint8_t *bytes, *image, *prime;
  Size capacity, primingBytes;
  Pending pending[kCapacity];

  bool writeAll(const void* data, Size left) {
    auto p = static_cast<const uint8_t*>(data);
    while (left) {
      // ikernel's send path suppresses SIGPIPE on a disconnected session.
      long n = api.send(fd, p, left, 0);
      if (n <= 0) return false;
      left -= n;
      p += n;
    }
    return true;
  }
  bool readAll(void* data, Size left) {
    auto p = static_cast<uint8_t*>(data);
    while (left) {
      long n = api.read(fd, p, left);
      if (n <= 0) return false;
      left -= n;
      p += n;
    }
    return true;
  }
  bool put(uint32_t v) {
    v = __builtin_bswap32(v);
    return writeAll(&v, 4);
  }
  bool get(uint32_t& v) {
    if (!readAll(&v, 4)) return false;
    v = __builtin_bswap32(v);
    return true;
  }
  void close() {
    if (fd >= 0) {
      api.close(fd);
      fd = -1;
    }
  }

  bool configure() {
    auto dim = api.CMVideoFormatDescriptionGetDimensions(format);
    if (dim.width <= 0 || dim.height <= 0 || dim.width > 4096 || dim.height > 4096 ||
        dim.width * dim.height > 4096 * 2304 || ((dim.width | dim.height) & 1))
      return false;
    width = dim.width;
    height = dim.height;
    if (!put(0x49415631) || !put(width) || !put(height)) return false;  // IAV1
    for (int i = 0; i < 2; i++) {
      const uint8_t* data = nullptr;
      Size size = 0, count = 0;
      int length = 0;
      if (api.CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, i, &data, &size, &count, &length) ||
          count != 2 || length != 4 || size < 2 || size > 65535 || !data || !put(size) || !writeAll(data, size))
        return false;
    }
    uint32_t status;
    if (!get(status) || status != 0) return false;
    if (!image) image = static_cast<uint8_t*>(api.malloc(width * height * 3 / 2));
    return image != nullptr;
  }

  int attributes() {
    unsigned pixelFormat = k420v;
    Ref keys[] = {*api.kCVPixelBufferWidthKey, *api.kCVPixelBufferHeightKey,
                  *api.kCVPixelBufferPixelFormatTypeKey, *api.kCVPixelBufferIOSurfacePropertiesKey};
    Ref values[] = {api.CFNumberCreate(nullptr, 3, &width), api.CFNumberCreate(nullptr, 3, &height),
                    api.CFNumberCreate(nullptr, 3, &pixelFormat),
                    // 相册取首帧时，CoreVideo 会向副本追加 IOSurface 属性，需保留键和值。
                    api.CFDictionaryCreate(nullptr, nullptr, nullptr, 0, api.kCFTypeDictionaryKeyCallBacks,
                                           api.kCFTypeDictionaryValueCallBacks)};
    Ref attrs = nullptr;
    if (values[0] && values[1] && values[2] && values[3])
      attrs = api.CFDictionaryCreate(nullptr, keys, values, 4, api.kCFTypeDictionaryKeyCallBacks,
                                     api.kCFTypeDictionaryValueCallBacks);
    for (auto v : values)
      if (v) api.CFRelease(v);
    if (!attrs) return kFailed;
    int rc = api.VTDecoderSessionSetPixelBufferAttributes(session, attrs);
    api.CFRelease(attrs);
    return rc;
  }

  int copyImage(Ref buffer) {
    if (api.CVPixelBufferGetPixelFormatType(buffer) != k420v || api.CVPixelBufferGetPlaneCount(buffer) != 2 ||
        api.CVPixelBufferLockBaseAddress(buffer, 0))
      return kFailed;
    int rc = 0;
    const uint8_t* src = image;
    // 管道使用紧凑 NV12，两平面按客体返回的行距分别写入。
    for (int p = 0; p < 2; p++) {
      auto dst = api.CVPixelBufferGetBaseAddressOfPlane(buffer, p);
      Size stride = api.CVPixelBufferGetBytesPerRowOfPlane(buffer, p);
      Size rows = p ? height / 2 : height;
      if (!dst || stride < width || api.CVPixelBufferGetHeightOfPlane(buffer, p) < rows) {
        rc = kFailed;
        break;
      }
      for (Size y = 0; y < rows; y++, src += width) __builtin_memcpy(dst + y * stride, src, width);
    }
    if (api.CVPixelBufferUnlockBaseAddress(buffer, 0)) rc = kFailed;
    return rc;
  }

  int emit(Pending p) {
    if (!p.frame) return 0;  // reference frame replayed after a preview drain
    Ref buffer = nullptr;
    int rc = 0;
    if (!(p.flags & kDoNotOutput)) {
      Ref pool = api.VTDecoderSessionGetPixelBufferPool(session);
      if (!pool || api.CVPixelBufferPoolCreatePixelBuffer(nullptr, pool, &buffer) || !buffer)
        rc = kFailed;
      else
        rc = copyImage(buffer);
    }
    int sent = api.VTDecoderSessionEmitDecodedFrame(session, p.frame, rc, buffer && !rc ? 0u : kDropped,
                                                    rc ? nullptr : buffer);
    if (buffer) api.CFRelease(buffer);
    return rc ? rc : sent;
  }

  int receive() {
    uint32_t tag;
    while (get(tag)) {
      if (!tag) return 0;
      Pending p = pending[tag % kCapacity];
      if (p.tag != tag || !readAll(image, width * height * 3 / 2)) return kFailed;
      pending[tag % kCapacity] = {};
      ++delivered;
      if (int rc = emit(p)) return rc;
    }
    return kFailed;
  }

  // The reply stream has no resynchronization marker. Complete previously
  // accepted tokens once and never reuse this session after a partial transfer.
  int fail(int rc, unsigned current = 0) {
    stopped = true;
    close();
    for (auto& slot : pending) {
      Pending p = slot;
      slot = {};
      if (p.frame && p.tag != current)
        api.VTDecoderSessionEmitDecodedFrame(session, p.frame, rc, kDropped, nullptr);
    }
    return rc;
  }

  int submit(Ref frame, unsigned flags, const uint8_t* data, Size n, unsigned* info) {
    unsigned tag = ++submitted;
    Pending& p = pending[tag % kCapacity];
    if (p.tag || !tag) return fail(kFailed);
    p = {frame, tag, flags};
    if (!put(n) || !put(tag) || !writeAll(data, n)) return fail(kFailed, tag);
    if (int rc = receive()) {
      bool emitted = p.tag != tag;
      fail(rc, tag);
      return emitted ? 0 : rc;
    }
    if (info && p.tag == tag) *info = kAsynchronous;
    return 0;
  }
};

// VideoToolbox owns the object and the frame tokens. A token must follow its
// input sample even when MediaCodec returns images in presentation order.
Video* video(Ref obj) {
  auto storage = symbol<Video* (*)(Ref)>("CMBaseObjectGetDerivedStorage");
  return storage(obj);
}
int invalidate(Ref obj) {
  Video& v = *video(obj);
  v.stopped = true;
  v.close();
  return 0;
}
void finalize(Ref obj) {
  Video& v = *video(obj);
  v.close();
  v.api.free(v.image);
  v.api.free(v.bytes);
  v.api.free(v.prime);
  if (v.format) v.api.CFRelease(v.format);
}

int start(Ref obj, Ref session, Ref format) {
  Video& v = *video(obj);
  if (v.stopped || v.format) return kUnsupported;
  v.session = session;
  v.format = v.api.CFRetain(format);
  if (!v.configure()) return v.fail(kUnsupported);
  int rc = v.attributes();
  return rc ? v.fail(rc) : 0;
}

// Only the four-byte lengths advertised in the format description are accepted.
bool annexB(uint8_t* bytes, Size n, bool& idr) {
  for (Size pos = 0; pos < n;) {
    if (n - pos < 4) return false;
    uint32_t size;
    __builtin_memcpy(&size, bytes + pos, 4);
    size = __builtin_bswap32(size);
    if (!size || size > n - pos - 4) return false;
    if ((bytes[pos + 4] & 31) == 5) idr = true;
    uint32_t prefix = 0x01000000;
    __builtin_memcpy(bytes + pos, &prefix, 4);
    pos += 4 + size;
  }
  return true;
}

int decode(Ref obj, Ref frame, Ref sample, unsigned flags, unsigned* info) {
  Video& v = *video(obj);
  if (info) *info = 0;
  if (v.stopped || !v.format) return kFailed;
  Ref block = v.api.CMSampleBufferGetDataBuffer(sample);
  if (!block) return kBadData;
  Size n = v.api.CMBlockBufferGetDataLength(block);
  if (!n || n > kMaxBytes) return kBadData;
  if (n > v.capacity) {
    auto data = static_cast<uint8_t*>(v.api.malloc(n));
    if (!data) return kFailed;
    v.api.free(v.bytes);
    v.bytes = data;
    v.capacity = n;
  }
  bool idr = false;
  if (v.api.CMBlockBufferCopyDataBytes(block, 0, n, v.bytes) || !annexB(v.bytes, n, idr)) return kBadData;

  // AVPlayer drains the initial preview before continuing the same session.
  // Re-prime the new codec with that IDR, never emit the preview twice.
  if (v.fd < 0) {
    if (!idr && !v.prime) return v.fail(kFailed);
    v.fd = v.api.connect();
    if (v.fd < 0 || !v.configure()) return v.fail(kFailed);
    v.submitted = v.delivered = 0;
    if (!idr && v.submit(nullptr, 0, v.prime, v.primingBytes, nullptr)) return kFailed;
  }
  v.api.free(v.prime);
  v.prime = nullptr;
  if (idr) {
    v.prime = static_cast<uint8_t*>(v.api.malloc(n));
    if (!v.prime) return v.fail(kFailed);
    __builtin_memcpy(v.prime, v.bytes, n);
    v.primingBytes = n;
  }
  return v.submit(frame, flags, v.bytes, n, info);
}

int finish(Ref obj) {
  Video& v = *video(obj);
  // A drain with no delayed frames must preserve the active reference chain.
  if (v.stopped) return kFailed;
  if (v.fd < 0 || v.delivered == v.submitted) return 0;
  int rc = v.put(0) ? v.receive() : kFailed;
  v.close();
  if (rc || v.submitted != v.delivered) return v.fail(rc ? rc : kFailed);
  return 0;
}

struct Base {
  Size version, size;
  Ref equal;
  int (*invalidate)(Ref);
  void (*finalize)(Ref);
  Ref description, copy, set, barrier, protocols;
};
struct Decoder {
  Size version;
  decltype(&start) startSession;
  decltype(&decode) decodeFrame;
  Ref supported, properties, serializable, accepts;
  decltype(&finish) finishDelayedFrames;
  Ref reserved[3];
};
struct Table {
  Ref reserved;
  const Base* base;
  const Decoder* video;
};
constexpr Base base = {1,       sizeof(Video), nullptr, invalidate, finalize,
                       nullptr, nullptr,       nullptr, nullptr,    nullptr};
constexpr Decoder decoder = {3, start, decode, nullptr, nullptr, nullptr, nullptr, finish, {}};
constexpr Table table = {nullptr, &base, &decoder};
}  // namespace

int create(unsigned type, Ref allocator, Ref* out) {
  Api api;
  if (!api.load()) return original()(type, allocator, out);
  int fd = api.connect();
  if (fd < 0) return original()(type, allocator, out);
  int rc = api.CMDerivedObjectCreate(allocator, &table, api.VTVideoDecoderGetClassID(), out);
  if (rc) {
    api.close(fd);
    return rc;
  }
  Video* v = api.CMBaseObjectGetDerivedStorage(*out);
  *v = {};
  v->api = api;
  v->fd = fd;
  return 0;
}
}  // namespace idroid::avc
