// SPDX-License-Identifier: GPL-3.0-or-later

// Low-latency AAudio output backend for AudioLink (app/src/dev/idroid/panel/AudioLink.java).
// Feeds an AAUDIO_PERFORMANCE_MODE_LOW_LATENCY stream from a lock-free SPSC ring buffer
// targeting ~24 ms of jitter cushion (down from Java AudioTrack's 80 ms + 200 ms buffer).
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <jni.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define LOGNI(...) __android_log_print(ANDROID_LOG_INFO, "iDroid-Native", __VA_ARGS__)
#define LOGNW(...) __android_log_print(ANDROID_LOG_WARN, "iDroid-Native", __VA_ARGS__)

// Power-of-two ring capacity in frames (~341 ms at 48 kHz).
#define AUDIO_RING_FRAMES 16384u
#define AUDIO_RING_MASK (AUDIO_RING_FRAMES - 1u)

struct AAudioCtx {
  AAudioStream* stream;
  uint32_t sample_rate;
  uint32_t channels;
  uint32_t frame_bytes;
  uint32_t prefill_frames;
  uint32_t target_frames;
  uint32_t max_frames;
  int primed;
  _Atomic uint64_t read_pos;
  _Atomic uint64_t write_pos;
  _Atomic int disconnected;
  uint8_t* ring;
};

static aaudio_data_callback_result_t audio_data_cb(AAudioStream* stream, void* userData,
                                                   void* audioData, int32_t numFrames) {
  (void)stream;
  struct AAudioCtx* ctx = (struct AAudioCtx*)userData;
  if (!ctx || numFrames <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;

  const uint32_t fb = ctx->frame_bytes;
  uint8_t* dst = (uint8_t*)audioData;
  uint64_t r = atomic_load_explicit(&ctx->read_pos, memory_order_relaxed);
  uint64_t w = atomic_load_explicit(&ctx->write_pos, memory_order_acquire);
  uint64_t avail = w - r;

  if (!ctx->primed) {
    if (avail < ctx->prefill_frames) {
      memset(dst, 0, (size_t)numFrames * fb);
      return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }
    ctx->primed = 1;
  }

  // Cap queued latency so mixer stalls never leave audio lagging behind.
  if (avail > ctx->max_frames) {
    r = w - ctx->target_frames;
    avail = ctx->target_frames;
  }

  uint32_t want = (uint32_t)numFrames;
  uint32_t take = avail < want ? (uint32_t)avail : want;
  if (take > 0) {
    uint32_t idx = (uint32_t)(r & AUDIO_RING_MASK);
    uint32_t first = AUDIO_RING_FRAMES - idx;
    if (first > take) first = take;
    memcpy(dst, ctx->ring + (size_t)idx * fb, (size_t)first * fb);
    if (take > first) {
      memcpy(dst + (size_t)first * fb, ctx->ring, (size_t)(take - first) * fb);
    }
    r += take;
    atomic_store_explicit(&ctx->read_pos, r, memory_order_release);
  }

  if (take < want) {
    memset(dst + (size_t)take * fb, 0, (size_t)(want - take) * fb);
    if (take == 0) ctx->primed = 0;  // re-arm short prefill after silence gap
  }
  return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void audio_error_cb(AAudioStream* stream, void* userData, aaudio_result_t error) {
  (void)stream;
  struct AAudioCtx* ctx = (struct AAudioCtx*)userData;
  if (ctx) {
    LOGNW("AAudio stream error (%d), marking disconnected", (int)error);
    atomic_store_explicit(&ctx->disconnected, 1, memory_order_release);
  }
}

JNIEXPORT jlong JNICALL Java_dev_idroid_panel_AudioLink_nativeOpen(JNIEnv* env, jclass cls,
                                                                   jint sampleRate, jint channels) {
  (void)env;
  (void)cls;
  if (sampleRate < 8000 || sampleRate > 192000 || channels < 1 || channels > 2) return 0;

  struct AAudioCtx* ctx = (struct AAudioCtx*)calloc(1, sizeof(*ctx));
  if (!ctx) return 0;
  ctx->sample_rate = (uint32_t)sampleRate;
  ctx->channels = (uint32_t)channels;
  ctx->frame_bytes = (uint32_t)channels * 2u;
  ctx->prefill_frames = (uint32_t)sampleRate * 24u / 1000u;  // 24 ms jitter cushion
  ctx->target_frames = (uint32_t)sampleRate * 28u / 1000u;
  ctx->max_frames = (uint32_t)sampleRate * 60u / 1000u;      // cap at 60 ms
  ctx->ring = (uint8_t*)calloc(AUDIO_RING_FRAMES, ctx->frame_bytes);
  if (!ctx->ring) {
    free(ctx);
    return 0;
  }

  AAudioStreamBuilder* builder = NULL;
  if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) {
    free(ctx->ring);
    free(ctx);
    return 0;
  }

  AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
  AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
  AAudioStreamBuilder_setSampleRate(builder, sampleRate);
  AAudioStreamBuilder_setChannelCount(builder, channels);
  AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
  AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_EXCLUSIVE);
  AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
  AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
  AAudioStreamBuilder_setDataCallback(builder, audio_data_cb, ctx);
  AAudioStreamBuilder_setErrorCallback(builder, audio_error_cb, ctx);

  AAudioStream* stream = NULL;
  aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &stream);
  AAudioStreamBuilder_delete(builder);
  if (res != AAUDIO_OK || !stream) {
    LOGNW("AAudio openStream failed (%d), falling back to AudioTrack", (int)res);
    free(ctx->ring);
    free(ctx);
    return 0;
  }

  if (AAudioStream_getFormat(stream) != AAUDIO_FORMAT_PCM_I16 ||
      AAudioStream_getSampleRate(stream) != sampleRate ||
      AAudioStream_getChannelCount(stream) != channels) {
    LOGNW("AAudio format mismatch (got %d Hz %d ch fmt=%d), falling back to AudioTrack",
          AAudioStream_getSampleRate(stream), AAudioStream_getChannelCount(stream),
          (int)AAudioStream_getFormat(stream));
    AAudioStream_close(stream);
    free(ctx->ring);
    free(ctx);
    return 0;
  }

  int32_t burst = AAudioStream_getFramesPerBurst(stream);
  if (burst > 0) {
    AAudioStream_setBufferSizeInFrames(stream, burst * 2);
  }
  ctx->stream = stream;

  res = AAudioStream_requestStart(stream);
  if (res != AAUDIO_OK) {
    LOGNW("AAudio requestStart failed (%d), falling back to AudioTrack", (int)res);
    AAudioStream_close(stream);
    free(ctx->ring);
    free(ctx);
    return 0;
  }

  int32_t buf_frames = AAudioStream_getBufferSizeInFrames(stream);
  int32_t perf = (int32_t)AAudioStream_getPerformanceMode(stream);
  int32_t sharing = (int32_t)AAudioStream_getSharingMode(stream);
  LOGNI("AAudio low-latency stream opened: %d Hz %d ch (perf=%d, sharing=%d, burst=%d, buf=%d, prefill=24 ms)",
        sampleRate, channels, perf, sharing, burst, buf_frames);
  return (jlong)(uintptr_t)ctx;
}

JNIEXPORT jint JNICALL Java_dev_idroid_panel_AudioLink_nativeWrite(JNIEnv* env, jclass cls,
                                                                   jlong handle, jbyteArray pcm,
                                                                   jint offset, jint length) {
  (void)cls;
  struct AAudioCtx* ctx = (struct AAudioCtx*)(uintptr_t)handle;
  if (!ctx || !ctx->stream || !pcm || offset < 0 || length <= 0) return -1;
  if (atomic_load_explicit(&ctx->disconnected, memory_order_acquire)) return -1;

  const uint32_t fb = ctx->frame_bytes;
  uint32_t frames = (uint32_t)length / fb;
  if (frames == 0) return 0;

  uint64_t r = atomic_load_explicit(&ctx->read_pos, memory_order_acquire);
  uint64_t w = atomic_load_explicit(&ctx->write_pos, memory_order_relaxed);
  uint64_t free_frames = AUDIO_RING_FRAMES - (w - r);
  if (free_frames == 0) return 0;  // consumer will trim if lagging
  if (frames > free_frames) frames = (uint32_t)free_frames;

  jbyte* src = (*env)->GetByteArrayElements(env, pcm, NULL);
  if (!src) return -1;

  const uint8_t* bytes = (const uint8_t*)(src + offset);
  uint32_t idx = (uint32_t)(w & AUDIO_RING_MASK);
  uint32_t first = AUDIO_RING_FRAMES - idx;
  if (first > frames) first = frames;
  memcpy(ctx->ring + (size_t)idx * fb, bytes, (size_t)first * fb);
  if (frames > first) {
    memcpy(ctx->ring, bytes + (size_t)first * fb, (size_t)(frames - first) * fb);
  }
  atomic_store_explicit(&ctx->write_pos, w + frames, memory_order_release);

  (*env)->ReleaseByteArrayElements(env, pcm, src, JNI_ABORT);
  return (jint)(frames * fb);
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_AudioLink_nativeClose(JNIEnv* env, jclass cls,
                                                                   jlong handle) {
  (void)env;
  (void)cls;
  struct AAudioCtx* ctx = (struct AAudioCtx*)(uintptr_t)handle;
  if (!ctx) return;
  if (ctx->stream) {
    AAudioStream_requestStop(ctx->stream);
    AAudioStream_close(ctx->stream);
    ctx->stream = NULL;
  }
  free(ctx->ring);
  free(ctx);
}
