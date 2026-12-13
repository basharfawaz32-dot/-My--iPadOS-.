// SPDX-License-Identifier: GPL-3.0-or-later

// Exercise the regular-file, SIGEV_NONE AIO used by firmware. No media stack,
// network, hardware codecs, or staged syscall overrides are needed.
#include <aio.h>
#include <errno.h>
#include <fcntl.h>
#include <spawn.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>

_Static_assert(sizeof(struct aiocb) == 80 &&
               offsetof(struct aiocb, aio_offset) == 8 &&
               offsetof(struct aiocb, aio_buf) == 16 &&
               offsetof(struct aiocb, aio_nbytes) == 24 &&
               offsetof(struct aiocb, aio_reqprio) == 32 &&
               offsetof(struct aiocb, aio_sigevent.sigev_notify) == 40 &&
               offsetof(struct aiocb, aio_lio_opcode) == 72, "Darwin AIO layout");

#define CHECK(cond) do { if (!(cond)) { \
  fprintf(stderr, "aiopoll:%d: %s (errno %d: %s)\n", __LINE__, #cond, errno, strerror(errno)); \
  exit(1); \
} } while (0)

enum { first = 8204, second = 16384 };
static unsigned char write_a[first], write_b[second], read_a[first], read_b[second];
static struct aiocb a, b;
static int restricted;
extern char **environ;

static struct aiocb control(int fd, volatile void *data, size_t bytes, off_t off) {
  return (struct aiocb){
    .aio_fildes = fd, .aio_buf = data, .aio_nbytes = bytes, .aio_offset = off,
    .aio_sigevent = {.sigev_notify = SIGEV_NONE},
  };
}

static int completion(struct aiocb *job) {
  for (int i = 0; i < 5000; ++i) {
    int error = aio_error(job);
    if (error != EINPROGRESS) return error;
    usleep(1000);
  }
  fprintf(stderr, "aiopoll: timed out waiting for AIO\n");
  exit(1);
}

static void bytes(struct aiocb *job, size_t expected) {
  CHECK(completion(job) == 0);
  CHECK(aio_return(job) == (ssize_t)expected);
  errno = 0;
  CHECK(aio_error(job) == -1 && errno == EINVAL);
  errno = 0;
  CHECK(aio_return(job) == -1 && errno == EINVAL);
}

static void check_write_lock(int fd, short expected) {
  pid_t parent = getpid(), child = fork();
  CHECK(child >= 0);
  if (child == 0) {
    struct flock found = {.l_start = 13, .l_len = 3, .l_type = F_RDLCK, .l_whence = SEEK_SET};
    CHECK(fcntl(fd, F_GETLK, &found) == 0);
    CHECK(found.l_type == expected);
    if (expected == F_WRLCK)
      CHECK(found.l_pid == parent && found.l_start == 13 && found.l_len == 3);
    _exit(0);
  }
  int status;
  CHECK(waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 0);
}

int main(int argc, char **argv) {
  if (argc == 3 &&
      (!strcmp(argv[1], "--after-exec") || !strcmp(argv[1], "--after-setexec"))) {
    struct aiocb *old = (void *)(uintptr_t)strtoull(argv[2], NULL, 16);
    errno = 0;
    CHECK(aio_error(old) == -1 && errno == EINVAL);
    if (!strcmp(argv[1], "--after-exec")) {
      char file[] = "/tmp/idroid-aio-setexec.XXXXXX";
      int fd = mkstemp(file);
      CHECK(fd >= 0 && unlink(file) == 0);
      a = control(fd, read_a, 1, 0);
      CHECK(aio_read(&a) == 0 && completion(&a) == 0 && close(fd) == 0);
      char key[32];
      snprintf(key, sizeof key, "%llx", (unsigned long long)(uintptr_t)&a);
      char *const args[] = {argv[0], "--after-setexec", key, NULL};
      posix_spawnattr_t attr;
      CHECK(posix_spawnattr_init(&attr) == 0);
      CHECK(posix_spawnattr_setflags(&attr, POSIX_SPAWN_SETEXEC) == 0);
      pid_t pid;
      int error = posix_spawn(&pid, argv[0], NULL, &attr, args, environ);
      errno = error;
      CHECK(0 && "POSIX_SPAWN_SETEXEC returned");
    }
    puts("done");
    return 0;
  }
  restricted = argc < 2 || strcmp(argv[1], "--xnu") != 0;
  char file[] = "/tmp/idroid-aio.XXXXXX";
  int fd = mkstemp(file);
  CHECK(fd >= 0);
  int readonly = open(file, O_RDONLY);
  CHECK(readonly >= 0 && unlink(file) == 0);
  int readable = dup(fd);
  CHECK(readable >= 0);
  for (int i = 0; i < first; ++i) write_a[i] = 49 + (i % 101);
  for (int i = 0; i < second; ++i) write_b[i] = 11 + (i % 181);

  CHECK(lseek(fd, 17, SEEK_SET) == 17);
  a = control(fd, write_a, sizeof write_a, 13);
  b = control(fd, write_b, sizeof write_b, 13 + first);
  CHECK(aio_write(&a) == 0 && aio_write(&b) == 0);
  if (restricted) {
    errno = 0;
    CHECK(aio_write(&a) == -1 && errno == EAGAIN);
    // A closed/reused guest fd must not redirect a pending filesystem write.
    CHECK(close(fd) == 0);
    CHECK(open("/dev/null", O_RDWR) == fd);
  }
  bytes(&a, first);
  bytes(&b, second);
  CHECK(lseek(readable, 0, SEEK_CUR) == 17);
  CHECK(close(fd) == 0);

  a = control(readable, read_a, first, 13);
  b = control(readable, read_b, second, 13 + first);
  CHECK(aio_read(&a) == 0 && aio_read(&b) == 0);
  bytes(&a, first);
  bytes(&b, second);
  CHECK(memcmp(write_a, read_a, first) == 0 && memcmp(write_b, read_b, second) == 0);
  CHECK(lseek(readable, 0, SEEK_CUR) == 17);

  memset(read_a, 0, first);
  a = control(readable, read_a, first, 13 + first + second - 7);
  CHECK(aio_read(&a) == 0);
  bytes(&a, 7);
  CHECK(memcmp(read_a, write_b + second - 7, 7) == 0 && read_a[7] == 0);
  a = control(readable, read_a, first, 13 + first + second);
  CHECK(aio_read(&a) == 0);
  bytes(&a, 0);

  a = control(readable, read_a, 3, 13);
  CHECK(aio_read(&a) == 0);
  pid_t child = fork();
  CHECK(child >= 0);
  if (child == 0) {
    errno = 0;
    CHECK(aio_error(&a) == -1 && errno == EINVAL);
    CHECK(aio_read(&a) == 0);
    bytes(&a, 3);
    _exit(0);
  }
  int status;
  CHECK(waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 0);
  bytes(&a, 3);

  size_t page = (size_t)getpagesize();
  void *bad = mmap(NULL, page, PROT_NONE, MAP_PRIVATE | MAP_ANON, -1, 0);
  CHECK(bad != MAP_FAILED);

  // An internal close of any descriptor for this inode would drop this
  // process's POSIX lock. AIO's own success and failure paths must not do so.
  struct flock held = {.l_start = 13, .l_len = 3, .l_type = F_WRLCK, .l_whence = SEEK_SET};
  CHECK(fcntl(readable, F_SETLK, &held) == 0);
  a = control(readable, read_a, 3, 13);
  CHECK(aio_read(&a) == 0);
  bytes(&a, 3);
  check_write_lock(readable, F_WRLCK);
  if (restricted) {
    a = control(readable, bad, 3, 13);
    errno = 0;
    CHECK(aio_write(&a) == -1 && errno == EFAULT);
    check_write_lock(readable, F_WRLCK);
  }
  held.l_type = F_UNLCK;
  CHECK(fcntl(readable, F_SETLK, &held) == 0);
  check_write_lock(readable, F_UNLCK);

  a = control(readable, bad, 3, 13);
  CHECK(aio_read(&a) == 0 && completion(&a) == EFAULT);
  errno = EDOM;
  CHECK(aio_return(&a) == 0 && errno == EDOM);
  errno = 0;
  CHECK(aio_error(&a) == -1 && errno == EINVAL);

  // XNU is the reference for the shared cases. The compatibility limits,
  // input checks and close/replacement behavior are explicit platform choices.
  if (restricted) {
    int target = dup(readable), replacement = open("/dev/null", O_RDONLY);
    CHECK(target >= 0 && replacement >= 0);
    a = control(target, read_a, 3, 13);
    CHECK(aio_read(&a) == 0 && dup2(replacement, target) == target);
    bytes(&a, 3);
    CHECK(memcmp(read_a, write_a, 3) == 0 && read(target, read_a, 3) == 0);
    CHECK(close(target) == 0 && close(replacement) == 0);

    a = control(readonly, write_a, 3, 13);
    errno = 0;
    CHECK(aio_write(&a) == -1 && errno == EBADF);
    a = control(-1, read_a, 3, 13);
    errno = 0;
    CHECK(aio_read(&a) == -1 && errno == EBADF);
    a = control(readable, read_a, 3, -1);
    errno = 0;
    CHECK(aio_read(&a) == -1 && errno == EINVAL);
    a = control(readable, read_a, 3, 13);
    a.aio_sigevent.sigev_notify = SIGEV_SIGNAL;
    a.aio_sigevent.sigev_signo = SIGUSR1;
    errno = 0;
    CHECK(aio_read(&a) == -1 && errno == ENOTSUP);
    a = control(readable, read_a, 3, 13);
    a.aio_reqprio = 1;
    errno = 0;
    CHECK(aio_read(&a) == -1 && errno == ENOTSUP);
    int pipefd[2];
    CHECK(pipe(pipefd) == 0);
    a = control(pipefd[0], read_a, 3, 0);
    errno = 0;
    CHECK(aio_read(&a) == -1 && errno == ENOTSUP);
    CHECK(close(pipefd[0]) == 0 && close(pipefd[1]) == 0);

    a = control(readable, bad, 3, 13);
    errno = 0;
    CHECK(aio_write(&a) == -1 && errno == EFAULT);
    a = control(readable, read_a, 3, 13);
    errno = 0;
    CHECK(aio_cancel(readable, &a) == -1 && errno == ENOTSUP);
    errno = 0;
    CHECK(aio_fsync(O_SYNC, &a) == -1 && errno == ENOTSUP);
    const struct aiocb *waitlist[] = {&a};
    const struct timespec timeout = {.tv_nsec = 1000};
    errno = 0;
    CHECK(aio_suspend(waitlist, 1, &timeout) == -1 && errno == ENOTSUP);
    struct aiocb *iolist[] = {&a};
    errno = 0;
    CHECK(lio_listio(LIO_NOWAIT, iolist, 1, NULL) == -1 && errno == ENOTSUP);
    struct aiocb queued[33];
    unsigned char queued_out[33];
    for (size_t i = 0; i < 32; ++i) {
      queued[i] = control(readable, &queued_out[i], 1, 13);
      CHECK(aio_read(&queued[i]) == 0);
    }
    queued[32] = control(readable, &queued_out[32], 1, 13);
    errno = 0;
    CHECK(aio_read(&queued[32]) == -1 && errno == EAGAIN);
    for (size_t i = 0; i < 32; ++i) {
      bytes(&queued[i], 1);
      CHECK(queued_out[i] == write_a[0]);
    }
  }

  CHECK(munmap(bad, page) == 0);
  CHECK(close(readonly) == 0);
  // Exec discards the completion table. Query the exact old key, even if the
  // replacement image doesn't map the control block at that same address.
  a = control(readable, read_a, 3, 13);
  CHECK(aio_read(&a) == 0 && completion(&a) == 0 && close(readable) == 0);
  char key[32];
  snprintf(key, sizeof key, "%llx", (unsigned long long)(uintptr_t)&a);
  char *const args[] = {argv[0], "--after-exec", key, NULL};
  execv(argv[0], args);
  CHECK(0 && "execv returned");
}
