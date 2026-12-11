#include "netbind.h"
#include <stdatomic.h>

#ifdef __ANDROID__
#include <android/multinetwork.h>
#endif

static _Atomic int64_t g_active_net_handle = 0;

void nexlink_set_net_handle(int64_t handle) {
    atomic_store(&g_active_net_handle, handle);
}

int64_t nexlink_get_net_handle(void) {
    return atomic_load(&g_active_net_handle);
}

int nexlink_bind_fd(int fd) {
#ifdef __ANDROID__
    int64_t handle = atomic_load(&g_active_net_handle);
    if (handle > 0 && fd >= 0) {
        return android_setsocknetwork((net_handle_t)handle, fd);
    }
#else
    (void)fd;
#endif
    return 0;
}
