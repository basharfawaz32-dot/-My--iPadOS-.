// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <cstdint>

#include "trap.h"

namespace idroid::bsd_aio {

trap::Sys submit(uint64_t address, bool write);
trap::Sys status(uint64_t address, bool reap);

// Serialize guest close/dup of high descriptors with reserving/releasing AIO's
// private descriptor references. Low descriptors don't require this lock.
class FdMutation {
 public:
  explicit FdMutation(int fd, int other = -1);
  ~FdMutation();
  FdMutation(const FdMutation&) = delete;
  FdMutation& operator=(const FdMutation&) = delete;
  bool allowed() const { return allowed_; }

 private:
  bool locked_;
  bool allowed_;
};

void before_fork();
void after_fork(bool child);
void before_exec();
void after_exec();

}  // namespace idroid::bsd_aio
