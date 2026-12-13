// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the pipeline-refusal cache's retry policy (gpu/host/refusal_cache.hpp).
//
// The case that matters: a create the runtime refuses because live states hold every
// sampler index succeeds once those states release their indices and give them back.
// The cache must replay the refusal while capacity is gone, must post the create again
// when its retry is due, and must forget the refusal once the create succeeds. A
// refusal that never succeeds must back off instead of being re-translated on a fixed
// short cycle. And repeated batches of distinct refused pipelines that expire unused
// must stay within the entry cap: retry history lives in the same bounded map, so
// expired entries still occupy their slots until a newer refusal evicts them.
//   scripts/test-host.sh
#include <cstdint>
#include <cstdio>
#include <vector>

#include "../../gpu/host/refusal_cache.hpp"

static int failures;

static void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

namespace {

constexpr uint64_t kSecond = 1000000000ull;

// The device as the sampler case sees it: a create is refused while every sampler
// index is held, and made once capacity returns. `creates` counts the posts the
// caller actually made, which is what the cache exists to limit.
struct FakeDevice {
  bool capacity_free = false;
  int creates = 0;
  bool create() {
    ++creates;
    return capacity_free;
  }
};

// One create of pipeline `key` through the cache, as gpu-host does it: a cached
// refusal answers without posting; a due retry posts, and a success forgets the
// refusal while a refusal is stored with its next wait.
bool attempt(RefusalCache& cache, FakeDevice& device, uint64_t key, uint64_t now_ns) {
  static const std::vector<uint8_t> kRefusal = {1, 0, 0, 0};
  std::vector<uint8_t> cached;
  if (cache.lookup(key, now_ns, &cached)) return false;
  if (device.create()) {
    cache.erase(key);
    return true;
  }
  cache.store(key, kRefusal, now_ns);
  return false;
}

void test_backoff() {
  check(RefusalCache::backoff_ns(0) == 30 * kSecond, "the first retry is due after 30 s");
  check(RefusalCache::backoff_ns(1) == 60 * kSecond, "then after 60 s");
  check(RefusalCache::backoff_ns(2) == 120 * kSecond, "then after 120 s");
  check(RefusalCache::backoff_ns(3) == 240 * kSecond, "then after 240 s");
  check(RefusalCache::backoff_ns(4) == 300 * kSecond, "then capped at five minutes");
  check(RefusalCache::backoff_ns(20) == 300 * kSecond, "and stays capped");
}

void test_recovery_after_capacity_returns() {
  RefusalCache cache;
  FakeDevice device;  // every sampler index held
  const uint64_t key = 7;
  const uint64_t t0 = 1000 * kSecond;

  check(!attempt(cache, device, key, t0), "refused while capacity is held");
  check(device.creates == 1, "and posted once");

  device.capacity_free = true;  // the live states released their indices
  check(!attempt(cache, device, key, t0 + 1 * kSecond), "still refused from the cache a second later");
  check(!attempt(cache, device, key, t0 + 29 * kSecond), "and just before the retry is due");
  check(device.creates == 1, "without posting again while it is cached");

  check(attempt(cache, device, key, t0 + 30 * kSecond), "made when the retry is due and capacity is back");
  check(device.creates == 2, "by posting the create again");
  check(cache.size() == 0, "and the refusal is forgotten");

  check(attempt(cache, device, key, t0 + 31 * kSecond), "a later create is made at once");
  check(device.creates == 3, "with nothing cached against it");
}

void test_permanent_refusal_backs_off() {
  RefusalCache cache;
  FakeDevice device;  // never succeeds: a descriptor the device refuses outright
  const uint64_t key = 9;
  const uint64_t t0 = 5000 * kSecond;

  check(!attempt(cache, device, key, t0), "refused");
  uint64_t due = t0;
  // Each retry is due after the backoff for that refusal in a row, and not before.
  const uint64_t waits[] = {30, 60, 120, 240, 300, 300};
  for (uint64_t wait : waits) {
    due += wait * kSecond;
    const int before = device.creates;
    check(!attempt(cache, device, key, due - 1), "still refused from the cache before the retry is due");
    check(device.creates == before, "and not posted before it is due");
    check(!attempt(cache, device, key, due), "refused again when posted at the retry");
    check(device.creates == before + 1, "posted once at the retry");
  }
}

void test_keys_are_independent() {
  RefusalCache cache;
  FakeDevice device;
  check(!attempt(cache, device, 1, 100 * kSecond), "one pipeline refused");
  check(cache.size() == 1, "and cached");
  device.capacity_free = true;
  check(attempt(cache, device, 2, 100 * kSecond), "another pipeline is not held by its refusal");
  check(!attempt(cache, device, 1, 101 * kSecond), "the refused one still answers from the cache");
  check(device.creates == 2, "only the two posts were made");
}

void test_success_forgets_the_wait() {
  RefusalCache cache;
  FakeDevice device;
  const uint64_t key = 3;
  const uint64_t t0 = 9000 * kSecond;
  check(!attempt(cache, device, key, t0), "refused");
  check(!attempt(cache, device, key, t0 + 30 * kSecond), "refused again at the retry, so the next wait is longer");
  device.capacity_free = true;
  check(attempt(cache, device, key, t0 + 90 * kSecond), "made at the second retry");
  // Refused anew (capacity gone again): the wait starts from 30 s, not from the
  // longer wait this key had already earned.
  device.capacity_free = false;
  check(!attempt(cache, device, key, t0 + 91 * kSecond), "refused anew");
  device.capacity_free = true;
  check(!attempt(cache, device, key, t0 + 120 * kSecond), "cached at 29 s into the fresh wait");
  check(attempt(cache, device, key, t0 + 121 * kSecond), "and due again 30 s after the new refusal");
}

void test_full_cache_makes_room() {
  RefusalCache cache;
  FakeDevice device;
  const uint64_t t0 = 20000 * kSecond;
  for (uint64_t key = 1; key <= 4096; ++key) attempt(cache, device, key, t0);
  check(cache.size() == 4096, "the cache holds 4096 refusals");
  attempt(cache, device, 9999, t0);
  check(cache.size() <= 4096, "a new refusal still fits");
  std::vector<uint8_t> reply;
  check(!cache.lookup(9999, t0, &reply) == false, "and it is the one cached");
}

void test_repeated_expired_batches_stay_bounded() {
  RefusalCache cache;
  FakeDevice device;  // never succeeds: every key ends as expired history
  uint64_t now = 100000 * kSecond;
  uint64_t next_key = 1;
  // Batch after batch of distinct keys, each left to expire by advancing the clock
  // past its retry. Expired entries keep their slot as history, so the cache must
  // evict them for room and size() must never pass the 4096 cap, however many
  // batches arrive. The assertion that distinguishes the bounded map from the old
  // unbounded attempts_ map is the exact size after expiry: with counts in the
  // entry, all 4096 history entries are still counted; with counts in a separate
  // map, expiry erased entries_ and the reported size fell to 0 while the hidden
  // history kept growing.
  for (int batch = 0; batch < 3; ++batch) {
    const uint64_t batch_first = next_key;
    for (int i = 0; i < 4096; ++i) {
      attempt(cache, device, next_key++, now);
      check(cache.size() <= 4096, "size stays within the cap while a batch arrives");
      if (cache.size() > 4096) return;
    }
    check(cache.size() == 4096, "a full batch fills the cache to the cap");
    now += 31 * kSecond;  // every refusal in the batch expires
    for (uint64_t key = batch_first; key < next_key; ++key) {
      std::vector<uint8_t> reply;
      cache.lookup(key, now, &reply);  // drop replies, keep counts (where still held)
    }
    check(cache.size() == 4096,
          "all 4096 expired entries remain counted as history (no hidden second map)");
    if (cache.size() != 4096) return;
    // An expired key that is retried at once keeps its count: stored at `now`
    // (its second refusal) its wait is 60 s. At now+30s it must still be cached;
    // at now+59s still cached; at now+60s, with capacity back, it is made. This
    // only holds if the count survived expiry in entries_.
    const uint64_t probe = batch_first;
    check(!attempt(cache, device, probe, now), "an expired key is refused again at its retry");
    device.capacity_free = true;
    check(!attempt(cache, device, probe, now + 59 * kSecond),
          "retained history holds the second wait to 60 s, not 30 s");
    check(attempt(cache, device, probe, now + 60 * kSecond),
          "and the longer wait is due at 60 s");
    device.capacity_free = false;
    check(cache.size() == 4095, "success erases its own entry; the other 4095 remain");
    if (cache.size() != 4095) return;
    // Refill that slot with a fresh key. Stored at its probe's time (now): the
    // probe succeeded at now+60, but the refill posts at now, and its 30 s wait
    // expires with the batch's other second waits when the clock reaches
    // now+60, so the next batch can evict history instead of live entries.
    attempt(cache, device, next_key++, now);
    check(cache.size() == 4096, "one fresh refusal refills the cache to the cap");
    now += 60 * kSecond;  // probe's second wait and the refill's first wait both expire
    {
      std::vector<uint8_t> reply;
      cache.lookup(next_key - 1, now, &reply);  // refill expires into history
      cache.lookup(probe, now, &reply);         // (probe was erased by its success)
    }
    check(cache.size() == 4096, "the refill also stays counted as history");
    if (cache.size() != 4096) return;
  }
  // Keys from the first batch were evicted by later batches. Their history is gone:
  // a new refusal starts the wait again at 30 s, not at the 60 s their old count
  // would have given. Use key 2, a first-batch key that expired without a
  // successful retry: key 1 (each batch's probe) was erased by its success, so
  // its fresh 30 s wait would prove nothing about eviction. Key 2 is refused at
  // `now`, still cached at now+29s, and made with capacity back at now+30s.
  now += 400 * kSecond;  // everything left in the cache expires
  const uint64_t evicted = 2;
  check(!attempt(cache, device, evicted, now), "a key evicted by later batches is refused anew");
  device.capacity_free = true;
  check(!attempt(cache, device, evicted, now + 29 * kSecond), "cached 29 s into its fresh wait");
  check(attempt(cache, device, evicted, now + 30 * kSecond),
        "made at 30 s: eviction forgot the old count, so no 60 s wait");
  device.capacity_free = false;
}
}  // namespace

int main() {
  test_backoff();
  test_recovery_after_capacity_returns();
  test_permanent_refusal_backs_off();
  test_keys_are_independent();
  test_success_forgets_the_wait();
  test_full_cache_makes_room();
  test_repeated_expired_batches_stay_bounded();
  if (failures) {
    fprintf(stderr, "%d failed\n", failures);
    return 1;
  }
  printf("all passed\n");
  return 0;
}
