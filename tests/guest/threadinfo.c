// SPDX-License-Identifier: GPL-3.0-or-later

// An immediate scheduling query on a newly created thread, as video decoders do.
#include <mach/mach.h>
#include <mach/policy.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <unistd.h>

static void* worker(void* arg) {
  atomic_int* stop = arg;
  while (!atomic_load(stop)) usleep(1000);
  return NULL;
}

int main(void) {
  for (int i = 0; i < 12; ++i) {
    atomic_int stop = 0;
    pthread_t t;
    if (pthread_create(&t, NULL, worker, &stop)) return 1;
    // Do not wait for any signal from the worker: the port must already be usable.
    thread_t port = pthread_mach_thread_np(t);
    thread_basic_info_data_t basic = {0};
    policy_timeshare_info_data_t share = {0};
    mach_msg_type_number_t nb = THREAD_BASIC_INFO_COUNT, ns = POLICY_TIMESHARE_INFO_COUNT;
    kern_return_t br = thread_info(port, THREAD_BASIC_INFO, (thread_info_t)&basic, &nb);
    kern_return_t sr = thread_info(port, THREAD_SCHED_TIMESHARE_INFO, (thread_info_t)&share, &ns);
    mach_msg_type_number_t short_count = 1;
    kern_return_t short_ret = thread_info(port, THREAD_BASIC_INFO, (thread_info_t)&basic, &short_count);
    atomic_store(&stop, 1);
    pthread_join(t, NULL);
    if (br || sr || nb != THREAD_BASIC_INFO_COUNT || ns != POLICY_TIMESHARE_INFO_COUNT ||
        basic.policy != POLICY_TIMESHARE || share.base_priority <= 0 || short_ret != KERN_INVALID_ARGUMENT) {
      printf("iteration=%d basic=%d/%u timeshare=%d/%u short=%d\n", i, br, nb, sr, ns, short_ret);
      return 1;
    }
  }
  puts("done");
  return 0;
}
