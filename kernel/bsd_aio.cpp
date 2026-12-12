// SPDX-License-Identifier: GPL-3.0-or-later

#include "bsd_aio.h"

#include <fcntl.h>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstddef>
#include <limits>

#include "darwin.h"
#include "signals.h"
#include "torch.h"
#include "vm.h"

namespace idroid::bsd_aio {
namespace {
namespace d = darwin;
using trap::Sys;

// Darwin arm64 <sys/aio.h>: aiocb and the inlined sigevent. Only the public
// input fields used by positional, poll-only read/write are needed here.
struct Control {
  int32_t fd;
  int64_t offset;
  uint64_t buffer;
  uint64_t size;
  int32_t priority;
  int32_t align_event;
  int32_t notify;
  int32_t signo;
  uint64_t event_value;
  uint64_t notify_function;
  uint64_t notify_attributes;
  int32_t opcode;
};
static_assert(sizeof(Control) == 80 && offsetof(Control, offset) == 8 &&
              offsetof(Control, buffer) == 16 && offsetof(Control, size) == 24 &&
              offsetof(Control, priority) == 32 && offsetof(Control, notify) == 40 &&
              offsetof(Control, opcode) == 72);

constexpr size_t kSlots = 32;
constexpr size_t kMaxTransfer = 1 << 20;
constexpr int kFirstPrivateFd = 2400;
constexpr int kSigevNone = 0;

enum class State { Free, Queued, Running, Done };
struct Job {
  State state = State::Free;
  uint64_t key = 0, sequence = 0;
  Control req{};
  void* bounce = nullptr;
  int fd = -1;
  bool write = false;
  ssize_t result = 0;
  int error = 0;
};
Job jobs[kSlots];
pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
pthread_cond_t work = PTHREAD_COND_INITIALIZER;
pthread_t worker;
bool running = false;
bool accepting = true;
uint64_t next_sequence = 0;

struct Hold {
  Hold() { pthread_mutex_lock(&lock); }
  ~Hold() { pthread_mutex_unlock(&lock); }
};

bool is_private_fd(int fd) {
  if (fd < kFirstPrivateFd) return false;
  for (const auto& j : jobs)
    if (j.fd == fd) return true;
  return false;
}

void release_io(Job& j) {
  if (j.fd >= 0) close(j.fd);
  if (j.bounce) munmap(j.bounce, j.req.size);
  j.fd = -1;
  j.bounce = nullptr;
}

void* run_worker(void*) {
  Hold hold;
  while (accepting) {
    Job* job = nullptr;
    for (auto& j : jobs)
      if (j.state == State::Queued && (!job || j.sequence < job->sequence))
        job = &j;
    if (!job) {
      pthread_cond_wait(&work, &lock);
      continue;
    }
    job->state = State::Running;
    pthread_mutex_unlock(&lock);

    char zero_byte = 0;
    void* buf = job->bounce ? job->bounce : &zero_byte;
    ssize_t count;
    do {
      count = job->write ? pwrite(job->fd, buf, job->req.size, job->req.offset)
                         : pread(job->fd, buf, job->req.size, job->req.offset);
    } while (count < 0 && errno == EINTR);
    int error = count < 0 ? d::err(errno) : 0;
    // Darwin records the number of transferred bytes separately from the
    // operation status; the host's -1 is not a byte count.
    if (count < 0) count = 0;
    if (!job->write && count > 0 && !trap::copy_out(job->req.buffer, buf, count)) {
      count = 0;
      error = d::EFAULT_;
    }

    pthread_mutex_lock(&lock);
    release_io(*job);
    job->result = count;
    job->error = error;
    job->state = State::Done;
  }
  return nullptr;
}

}  // namespace

FdMutation::FdMutation(int fd, int other)
    : locked_(fd >= kFirstPrivateFd || other >= kFirstPrivateFd), allowed_(true) {
  if (locked_) {
    pthread_mutex_lock(&lock);
    allowed_ = !is_private_fd(fd) && !is_private_fd(other);
  }
}

FdMutation::~FdMutation() {
  if (locked_) pthread_mutex_unlock(&lock);
}

trap::Sys submit(uint64_t address, bool write) {
  Control req{};
  if (!trap::copy_in(&req, address, sizeof req)) return Sys::fail(d::EFAULT_);
  if (req.notify != kSigevNone || req.priority != 0) return Sys::fail(d::ENOTSUP_);
  if (req.offset < 0 ||
      req.size > static_cast<uint64_t>(std::numeric_limits<int64_t>::max() - req.offset))
    return Sys::fail(d::EINVAL_);
  if (req.size > kMaxTransfer) return Sys::fail(d::EAGAIN_);
  if (req.size && !vm::range_in_guest(req.buffer, req.size)) return Sys::fail(d::EFAULT_);
  if (write && torch::is_inherited_writable(req.fd)) return Sys::fail(d::EPERM_);

  Hold hold;
  if (!accepting) return Sys::fail(d::EAGAIN_);
  Job* free_slot = nullptr;
  for (auto& j : jobs) {
    if (j.state == State::Free) {
      if (!free_slot) free_slot = &j;
    } else if (j.key == address) {
      return Sys::fail(d::EAGAIN_);
    }
  }
  if (!free_slot) return Sys::fail(d::EAGAIN_);
  if (is_private_fd(req.fd)) return Sys::fail(d::EBADF_);
  // Pin before testing the file: the guest may close and reuse its ordinary fd.
  int fd = fcntl(req.fd, F_DUPFD_CLOEXEC, kFirstPrivateFd);
  if (fd < 0) {
    if (errno == EMFILE || errno == EINVAL) return Sys::fail(d::EAGAIN_);
    return Sys::fail(d::err(errno));
  }
  Job j;
  j.fd = fd;
  j.req = req;
  auto fail = [&](int error) {
    release_io(j);
    return Sys::fail(error);
  };
  struct stat st;
  if (fstat(fd, &st) < 0) return fail(d::err(errno));
  if (!S_ISREG(st.st_mode)) return fail(d::ENOTSUP_);
  int flags = fcntl(fd, F_GETFL);
  if (flags < 0) return fail(d::err(errno));
  if ((flags & (O_ACCMODE | O_PATH)) == O_PATH ||
      (flags & O_ACCMODE) == (write ? O_RDONLY : O_WRONLY))
    return fail(d::EBADF_);
  if (write && d::is_macos_sealed_fd(fd)) return fail(d::EROFS_);
  if (req.size) {
    void* p = mmap(nullptr, req.size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (p == MAP_FAILED) return fail(d::EAGAIN_);
    j.bounce = p;
    if (write && !trap::copy_in(j.bounce, req.buffer, req.size)) return fail(d::EFAULT_);
  }
  if (!running) {
    if (create_host_thread(&worker, nullptr, run_worker, nullptr) != 0)
      return fail(d::EAGAIN_);
    running = true;
  }
  j.key = address;
  j.sequence = next_sequence++;
  j.write = write;
  j.state = State::Queued;
  *free_slot = j;
  pthread_cond_signal(&work);
  return Sys::ok();
}

trap::Sys status(uint64_t address, bool reap) {
  Hold hold;
  for (auto& j : jobs) {
    if (j.state == State::Free || j.key != address) continue;
    if (j.state != State::Done)
      return reap ? Sys::fail(d::EINPROGRESS_) : Sys::ok(d::EINPROGRESS_);
    if (!reap) return Sys::ok(j.error);
    // A completed operation's error is returned by aio_error, not as the
    // syscall's own errno. aio_return still reaps it and returns its byte count.
    auto result = Sys::ok(static_cast<uint64_t>(j.result));
    j = {};
    return result;
  }
  return Sys::fail(d::EINVAL_);
}

void before_fork() { pthread_mutex_lock(&lock); }

void after_fork(bool child) {
  if (child) {
    // Parent worker threads are not inherited. The child never runs or reaps the
    // parent's jobs. It closes only its own copy of each internal descriptor.
    for (auto& j : jobs) {
      release_io(j);
      j = {};
    }
    work = PTHREAD_COND_INITIALIZER;
    running = false;
    accepting = true;
    next_sequence = 0;
  }
  pthread_mutex_unlock(&lock);
}

void before_exec() {
  pthread_mutex_lock(&lock);
  accepting = false;
  pthread_cond_signal(&work);
  bool join = running;
  pthread_mutex_unlock(&lock);
  // An in-progress operation may still be copying to the old image. It must
  // finish before the VM is replaced. Queued operations need not run.
  if (join) pthread_join(worker, nullptr);
  Hold hold;
  for (auto& j : jobs) {
    release_io(j);
    j = {};
  }
  running = false;
  next_sequence = 0;
}

void after_exec() {
  Hold hold;
  accepting = true;
}

}  // namespace idroid::bsd_aio
