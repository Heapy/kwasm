#ifndef KWASM_NET_H
#define KWASM_NET_H

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stdint.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

/* Keep sockaddr layout and platform-specific socket options out of common Kotlin. */
typedef struct {
    int v6, port, scope, flow;
    signed char ip[16];
} kw_address;

static inline int kw_parse(const char *text, kw_address *out) {
    memset(out, 0, sizeof(*out));
    out->v6 = strchr(text, ':') != NULL;
    return inet_pton(out->v6 ? AF_INET6 : AF_INET, text, out->ip);
}
static inline socklen_t kw_addr(const kw_address *a, struct sockaddr_storage *storage) {
    memset(storage, 0, sizeof(*storage));
    if (a->v6) {
        struct sockaddr_in6 *s = (struct sockaddr_in6 *)storage;
#ifdef __APPLE__
        s->sin6_len = sizeof(*s);
#endif
        s->sin6_family = AF_INET6;
        s->sin6_port = htons(a->port);
        s->sin6_scope_id = (uint32_t)a->scope;
        s->sin6_flowinfo = htonl(a->flow);
        memcpy(&s->sin6_addr, a->ip, 16);
        return sizeof(*s);
    }
    struct sockaddr_in *s = (struct sockaddr_in *)storage;
#ifdef __APPLE__
    s->sin_len = sizeof(*s);
#endif
    s->sin_family = AF_INET;
    s->sin_port = htons(a->port);
    memcpy(&s->sin_addr, a->ip, 4);
    return sizeof(*s);
}
static inline void kw_result(const struct sockaddr_storage *a, kw_address *out) {
    memset(out, 0, sizeof(*out));
    if (a->ss_family == AF_INET6) {
        const struct sockaddr_in6 *s = (const struct sockaddr_in6 *)a;
        out->v6 = 1;
        out->scope = (int)s->sin6_scope_id;
        out->flow = (int)ntohl(s->sin6_flowinfo);
        out->port = ntohs(s->sin6_port);
        memcpy(out->ip, &s->sin6_addr, 16);
    } else {
        const struct sockaddr_in *s = (const struct sockaddr_in *)a;
        out->port = ntohs(s->sin_port);
        memcpy(out->ip, &s->sin_addr, 4);
    }
}
static inline int kw_setopt(int fd, int level, int name, int value) {
    return setsockopt(fd, level, name, &value, sizeof(value)) == 0 ? 0 : -errno;
}
static inline int kw_setup(int fd) {
    if (fd < 0) return -errno;
    if (fcntl(fd, F_SETFL, O_NONBLOCK) < 0 || fcntl(fd, F_SETFD, FD_CLOEXEC) < 0
#ifdef SO_NOSIGPIPE
        || kw_setopt(fd, SOL_SOCKET, SO_NOSIGPIPE, 1) != 0
#endif
    ) {
        int failure = errno;
        close(fd);
        return -failure;
    }
    return fd;
}
static inline int kw_open(int tcp, int v6) {
    int fd = kw_setup(socket(v6 ? AF_INET6 : AF_INET, tcp ? SOCK_STREAM : SOCK_DGRAM, 0));
    if (fd >= 0 && v6 && kw_setopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, 1) != 0) {
        int failure = errno;
        close(fd);
        return -failure;
    }
    return fd;
}
static inline int kw_local(int fd, kw_address *out) {
    struct sockaddr_storage a;
    socklen_t n = sizeof(a);
    if (getsockname(fd, (struct sockaddr *)&a, &n) < 0) return -errno;
    kw_result(&a, out);
    return 0;
}
static inline int kw_bind(int fd, int tcp, const kw_address *target) {
    struct sockaddr_storage a;
    socklen_t n = kw_addr(target, &a);
    if (bind(fd, (struct sockaddr *)&a, n) == 0) return 0;
    if (!tcp || errno != EADDRINUSE) return -errno;
    if (kw_setopt(fd, SOL_SOCKET, SO_REUSEADDR, 1) < 0) return -errno;
    return bind(fd, (struct sockaddr *)&a, n) < 0 ? -errno : 0;
}
static inline int kw_listen(int fd, int backlog) {
    kw_setopt(fd, SOL_SOCKET, SO_REUSEADDR, 1);
    return listen(fd, backlog) < 0 ? -errno : 0;
}
static inline int kw_accept(int fd, kw_address *out) {
    struct sockaddr_storage a;
    socklen_t n = sizeof(a);
    int next = kw_setup(accept(fd, (struct sockaddr *)&a, &n));
    if (next >= 0) kw_result(&a, out);
    return next;
}
static inline int kw_connect(int fd, const kw_address *target) {
    struct sockaddr_storage a;
    socklen_t n = kw_addr(target, &a);
    return connect(fd, (struct sockaddr *)&a, n) < 0 ? -errno : 0;
}
static inline int kw_ready(int fd, int write) {
    struct pollfd p = {fd, write ? POLLOUT : POLLIN, 0};
    int ready = poll(&p, 1, 0);
    return ready < 0 ? -errno : ready;
}
static inline int kw_connected(int fd) {
    int ready = kw_ready(fd, 1);
    if (ready <= 0) return ready < 0 ? ready : -EINPROGRESS;
    int error = 0;
    socklen_t n = sizeof(error);
    return getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &n) < 0 ? -errno : -error;
}
static inline int kw_recv(int fd, signed char *data, int size, kw_address *out) {
    struct sockaddr_storage a;
    socklen_t len = sizeof(a);
    ssize_t n = recvfrom(fd, data, size, 0, out ? (struct sockaddr *)&a : NULL, out ? &len : NULL);
    if (n < 0) return -errno;
    if (out) kw_result(&a, out);
    return (int)n;
}
static inline int kw_send(int fd, const signed char *data, int size, const kw_address *target) {
    struct sockaddr_storage a;
    socklen_t len = target ? kw_addr(target, &a) : 0;
    int flags = 0;
#ifdef MSG_NOSIGNAL
    flags = MSG_NOSIGNAL;
#endif
    ssize_t n = sendto(fd, data, size, flags, target ? (struct sockaddr *)&a : NULL, len);
    return n < 0 ? -errno : (int)n;
}
static inline int kw_hop(int fd, int v6, int n) {
    return v6 ? kw_setopt(fd, IPPROTO_IPV6, IPV6_UNICAST_HOPS, n) : kw_setopt(fd, IPPROTO_IP, IP_TTL, n);
}
static inline int kw_idle(int fd, int seconds) {
#ifdef TCP_KEEPIDLE
    return kw_setopt(fd, IPPROTO_TCP, TCP_KEEPIDLE, seconds);
#else
    return kw_setopt(fd, IPPROTO_TCP, TCP_KEEPALIVE, seconds);
#endif
}
static inline int kw_keep_count(int fd, int n) { return kw_setopt(fd, IPPROTO_TCP, TCP_KEEPCNT, n); }
static inline int kw_keep_interval(int fd, int n) { return kw_setopt(fd, IPPROTO_TCP, TCP_KEEPINTVL, n); }
static inline void kw_shutdown(int fd, int write) { shutdown(fd, write ? SHUT_WR : SHUT_RD); }
#endif
