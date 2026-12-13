// SPDX-License-Identifier: GPL-3.0-or-later

#include "fileport.h"

#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cstring>
#include <mutex>
#include <unordered_map>

#include "kevent.h"
#include "log.h"
#include "pidfd.h"
#include "shm.h"
#include "signals.h"
#include "trap.h"

namespace idroid::fileport {
namespace {

// A port carries a generation as well as a slot. Never recycle a live port
// just because another process has made a few thousand fileports since.
constexpr unsigned kSlots = 4096;
constexpr int kPrivate = 2000;
struct Entry {
  uint64_t key;
  pid_t owner;
  int fd;
};
struct Table {
  shm::Lock lock;
  uint64_t next;
  std::atomic<uint64_t> remote_drops;
  Entry entries[kSlots];
};
Table* table;

// Without pidfd_getfd, reopening /proc/pid/fd/N would lose the file offset,
// change access mode and fail for sockets. Instead the first process holds
// the descriptor sent with SCM_RIGHTS. Every child inherits only the request
// endpoint. A private reply socket keeps concurrent callers' replies separate.
int client = -1, server = -1;
std::mutex server_lock;
struct Held {
  uint64_t key;
  int fd;
};
Held held[kSlots];
constexpr timeval timeout{5, 0};

// Only this process can close its high duplicates. Reap a right released by
// another process on the next insertion or on the existing kevent timer.
std::mutex local_lock;
std::unordered_map<uint64_t, int> owned;
std::atomic<uint64_t> collected;
void release(int fd) {
  kevent::socket_gone(fd);
  trap::net_fd_closed(fd);
  close(fd);
}

enum class Op : uint32_t { Store, Copy, Drop };
struct Packet {
  uint64_t key;
  Op op;
  int error;
};

// A request carries a reply endpoint and, for Store, the file itself.
// The reply to Copy carries one descriptor. Drop needs no reply.
bool send_packet(int socket, Packet packet, int first = -1, int second = -1, int flags = 0) {
  iovec iov{&packet, sizeof packet};
  msghdr msg{};
  msg.msg_iov = &iov;
  msg.msg_iovlen = 1;
  int fds[] = {first, second};
  alignas(cmsghdr) char control[CMSG_SPACE(sizeof fds)]{};
  if (first >= 0) {
    size_t len = second >= 0 ? sizeof fds : sizeof(int);
    msg.msg_control = control;
    msg.msg_controllen = CMSG_SPACE(len);
    auto* c = CMSG_FIRSTHDR(&msg);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(len);
    memcpy(CMSG_DATA(c), fds, len);
  }
  ssize_t n;
  do n = sendmsg(socket, &msg, flags | MSG_NOSIGNAL); while (n < 0 && errno == EINTR);
  return n == sizeof packet;
}

struct Received {
  Packet packet{};
  int fds[2] = {-1, -1};
  ~Received() {
    for (int fd : fds) if (fd >= 0) close(fd);
  }
  bool read(int socket, int flags) {
    iovec iov{&packet, sizeof packet};
    alignas(cmsghdr) char control[CMSG_SPACE(sizeof fds)]{};
    msghdr msg{};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof control;
    ssize_t n;
    do n = recvmsg(socket, &msg, flags); while (n < 0 && errno == EINTR);
    if (n < 0) return false;
    auto* c = CMSG_FIRSTHDR(&msg);
    if (c && c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS)
      memcpy(fds, CMSG_DATA(c), c->cmsg_len - CMSG_LEN(0));
    if (n == sizeof packet && !(msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC))) return true;
    errno = n ? EMSGSIZE : EPIPE;
    return false;
  }
};

void* serve(void*) {
  pollfd p{server, POLLIN, 0};
  for (;;) {
    if (poll(&p, 1, -1) < 0) {
      if (errno == EINTR) continue;
      break;
    }
    // Don't let fork inherit a received descriptor, including temporary ones.
    std::lock_guard<std::mutex> lock(server_lock);
    Received req;
    if (!req.read(server, MSG_CMSG_CLOEXEC | MSG_DONTWAIT)) {
      if (errno == EAGAIN || errno == EMSGSIZE) continue;
      break;
    }
    auto [key, op, error] = req.packet;
    Held& h = held[key % kSlots];
    int reply = req.fds[0], result = -1;
    if (op == Op::Drop) {
      if (h.key == key && key) {
        close(h.fd);
        h = {};
      }
      continue;
    }
    if (reply < 0) continue;
    if (op == Op::Store) {
      int fd = fcntl(req.fds[1], F_DUPFD_CLOEXEC, kPrivate);
      if (fd < 0) error = errno;
      else {
        if (h.key) close(h.fd);
        h = {key, fd};
      }
    } else if (op == Op::Copy && h.key == key && key) {
      result = h.fd;
    } else {
      error = EBADF;
    }
    send_packet(reply, {key, op, error}, result, -1, MSG_DONTWAIT);
  }
  return nullptr;
}

// A request runs under local_lock so fork cannot inherit its reply socket.
int request(uint64_t key, Op op, int fd = -1) {
  int pair[2];
  if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair) < 0) return -1;
  bool sent = setsockopt(pair[0], SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout) == 0 &&
              send_packet(client, {key, op, 0}, pair[1], fd);
  int error = errno;
  close(pair[1]);
  Received reply;
  if (sent) {
    if (!reply.read(pair[0], 0)) error = errno;
    else if (reply.packet.key != key || reply.packet.op != op) error = EIO;
    else error = reply.packet.error;
  }
  close(pair[0]);
  if (error || (op == Op::Copy && reply.fds[0] < 0)) {
    errno = error ? error : EIO;
    return -1;
  }
  if (op == Op::Store) return 0;
  int result = reply.fds[0];
  reply.fds[0] = -1;
  return result;
}

bool can_duplicate() {
  if (!pidfd::allowed(31) || prctl(PR_GET_DUMPABLE, 0, 0, 0, 0) != 1) return false;
  // On Linux a self-dup can succeed even when Yama denies a child access
  // to its parent. In that case use the same explicit transfer as Android 11.
  int policy = open("/proc/sys/kernel/yama/ptrace_scope", O_RDONLY | O_CLOEXEC);
  if (policy >= 0) {
    char scope;
    bool restricted = read(policy, &scope, 1) == 1 && scope != '0';
    close(policy);
    if (restricted) return false;
  }
  int probe = pidfd::duplicate(getpid(), kLogFd);
  if (probe < 0) return false;
  close(probe);
  return true;
}

}  // namespace

void init(bool try_pidfd) {
  table = shm::make<Table>();
  if (try_pidfd && can_duplicate()) return;
  int pair[2];
  if (!socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair)) {
    client = fcntl(pair[0], F_DUPFD_CLOEXEC, kPrivate);
    server = fcntl(pair[1], F_DUPFD_CLOEXEC, kPrivate);
    close(pair[0]);
    close(pair[1]);
    pthread_t t;
    if (client >= 0 && server >= 0 &&
        !setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout) &&
        !create_host_thread(&t, nullptr, serve, nullptr)) {
      pthread_detach(t);
      return;
    }
    if (client >= 0) close(client);
    if (server >= 0) close(server);
    server = client = -1;
  }
  // Same-process duplication still works. Let the host return the real
  // pidfd error to a cross-process caller instead of stopping the boot.
  logf("fileport: relay unavailable");
}

void before_fork() {
  local_lock.lock();
  if (server >= 0) server_lock.lock();
}

void after_fork(bool child) {
  if (server >= 0) {
    if (child) {
      close(server);
      server = -1;
      for (const auto& h : held) if (h.key) close(h.fd);
    }
    server_lock.unlock();
  }
  if (child) {
    for (auto [key, fd] : owned) close(fd);
    owned.clear();
  }
  local_lock.unlock();
}

void collect() {
  uint64_t drops = table->remote_drops.load();
  if (collected.load() == drops) return;
  std::lock_guard<std::mutex> lock(local_lock);
  std::erase_if(owned, [](const auto& item) {
    auto [key, fd] = item;
    {
      shm::Hold hold(table->lock);
      if (table->entries[key % kSlots].key == key) return false;
    }
    release(fd);
    return true;
  });
  collected.store(drops);
}

uint64_t keep(int fd) {
  collect();
  std::lock_guard<std::mutex> lock(local_lock);
  int copy = fcntl(fd, F_DUPFD_CLOEXEC, kPrivate);
  if (copy < 0) return 0;
  uint64_t key = 0;
  {
    shm::Hold hold(table->lock);
    for (unsigned i = 0; i < kSlots; ++i) {
      uint64_t next = ++table->next;
      auto& e = table->entries[next % kSlots];
      if (e.key) continue;
      key = next;
      e = {key, getpid(), copy};
      break;
    }
  }
  if (!key || (client >= 0 && request(key, Op::Store, copy) < 0)) {
    int error = key ? errno : ENFILE;
    if (key) {
      send_packet(client, {key, Op::Drop, 0});
      shm::Hold hold(table->lock);
      table->entries[key % kSlots] = {};
    }
    close(copy);
    errno = error;
    return 0;
  }
  owned.emplace(key, copy);
  kevent::socket_duplicated(fd, copy);
  trap::necp_duplicated(fd, copy, true, true);
  return key;
}

int copy(uint64_t key) {
  std::lock_guard<std::mutex> lock(local_lock);
  Entry e;
  {
    shm::Hold hold(table->lock);
    e = table->entries[key % kSlots];
    if (!key || e.key != key) {
      errno = EBADF;
      return -1;
    }
    // Keep the owner from recycling e.fd until the host has taken a reference.
    if (e.owner != getpid() && client < 0) return pidfd::duplicate(e.owner, e.fd);
  }
  if (e.owner != getpid()) return request(key, Op::Copy);
  int fd = fcntl(e.fd, F_DUPFD, 0);
  if (fd >= 0) {
    kevent::socket_duplicated(e.fd, fd);
    trap::necp_duplicated(e.fd, fd);
  }
  return fd;
}

void port_gone(uint64_t key) {
  bool local;
  {
    shm::Hold hold(table->lock);
    auto& slot = table->entries[key % kSlots];
    if (!key || slot.key != key) return;
    local = slot.owner == getpid();
    slot = {};
    if (!local) ++table->remote_drops;
  }
  if (client >= 0) send_packet(client, {key, Op::Drop, 0});
  if (local) {
    std::lock_guard<std::mutex> lock(local_lock);
    if (auto it = owned.find(key); it != owned.end()) {
      release(it->second);
      owned.erase(it);
    }
  }
}

}  // namespace idroid::fileport
