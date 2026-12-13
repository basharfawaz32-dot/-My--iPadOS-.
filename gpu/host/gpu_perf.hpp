// SPDX-License-Identifier: GPL-3.0-or-later

// The big.LITTLE placement of gpu-host's render/display threads: a thread that wakes per
// frame gets the render priority, and on a heterogeneous CPU the performance cores.
// Shares host CPU topology discovery with ikernel and app/jni/display.c (kernel/cpu_topology.h).
#pragma once

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <unistd.h>

#include <chrono>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>

#include "cpu_topology.h"

struct GpuPerf {
  struct Seams {
    int (*getaffinity)(pid_t pid, size_t cpusetsize, cpu_set_t* mask) = nullptr;
    int (*setaffinity)(pid_t pid, size_t cpusetsize, const cpu_set_t* mask) = nullptr;
    int (*setprio)(int which, id_t who, int prio) = nullptr;
    const char* sysfs_cpu_root = nullptr;
  };

  explicit GpuPerf(void (*say)(const char* fmt, ...) = nullptr) : say_(say) { defaults(); }

  GpuPerf(void (*say)(const char* fmt, ...), const Seams& seams) : say_(say), seams_(seams) { defaults(); }

  bool has_p_cores = false;
  int p_cpus = 0;
  int source = kCpuTopoFallback;
  cpu_set_t p_mask{};
  std::mutex lock;  // one look at /proc at a time
  // Under lock: each thread already given render priority, by the name it had: a thread whose
  // TID the kernel gives to another is not mistaken for the one that had it.
  std::unordered_map<int32_t, std::string> boosted_;
  std::chrono::steady_clock::time_point placed_at_{};  // under lock: the last full scan

  void init() {
    CpuTopology topo;
    cpu_topology_discover_at(seams_.sysfs_cpu_root, 0, 0, &topo);
    source = topo.source;
    CPU_ZERO(&p_mask);
    p_cpus = 0;
    has_p_cores = false;
    if (topo.nperflevels >= 2 && topo.p_cpus >= 4) {
      p_mask = topo.p_mask;
      p_cpus = topo.p_cpus;
      has_p_cores = true;
      cpu_topology_format_mask(&p_mask, p_mask_str_, sizeof p_mask_str_);
      if (say_) {
        say_("the perf: P-core pinning active via %s (CPUs %s, %d P / %d E, %d clusters)",
             cpu_topology_source_name(topo.source), p_mask_str_, topo.p_cpus, topo.e_cpus, topo.clusters);
      }
    } else {
      snprintf(p_mask_str_, sizeof p_mask_str_, "none");
      if (say_) {
        say_("the perf: P-core pinning inactive via %s (%d P / %d E, %d clusters)",
             cpu_topology_source_name(topo.source), topo.p_cpus, topo.e_cpus, topo.clusters);
      }
    }
  }

  bool boost_tid(int32_t tid, int nice_val, bool pin_p) {
    seams_.setprio(PRIO_PROCESS, static_cast<id_t>(tid), nice_val);
    if (!pin_p || !has_p_cores) return false;
    cpu_set_t cur, eff;
    CPU_ZERO(&cur);
    CPU_ZERO(&eff);
    if (seams_.getaffinity(tid, sizeof cur, &cur) != 0) {
      if (say_) say_("the perf: sched_getaffinity(%d) failed (%s)", tid, strerror(errno));
      return false;
    }
    CPU_AND(&eff, &p_mask, &cur);
    if (CPU_COUNT(&eff) == 0) {
      if (say_) say_("the perf: tid %d affinity has no overlap with P-cores (%s)", tid, p_mask_str_);
      return false;
    }
    if (seams_.setaffinity(tid, sizeof eff, &eff) != 0) {
      if (say_) say_("the perf: sched_setaffinity(%d) failed (%s)", tid, strerror(errno));
      return false;
    }
    return true;
  }

  // Whether a thread's comm names a frame-critical thread to pin.
  // Never "reims-vgpu.grap": Linux truncates a thread's comm to 15 bytes, so
  // the background shader compile pool ("reims-vgpu.graphics-compile-0..3") shares that prefix
  // and is no part of a frame.
  static bool is_frame_thread_comm(const char* comm) {
    return strncmp(comm, "reims-vgpu.wind", 15) == 0 || strncmp(comm, "reims-vgpu.rt-h", 15) == 0 ||
           strncmp(comm, "m2v-submit", 10) == 0 || strncmp(comm, "m2v-complete", 12) == 0 ||
           strncmp(comm, "gpu-service", 11) == 0 || strncmp(comm, "display-link", 12) == 0;
  }

  // QueueCreate bursts call this often: a full scan waits 500 ms after the last (the first
  // always scans), and a thread it has placed is not placed again unless its TID now names
  // another thread.
  void apply_placement() {
    std::lock_guard<std::mutex> hold(lock);
    const auto now = std::chrono::steady_clock::now();
    if (!placed_at_.time_since_epoch().count() || now - placed_at_ >= std::chrono::milliseconds(500))
      placed_at_ = now;
    else
      return;
    std::unordered_set<int32_t> live;
    if (DIR* d = opendir("/proc/self/task")) {
      while (dirent* e = readdir(d)) {
        if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;
        int32_t tid = static_cast<int32_t>(atoi(e->d_name));
        live.insert(tid);
        char path[96], comm[64] = {};
        snprintf(path, sizeof path, "/proc/self/task/%d/comm", tid);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        ssize_t n = read(fd, comm, sizeof comm - 1);
        close(fd);
        if (n <= 0) continue;
        if (is_frame_thread_comm(comm)) {
          auto it = boosted_.find(tid);
          if (it != boosted_.end() && it->second == comm) continue;
          if (boost_tid(tid, -8, true)) boosted_[tid] = comm;
        }
      }
      closedir(d);
    }
    for (auto it = boosted_.begin(); it != boosted_.end();)
      if (live.count(it->first)) ++it; else it = boosted_.erase(it);
  }

 private:
  void defaults() {
    if (!seams_.getaffinity) seams_.getaffinity = &sched_getaffinity;
    if (!seams_.setaffinity) seams_.setaffinity = &sched_setaffinity;
    if (!seams_.setprio) seams_.setprio = &setpriority;
    if (!seams_.sysfs_cpu_root) seams_.sysfs_cpu_root = "/sys/devices/system/cpu";
  }

  void (*say_)(const char* fmt, ...) = nullptr;
  Seams seams_{};
  char p_mask_str_[64] = "none";
};
