// SPDX-License-Identifier: GPL-3.0-or-later
// Darwin's NECP interface reply used by Network.framework.
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static uint32_t u32_at(const unsigned char* b, size_t off) {
  uint32_t v;
  memcpy(&v, b + off, sizeof v);
  return v;
}

int main(void) {
  int fd = (int)syscall(501, 0);  // necp_open
  if (fd < 0) { perror("necp_open"); return 1; }
  unsigned char b[256];
  memset(b, 0x5a, sizeof b);
  uint32_t index = 4;
  if (syscall(502, fd, 9, &index, sizeof index, b, sizeof b) < 0) {
    perror("COPY_INTERFACE"); return 1;
  }
  printf("index=%u generation=%u functional_type=%u mtu=%u\n",
         u32_at(b, 24), u32_at(b, 28), u32_at(b, 32), u32_at(b, 44));
  if (memcmp(b, "en0\0", 4) || u32_at(b, 24) != 4 || u32_at(b, 28) != 1 ||
      u32_at(b, 32) != 3 || u32_at(b, 44) != 1500) return 1;
  index = 1;
  if (syscall(502, fd, 9, &index, sizeof index, b, sizeof b) < 0) {
    perror("COPY_INTERFACE lo0"); return 1;
  }
  if (memcmp(b, "lo0\0", 4) || u32_at(b, 24) != 1 ||
      u32_at(b, 32) != 1 || u32_at(b, 44) != 16384) return 1;
  if (syscall(502, fd, 9, &index, sizeof index, b, 47) != -1 || errno != EINVAL) return 1;
  close(fd);
  puts("done");
  return 0;
}
