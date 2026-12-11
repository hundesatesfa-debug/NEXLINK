#ifndef NEXLINK_NETBIND_H
#define NEXLINK_NETBIND_H

#include <stdint.h>

void nexlink_set_net_handle(int64_t handle);
int64_t nexlink_get_net_handle(void);
int nexlink_bind_fd(int fd);

#endif
