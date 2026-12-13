// SPDX-License-Identifier: GPL-3.0-or-later

// The pipeline-refusal cache's retry policy (gpu-host.cpp, RefusedPipeline before it).
//
// A pipeline create the device refused is answered from this cache, with a fresh seqno
// and the current pipeline's obj_id, instead of being posted for translation again.
// The refusal expires: when its retry is due the entry's reply is dropped and the
// create is posted again. No entry is kept for the host's life.
//
// That is forced by the wire. A reflection's status is RGFX_PIPELINE_REFUSED (1) for
// every unsuccessful create alike (reims-vgpu's refused_reflection sets the status and
// the kind and nothing else): a nil or invalid function and a descriptor Metal refuses
// are permanent, but so is the runtime's refusal when live states hold every sampler
// index (metal2vulkan's IndicesNotGranted, counted as a limit), which succeeds once
// those states are released and give their indices back. The reply carries no mark
// that separates the two, so the host cannot tell a refusal that will never succeed
// from one that a busy device returns today and accepts tomorrow. Keeping the second
// kind replayed for the run would leave an otherwise valid pipeline unavailable --
// blank or broken wherever it draws -- until the host restarts.
//
// So every entry gets a finite life, and the life grows. The first retry is due after
// 30 s, as the cache's first form had it; each further refusal of the same create
// doubles the wait, capped at five minutes. A permanent refusal (the camera's video
// pipelines on the POCO F4 GT) is then re-translated at most a handful of times an
// hour instead of every 30 s, which bounds the hitch that translation lands on the
// caller's thread, while a capacity refusal recovers within one wait. A create that
// succeeds forgets its entry (erase), so a recovered pipeline is never held to the
// old wait again.
//
// The retry count lives in the entry itself, and entries_ is the only map: when a
// retry falls due, lookup drops the reply but keeps the entry (count and due time
// only, no bytes) until the key is stored again, succeeds, or is evicted. Total
// retained metadata is therefore bounded by the entry cap, history included: batches
// of distinct refused pipelines that expire unused cannot grow the cache without
// limit, because an expired entry still occupies its slot until a newer refusal
// needs the room. When the map is full, room comes first from history-only entries
// (expired, reply already dropped), then from any expired entry, then from all.
// Evicting a key forgets its count, so its next refusal starts the wait again at
// 30 s; that is the price of a bounded cache, and it only ever makes a retry sooner.
//
// Times are a monotonic clock in nanoseconds, the caller's to pass (the host passes
// CLOCK_MONOTONIC; the test passes its own). The map is not thread-safe: the host
// holds its lock around it, as it held its lock around the map this replaces.
#pragma once

#include <cstdint>
#include <unordered_map>
#include <utility>
#include <vector>

class RefusalCache {
 public:
  // The reply cached for `key`, if one is still unexpired at `now_ns`. An expired
  // entry loses its reply here -- the caller posts the create again -- but stays in
  // the map as history (its retry count) until it is stored again, erased by a
  // success, or evicted for room. False then, and never for a key with no entry.
  bool lookup(uint64_t key, uint64_t now_ns, std::vector<uint8_t>* reply) {
    auto it = entries_.find(key);
    if (it == entries_.end()) return false;
    if (now_ns < it->second.retry_at_ns) {
      if (it->second.reply.empty()) return false;  // history only: retry not due, nothing to replay
      *reply = it->second.reply;
      return true;
    }
    std::vector<uint8_t>().swap(it->second.reply);  // free the bytes, keep the count
    return false;
  }

  // Cache `reply` as `key`'s refusal at `now_ns`: its retry is due after the wait
  // for how many times this create has been refused in a row without a success. A
  // key nothing has seen starts at the first wait; a key whose entry expired keeps
  // its count in the entry lookup left behind, so a create refused again at its
  // retry waits longer than at its first refusal; erase (a success) forgets both.
  void store(uint64_t key, const std::vector<uint8_t>& reply, uint64_t now_ns) {
    uint32_t attempts = 0;
    auto prior = entries_.find(key);
    if (prior != entries_.end()) {
      attempts = prior->second.attempts + 1;
    } else if (entries_.size() >= kMaxEntries) {
      // Room first from history-only entries (expired, reply dropped), then from
      // any expired entry, then, if the map is still full of live refusals, from
      // all of them: a full cache must not refuse the new entry, and a cleared
      // entry's next retry simply reposts.
      for (auto it = entries_.begin(); it != entries_.end();)
        it = (it->second.reply.empty() && it->second.retry_at_ns <= now_ns) ? entries_.erase(it) : ++it;
      if (entries_.size() >= kMaxEntries)
        for (auto it = entries_.begin(); it != entries_.end();)
          it = (it->second.retry_at_ns <= now_ns) ? entries_.erase(it) : ++it;
      if (entries_.size() >= kMaxEntries) entries_.clear();
    }
    if (attempts > 20) attempts = 20;
    entries_[key] = Entry{reply, now_ns + backoff_ns(attempts), attempts};
  }

  // Forget `key`: its create succeeded, so no wait applies to it again.
  void erase(uint64_t key) { entries_.erase(key); }

  // Entries retained, history-only ones included: the whole of the cache's memory
  // in keys, never more than the cap.
  size_t size() const { return entries_.size(); }

  // The wait after the `attempts`-th refusal in a row (0: the first): 30 s, doubling
  // each time, capped at five minutes.
  static uint64_t backoff_ns(uint32_t attempts) {
    uint64_t seconds = 30ull << (attempts < 4 ? attempts : 4);
    if (seconds > 300) seconds = 300;
    return seconds * 1000000000ull;
  }

 private:
  struct Entry {
    std::vector<uint8_t> reply;  // empty once the retry fell due: history only
    uint64_t retry_at_ns;
    uint32_t attempts;
  };
  static constexpr size_t kMaxEntries = 4096;
  std::unordered_map<uint64_t, Entry> entries_;
};
