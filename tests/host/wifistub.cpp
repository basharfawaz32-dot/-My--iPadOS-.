// SPDX-License-Identifier: GPL-3.0-or-later

// Stubs for host tests that link the kernel's socket, IOKit, host-link and process code
// without kernel/wifi.cpp. The real bridge is exercised on a device; these tests only
// need its entry points to link and to keep the previous Ethernet behavior.
#include "../../kernel/wifi.h"

namespace idroid::wifi {

void init() {}
bool wait_for_report() { return false; }
void report(const Report&) {}
void current(Report* out) {
  if (out) *out = Report{};
}
void set_enabled(bool) {}
bool enabled() { return false; }
bool internet_allowed() { return true; }
bool handle_ioctl(int, uint32_t, uint64_t, trap::Sys*) { return false; }
int open_kev_socket() { return -1; }
bool set_kev_filter(int, uint64_t, trap::Sys*) { return false; }
int open_route_socket() { return -1; }
bool handle_route_write(int, uint64_t, size_t, trap::Sys*) { return false; }
void on_fd_closed(int) {}
void before_fork() {}
void after_fork(bool) {}

}  // namespace idroid::wifi
