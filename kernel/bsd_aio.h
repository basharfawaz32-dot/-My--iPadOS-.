// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <cstdint>

#include "trap.h"

namespace idroid::bsd_aio {

trap::Sys submit(uint64_t address, bool write);
trap::Sys status(uint64_t address, bool reap);

// Keep AIO from borrowing a descriptor during close or replacement. The guard
// waits for jobs using that descriptor before the caller mutates it.
class FdMutation {
 public:
  explicit FdMutation(int fd);
  ~FdMutation();
  FdMutation(const FdMutation&) = delete;
  FdMutation& operator=(const FdMutation&) = delete;
 private:
  bool locked_;
};

void before_fork();
void after_fork(bool child);
void before_exec();
void after_exec();

}  // namespace idroid::bsd_aio
