// SPDX-License-Identifier: GPL-3.0-or-later

// Network.framework and NSURLSession against the booted system's network: DNS, the path,
// a connection to captive.apple.com and one HTTP GET. Run explicitly (it needs the host's
// network); the boot's network is settled by the time a launchd job runs, so an argument
// can delay the checks.
#import <Foundation/Foundation.h>
#import <Network/Network.h>
#include <netdb.h>
#include <arpa/inet.h>
#include <stdlib.h>

static void resolv(void) {
  char buf[4096] = {};
  FILE* f = fopen("/etc/resolv.conf", "r");
  if (f) {
    size_t n = fread(buf, 1, sizeof buf - 1, f);
    buf[n] = 0;
    fclose(f);
  }
  printf("resolv.conf: %s\n", buf[0] ? buf : "(none)");
  struct addrinfo hints = {}, *res = NULL;
  hints.ai_family = AF_INET;
  hints.ai_socktype = SOCK_STREAM;
  int err = getaddrinfo("captive.apple.com", "443", &hints, &res);
  if (err) {
    printf("getaddrinfo: %s (%d)\n", gai_strerror(err), err);
    return;
  }
  char host[NI_MAXHOST];
  for (struct addrinfo* a = res; a; a = a->ai_next) {
    if (!getnameinfo(a->ai_addr, a->ai_addrlen, host, sizeof host, NULL, 0, NI_NUMERICHOST))
      printf("getaddrinfo: %s\n", host);
  }
  freeaddrinfo(res);
}

static void path(void) {
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  nw_path_monitor_t mon = nw_path_monitor_create();
  nw_path_monitor_set_update_handler(mon, ^(nw_path_t p) {
    printf("path: status %d (satisfied %d)\n", (int)nw_path_get_status(p), nw_path_get_status(p) == nw_path_status_satisfied);
    nw_path_enumerate_interfaces(p, ^bool(nw_interface_t itf) {
      printf("path: interface %s type %d index %u\n", nw_interface_get_name(itf),
             (int)nw_interface_get_type(itf), nw_interface_get_index(itf));
      return true;
    });
    dispatch_semaphore_signal(done);
  });
  nw_path_monitor_set_queue(mon, dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0));
  nw_path_monitor_start(mon);
  dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC));
  nw_path_monitor_cancel(mon);
}

static void connection(void) {
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  nw_endpoint_t ep = nw_endpoint_create_host("captive.apple.com", "443");
  nw_parameters_t params = nw_parameters_create_secure_tcp(NW_PARAMETERS_DEFAULT_CONFIGURATION,
                                                           NW_PARAMETERS_DEFAULT_CONFIGURATION);
  nw_connection_t conn = nw_connection_create(ep, params);
  __block int last = -1;
  nw_connection_set_state_changed_handler(conn, ^(nw_connection_state_t state, nw_error_t error) {
    int code = error ? nw_error_get_error_code(error) : 0;
    if ((int)state != last) {
      printf("connection: state %d (ready %d) error %d\n", (int)state, state == nw_connection_state_ready, code);
      last = (int)state;
    }
    if (state == nw_connection_state_ready || state == nw_connection_state_failed ||
        state == nw_connection_state_cancelled)
      dispatch_semaphore_signal(done);
  });
  nw_connection_set_queue(conn, dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0));
  nw_connection_start(conn);
  long timed = dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC));
  if (timed) printf("connection: still state %d after 10s\n", last);
  nw_connection_cancel(conn);
}

static bool fetch(NSString* url, BOOL waits) {
  NSURLSessionConfiguration* cfg = [NSURLSessionConfiguration ephemeralSessionConfiguration];
  cfg.timeoutIntervalForRequest = 8;
  cfg.timeoutIntervalForResource = 12;
  cfg.waitsForConnectivity = waits;
  NSURLSession* session = [NSURLSession sessionWithConfiguration:cfg];
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  __block NSString* result = @"(no callback)";
  __block bool ok = false;
  NSURLSessionDataTask* task = [session dataTaskWithURL:[NSURL URLWithString:url]
      completionHandler:^(NSData* data, NSURLResponse* response, NSError* error) {
        if (error) {
          result = [NSString stringWithFormat:@"error %ld %@", (long)error.code, error.localizedDescription];
        } else {
          NSHTTPURLResponse* http = (NSHTTPURLResponse*)response;
          ok = http.statusCode == 200 && data.length > 0;
          result = [NSString stringWithFormat:@"status %ld bytes %lu", (long)http.statusCode, (unsigned long)data.length];
        }
        dispatch_semaphore_signal(done);
      }];
  NSDate* start = [NSDate date];
  [task resume];
  long timed = dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 20 * NSEC_PER_SEC));
  printf("urlsession: %s waits=%d %s after %.1fs\n", url.UTF8String, waits, result.UTF8String ?: "(nil)",
         -[start timeIntervalSinceNow]);
  [session invalidateAndCancel];
  return ok && !timed;
}

int main(int argc, char** argv) {
  @autoreleasepool {
    if (argc > 1) sleep((unsigned)atoi(argv[1]));
    resolv();
    path();
    connection();
    bool ok = fetch(@"https://captive.apple.com/hotspot-detect.html", NO);
    puts(ok ? "done" : "FAILED");
    return ok ? 0 : 1;
  }
}
