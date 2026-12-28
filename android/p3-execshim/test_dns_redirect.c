/* Host harness for execshim DNS redirect (self-contained).
 * Build: gcc -O2 -o test_dns_redirect test_dns_redirect.c -pthread
 *        gcc -shared -fPIC -O2 -o execshim_host.so execshim.c -ldl
 * Run:   LD_PRELOAD=./execshim_host.so ./test_dns_redirect
 * Starts a UDP echo server on an ephemeral loopback port, points
 * P3_SANDBOX_DNS at it, and verifies:
 *  - sendto / connect+send / sendmsg to 127.0.0.1:53 are redirected
 *    to the echo server, reply source rewritten to port 53
 *    (recvfrom and recvmsg paths);
 *  - oversized sockaddr (len > 128) on sendto/sendmsg/connect is
 *    passed through untouched: no redirect, no echo reply (the old
 *    code truncated to 128 bytes and redirected). */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <unistd.h>

static int echo_port;
static void *echo_thread(void *arg) {
    int fd = *(int *)arg;
    char buf[256];
    for (;;) {
        struct sockaddr_in src = {0};
        socklen_t sl = sizeof src;
        ssize_t n = recvfrom(fd, buf, sizeof buf, 0,
                             (struct sockaddr *)&src, &sl);
        if (n > 0) sendto(fd, buf, n, 0, (struct sockaddr *)&src, sl);
    }
    return NULL;
}
static _Atomic int b_hits;
static void *echo_thread_b(void *arg) {
    int fd = *(int *)arg; char buf[256];
    for (;;) {
        struct sockaddr_in src = {0}; socklen_t sl = sizeof src;
        ssize_t n = recvfrom(fd, buf, sizeof buf, 0, (struct sockaddr *)&src, &sl);
        if (n > 0) { atomic_fetch_add(&b_hits, 1); sendto(fd, "B!", 2, 0, (struct sockaddr *)&src, sl); }
    }
    return NULL;
}
static struct sockaddr_in dst53(void) {
    struct sockaddr_in d = {0};
    d.sin_family = AF_INET;
    d.sin_port = htons(53);
    d.sin_addr.s_addr = htonl(0x7f000001);
    return d;
}
static int udp_fd(int timeout_ms) {
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    struct timeval tv = {timeout_ms / 1000, (timeout_ms % 1000) * 1000};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    return fd;
}
static int expect_reply53(int fd, const char *want) {
    char buf[64];
    struct sockaddr_in src = {0};
    socklen_t sl = sizeof src;
    ssize_t n = recvfrom(fd, buf, sizeof buf, 0,
                         (struct sockaddr *)&src, &sl);
    return n == (ssize_t)strlen(want) && !memcmp(buf, want, n) &&
           ntohs(src.sin_port) == 53;
}
static int expect_no_reply(int fd) {
    char buf[64];
    ssize_t n = recvfrom(fd, buf, sizeof buf, 0, NULL, NULL);
    return n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK);
}
#define CHECK(cond, name) do { \
    if (!(cond)) { printf("FAIL %s\n", name); return 1; } \
    printf("ok %s\n", name); } while (0)

int main(void) {
    int efd = socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in ea = {0};
    ea.sin_family = AF_INET;
    ea.sin_addr.s_addr = htonl(0x7f000001);
    if (bind(efd, (struct sockaddr *)&ea, sizeof ea)) { perror("bind"); return 1; }
    socklen_t el = sizeof ea;
    getsockname(efd, (struct sockaddr *)&ea, &el);
    echo_port = ntohs(ea.sin_port);
    pthread_t th;
    pthread_create(&th, NULL, echo_thread, &efd);
    char env[64];
    snprintf(env, sizeof env, "127.0.0.1:%d", echo_port);
    setenv("P3_SANDBOX_DNS", env, 1);

    struct sockaddr_in dst = dst53();
    /* sendto + recvfrom */
    int fd = udp_fd(2000);
    CHECK(sendto(fd, "ping", 4, 0, (struct sockaddr *)&dst, sizeof dst) == 4,
          "sendto sent");
    CHECK(expect_reply53(fd, "ping"), "sendto redirect + recvfrom src53");
    close(fd);
    /* connect + send */
    fd = udp_fd(2000);
    CHECK(connect(fd, (struct sockaddr *)&dst, sizeof dst) == 0, "connect ok");
    CHECK(send(fd, "pong", 4, 0) == 4, "connect send");
    CHECK(expect_reply53(fd, "pong"), "connect redirect + src53");
    close(fd);
    /* sendmsg + recvmsg */
    fd = udp_fd(2000);
    struct iovec iov = {(void *)"msg!", 4};
    struct msghdr mh = {0};
    mh.msg_name = &dst; mh.msg_namelen = sizeof dst;
    mh.msg_iov = &iov; mh.msg_iovlen = 1;
    CHECK(sendmsg(fd, &mh, 0) == 4, "sendmsg sent");
    char rbuf[64];
    struct iovec riov = {rbuf, sizeof rbuf};
    struct sockaddr_in rsrc = {0};
    struct msghdr rmh = {0};
    rmh.msg_name = &rsrc; rmh.msg_namelen = sizeof rsrc;
    rmh.msg_iov = &riov; rmh.msg_iovlen = 1;
    ssize_t rn = recvmsg(fd, &rmh, 0);
    CHECK(rn == 4 && !memcmp(rbuf, "msg!", 4) &&
          ntohs(rsrc.sin_port) == 53, "sendmsg redirect + recvmsg src53");
    close(fd);
    /* oversized sockaddr: passthrough, no redirect */
    unsigned char big[200];
    memset(big, 0, sizeof big);
    memcpy(big, &dst, sizeof dst);
    fd = udp_fd(1000);
    ssize_t sn = sendto(fd, "over", 4, 0, (struct sockaddr *)big, sizeof big);
    CHECK(sn < 0 || expect_no_reply(fd), "oversized sendto not redirected");
    close(fd);
    fd = udp_fd(1000);
    struct iovec oiov = {(void *)"over", 4};
    struct msghdr omh = {0};
    omh.msg_name = big; omh.msg_namelen = sizeof big;
    omh.msg_iov = &oiov; omh.msg_iovlen = 1;
    sn = sendmsg(fd, &omh, 0);
    CHECK(sn < 0 || expect_no_reply(fd), "oversized sendmsg not redirected");
    close(fd);
    fd = udp_fd(1000);
    int cr = connect(fd, (struct sockaddr *)big, sizeof big);
    if (cr == 0) send(fd, "over", 4, 0);
    CHECK(cr < 0 || expect_no_reply(fd), "oversized connect not redirected");
    close(fd);

    /* short receive capacity 0..7: never read/rewrite past it */
    for (unsigned cap = 0; cap < 8; cap++) {
        fd = udp_fd(2000);
        CHECK(sendto(fd, "tiny", 4, 0, (struct sockaddr *)&dst, sizeof dst) == 4,
              "short-cap sendto sent");
        unsigned char raw[16]; memset(raw, 0xAA, sizeof raw);
        char tbuf[64]; socklen_t tl = cap;
        ssize_t tn = recvfrom(fd, tbuf, sizeof tbuf, 0,
                              (struct sockaddr *)raw, &tl);
        int canary = 1;
        for (unsigned i = cap; i < sizeof raw; i++) if (raw[i] != 0xAA) canary = 0;
        CHECK(tn == 4 && !memcmp(tbuf, "tiny", 4) && canary,
              "short-cap recvfrom untouched past capacity");
        close(fd);
        fd = udp_fd(2000);
        CHECK(sendto(fd, "tiny", 4, 0, (struct sockaddr *)&dst, sizeof dst) == 4,
              "short-cap sendto sent (msg)");
        memset(raw, 0xAA, sizeof raw);
        struct iovec tiov = {tbuf, sizeof tbuf};
        struct msghdr tmh = {0};
        tmh.msg_name = raw; tmh.msg_namelen = cap;
        tmh.msg_iov = &tiov; tmh.msg_iovlen = 1;
        tn = recvmsg(fd, &tmh, 0);
        canary = 1;
        for (unsigned i = cap; i < sizeof raw; i++) if (raw[i] != 0xAA) canary = 0;
        CHECK(tn == 4 && !memcmp(tbuf, "tiny", 4) && canary,
              "short-cap recvmsg untouched past capacity");
        close(fd);
    }

    /* endpoint switch A->B, unset, malformed, port=53 passthrough */
    int efd2 = socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in ea2 = {0};
    ea2.sin_family = AF_INET; ea2.sin_addr.s_addr = htonl(0x7f000001);
    if (bind(efd2, (struct sockaddr *)&ea2, sizeof ea2)) { perror("bind2"); return 1; }
    socklen_t el2 = sizeof ea2; getsockname(efd2, (struct sockaddr *)&ea2, &el2);
    pthread_t th2; pthread_create(&th2, NULL, echo_thread_b, &efd2);
    char env2[64]; snprintf(env2, sizeof env2, "127.0.0.1:%d", ntohs(ea2.sin_port));
    setenv("P3_SANDBOX_DNS", env2, 1);
    fd = udp_fd(2000);
    CHECK(sendto(fd, "swch", 4, 0, (struct sockaddr *)&dst, sizeof dst) == 4, "switch sendto");
    CHECK(expect_reply53(fd, "B!") && atomic_load(&b_hits) == 1, "endpoint A->B switch redirect hits B");
    close(fd);
    unsetenv("P3_SANDBOX_DNS");
    fd = udp_fd(1000);
    ssize_t un = sendto(fd, "none", 4, 0, (struct sockaddr *)&dst, sizeof dst);
    CHECK(un < 0 || expect_no_reply(fd), "unset passthrough no redirect");
    close(fd);
    setenv("P3_SANDBOX_DNS", "garbage", 1);
    fd = udp_fd(1000);
    un = sendto(fd, "bad!", 4, 0, (struct sockaddr *)&dst, sizeof dst);
    CHECK(un < 0 || expect_no_reply(fd), "malformed passthrough no redirect");
    close(fd);
    setenv("P3_SANDBOX_DNS", "127.0.0.1:53", 1);
    fd = udp_fd(1000);
    un = sendto(fd, "p53!", 4, 0, (struct sockaddr *)&dst, sizeof dst);
    CHECK(un < 0 || expect_no_reply(fd), "port53 passthrough no redirect");
    close(fd);
    setenv("P3_SANDBOX_DNS", env, 1);

    /* deterministic destination via connect+getpeername */
    setenv("P3_SANDBOX_DNS", "127.0.0.1:53", 1);
    fd = udp_fd(1000);
    CHECK(connect(fd, (struct sockaddr *)&dst, sizeof dst) == 0, "port53 connect");
    struct sockaddr_in peer = {0}; socklen_t plen = sizeof peer;
    CHECK(getpeername(fd, (struct sockaddr *)&peer, &plen) == 0 && ntohs(peer.sin_port) == 53, "port53 peer stays 53");
    close(fd);
    setenv("P3_SANDBOX_DNS", env, 1);
    fd = udp_fd(1000);
    CHECK(connect(fd, (struct sockaddr *)&dst, sizeof dst) == 0, "redirect connect");
    plen = sizeof peer; memset(&peer,0,sizeof peer);
    CHECK(getpeername(fd, (struct sockaddr *)&peer, &plen) == 0 && ntohs(peer.sin_port) == ntohs(ea.sin_port), "redirect peer is forwarder");
    close(fd);
    printf("PASS endpoint-switch unset malformed port53-deterministic\n");

    printf("PASS dns redirect sendto+connect+sendmsg, recvfrom+recvmsg src53, oversized passthrough, short-cap 0..7\n");
    return 0;
}
