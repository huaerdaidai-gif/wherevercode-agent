/* P3 exec shim: let musl opencode re-execute itself on Android.
 *
 * Root cause (K70, 310/311): opencode is started through the bundled
 * musl loader, so process.execPath is the LOADER, not opencode. Its
 * ACP/standalone mode spawns [execPath, "serve", ...], i.e.
 * [ld-musl-aarch64.so.1, "serve", ...]; the loader tries to load a
 * program literally named "serve" and the private server exits
 * before reporting readiness. Patching PT_INTERP is not an option:
 * Bun single-executable payloads locate themselves via internal
 * offsets and a rewritten program header corrupts that layout.
 *
 * This LD_PRELOAD shim intercepts execve/execv/execvp/execvpe and
 * posix_spawn/posix_spawnp. Only spawns whose target is the musl
 * loader and whose first argument is "serve" are rewritten to
 * [loader, $OPENCODE_BIN, "serve", ...] with LD_PRELOAD restored
 * for the child (the serve process needs the shim too). Everything
 * else passes through untouched.
 *
 * Child hygiene: a constructor removes LD_PRELOAD from our own
 * environment before the runtime snapshots it, so shell tools and
 * MCP servers spawned later do not inherit a musl preload (which
 * would break bionic binaries). The rewritten serve spawn gets
 * LD_PRELOAD=$P3_EXECSHIM explicitly in its envp.
 *
 * Required env (set by the P3 wrapper):
 *   OPENCODE_BIN  absolute path of the real opencode binary
 *   P3_LOADER     absolute path of ld-musl-aarch64.so.1
 *   P3_EXECSHIM   absolute path of this shim
 *   P3_SANDBOX_DNS (optional) 127.0.0.1:<port> of the SandboxDns
 *     forwarder; enables the DNS redirect at the bottom of this
 *     file (musl/c-ares default 127.0.0.1:53 UDP -> forwarder).
 *
 * Build (aarch64 musl, no libc link: symbols resolve from the host
 * process's musl libc at load time):
 *   clang --target=aarch64-linux-musl -fuse-ld=lld -nostdlib -shared \
 *     -fPIC -O2 -Wl,-soname,execshim.so -Wl,--build-id=none -s \
 *     -o execshim.so execshim.c
 */
typedef unsigned long size_t;

extern void *dlsym(void *handle, const char *symbol);
extern char *getenv(const char *name);
extern int unsetenv(const char *name);
extern void *malloc(size_t size);
extern void free(void *ptr);

#define RTLD_NEXT ((void *)-1L)
#define NULL ((void *)0)

typedef int (*execve_fn)(const char *, char *const *, char *const *);
typedef int (*spawn_fn)(int *, const char *, const void *,
                        const void *, char *const *, char *const *);

static size_t xlen(const char *s) {
    size_t n = 0;
    while (s && s[n]) n++;
    return n;
}

static int xeq(const char *a, const char *b) {
    size_t i = 0;
    if (!a || !b) return 0;
    while (a[i] && a[i] == b[i]) i++;
    return a[i] == b[i];
}

static const char *xbase(const char *p) {
    const char *b = p;
    if (!p) return p;
    for (const char *s = p; *s; s++)
        if (*s == '/') b = s + 1;
    return b;
}

static int xstarts(const char *s, const char *prefix) {
    size_t i = 0;
    if (!s || !prefix) return 0;
    while (prefix[i]) {
        if (s[i] != prefix[i]) return 0;
        i++;
    }
    return 1;
}

__attribute__((constructor)) static void p3_shim_init(void) {
    /* Keep the preload out of the environment the runtime and its
     * tool children inherit; rewritten spawns re-add it explicitly. */
    unsetenv("LD_PRELOAD");
}

/* Is this spawn the loader-as-execPath "serve" re-exec? */
static int is_loader_serve(const char *path, char *const argv[]) {
    const char *loader;
    if (!path || !argv || !argv[0] || !argv[1]) return 0;
    /* A loader spawn whose first argument is a bare word (no '/')
     * is a subcommand ("serve", ...), not a program path: that is
     * the execPath re-exec. A real loader invocation passes a path. */
    for (const char *p = argv[1]; *p; p++)
        if (*p == '/') return 0;
    loader = getenv("P3_LOADER");
    if (loader && xeq(path, loader)) return 1;
    return xeq(xbase(path), "ld-musl-aarch64.so.1");
}

/* Build rewritten argv: [argv0, OPENCODE_BIN, argv1, argv2, ...].
 * Caller frees the array (strings are borrowed). NULL on failure. */
static char **rewrite_argv(char *const argv[]) {
    const char *bin = getenv("OPENCODE_BIN");
    size_t n = 0, i;
    char **out;
    if (!bin || !bin[0]) return NULL;
    while (argv[n]) n++;
    out = (char **)malloc((n + 2) * sizeof(char *));
    if (!out) return NULL;
    out[0] = argv[0];
    out[1] = (char *)bin;
    for (i = 1; i < n; i++) out[i + 1] = argv[i];
    out[n + 1] = NULL;
    return out;
}

/* Copy envp, forcing LD_PRELOAD=$P3_EXECSHIM. The added string is
 * allocated and intentionally leaked for exec (image replaced);
 * posix_spawn callers free array + string via free_envp(). */
static char **rewrite_envp(char *const envp[], char **added) {
    const char *shim = getenv("P3_EXECSHIM");
    size_t n = 0, i, out_n = 0;
    char **out;
    *added = NULL;
    if (!shim || !shim[0]) return NULL;
    if (envp) while (envp[n]) n++;
    out = (char **)malloc((n + 2) * sizeof(char *));
    if (!out) return NULL;
    for (i = 0; i < n; i++) {
        if (xstarts(envp[i], "LD_PRELOAD=")) continue;
        out[out_n++] = envp[i];
    }
    {
        static const char key[] = "LD_PRELOAD=";
        size_t klen = sizeof(key) - 1, slen = xlen(shim), j;
        char *s = (char *)malloc(klen + slen + 1);
        if (!s) { free(out); return NULL; }
        for (j = 0; j < klen; j++) s[j] = key[j];
        for (j = 0; j < slen; j++) s[klen + j] = shim[j];
        s[klen + slen] = 0;
        *added = s;
        out[out_n++] = s;
    }
    out[out_n] = NULL;
    return out;
}

extern char **environ;

int execve(const char *path, char *const argv[], char *const envp[]) {
    execve_fn real_fn = (execve_fn)dlsym(RTLD_NEXT, "execve");
    if (is_loader_serve(path, argv)) {
        char **new_argv = rewrite_argv(argv);
        char *added = NULL;
        char **new_envp = rewrite_envp(envp, &added);
        if (new_argv && new_envp)
            return real_fn(path, new_argv, new_envp);
        /* Fall through to the original call on allocation failure:
         * no worse than without the shim. */
    }
    return real_fn(path, argv, envp);
}

int execv(const char *path, char *const argv[]) {
    return execve(path, argv, environ);
}

int execvp(const char *file, char *const argv[]) {
    /* Loader spawns use an absolute execPath; a PATH lookup for the
     * loader basename still deserves the rewrite. */
    if (is_loader_serve(file, argv)) {
        const char *loader = getenv("P3_LOADER");
        if (loader && loader[0])
            return execve(loader, argv, environ);
    }
    {
        typedef int (*fn)(const char *, char *const *);
        fn real_fn = (fn)dlsym(RTLD_NEXT, "execvp");
        return real_fn(file, argv);
    }
}

int execvpe(const char *file, char *const argv[], char *const envp[]) {
    if (is_loader_serve(file, argv)) {
        const char *loader = getenv("P3_LOADER");
        if (loader && loader[0])
            return execve(loader, argv, envp);
    }
    {
        typedef int (*fn)(const char *, char *const *, char *const *);
        fn real_fn = (fn)dlsym(RTLD_NEXT, "execvpe");
        return real_fn(file, argv, envp);
    }
}

static int spawn_common(const char *sym, int *pid, const char *path,
                        const void *actions, const void *attr,
                        char *const argv[], char *const envp[]) {
    spawn_fn real_fn = (spawn_fn)dlsym(RTLD_NEXT, sym);
    if (is_loader_serve(path, argv)) {
        char **new_argv = rewrite_argv(argv);
        char *added = NULL;
        char **new_envp = rewrite_envp(envp, &added);
        if (new_argv && new_envp) {
            int rc = real_fn(pid, path, actions, attr,
                             new_argv, new_envp);
            free(new_argv);
            free(new_envp);
            free(added);
            return rc;
        }
        free(new_argv);
        free(new_envp);
        free(added);
    }
    return real_fn(pid, path, actions, attr, argv, envp);
}

int posix_spawn(int *pid, const char *path, const void *actions,
                const void *attr, char *const argv[],
                char *const envp[]) {
    return spawn_common("posix_spawn", pid, path, actions, attr,
                        argv, envp);
}

int posix_spawnp(int *pid, const char *file, const void *actions,
                 const void *attr, char *const argv[],
                 char *const envp[]) {
    if (is_loader_serve(file, argv)) {
        const char *loader = getenv("P3_LOADER");
        if (loader && loader[0])
            return spawn_common("posix_spawn", pid, loader, actions,
                                attr, argv, envp);
    }
    return spawn_common("posix_spawnp", pid, file, actions, attr,
                        argv, envp);
}

/* ---- Sandbox DNS redirect (a0968d93 round2) ----
 * musl/c-ares in the sandbox read /etc/resolv.conf, which does not
 * exist in the App sandbox, so they default to nameserver
 * 127.0.0.1:53. An unprivileged App cannot bind 53 (EACCES), so
 * SandboxDns forwards on a high port instead; a listener alone
 * does nothing because the resolver never sends there. This shim
 * is already LD_PRELOADed into the musl opencode process, so it
 * rewrites UDP destinations 127.0.0.1:53 -> 127.0.0.1:$P3_SANDBOX_DNS
 * port on connect/sendto/sendmsg, and rewrites the source port of
 * replies back to 53 on recvfrom/recvmsg (musl and c-ares validate
 * the reply source). Only loopback :53 UDP is touched; TCP and
 * non-loopback destinations pass through unchanged. When
 * P3_SANDBOX_DNS is unset/invalid or names port 53, everything
 * passes through. Env is read per call so a forwarder restart on a
 * new port is picked up by new queries. */
extern int getsockopt(int fd, int level, int optname, void *optval,
                      unsigned *optlen);

typedef long ssize_t;
typedef ssize_t (*sendto_fn)(int, const void *, size_t, int,
                             const void *, unsigned);
typedef ssize_t (*recvfrom_fn)(int, void *, size_t, int, void *,
                               unsigned *);
typedef int (*connect_fn)(int, const void *, unsigned);
typedef ssize_t (*msg_fn)(int, const void *, int);
typedef ssize_t (*recvmsg_fn)(int, void *, int);

struct p3_msghdr {
    void *msg_name;
    unsigned msg_namelen;
    void *msg_iov;
    size_t msg_iovlen;
    void *msg_control;
    size_t msg_controllen;
    int msg_flags;
};

/* Port from P3_SANDBOX_DNS="127.0.0.1:<port>", or 0 when absent,
 * malformed, or 53 (no redirect needed/possible). */
static int dns_redirect_port(void) {
    const char *env = getenv("P3_SANDBOX_DNS");
    const char *colon = NULL;
    long port = 0;
    if (!env) return 0;
    for (const char *p = env; *p; p++)
        if (*p == ':') colon = p;
    if (!colon || !colon[1]) return 0;
    for (const char *p = colon + 1; *p; p++) {
        if (*p < '0' || *p > '9') return 0;
        port = port * 10 + (*p - '0');
        if (port > 65535) return 0;
    }
    if (port <= 0 || port == 53) return 0;
    return (int)port;
}

static int is_udp_socket(int fd) {
    int type = 0;
    unsigned len = sizeof(type);
    if (getsockopt(fd, 1 /*SOL_SOCKET*/, 3 /*SO_TYPE*/, &type, &len) != 0)
        return 0;
    return (type & 0xf) == 2 /*SOCK_DGRAM*/;
}

/* sockaddr_in for 127.0.0.1:<port>? Bytes: family(2, LE host order
 * on aarch64/x86_64), port big-endian, addr 127.0.0.1. */
static int is_loopback_port(const unsigned char *sa, unsigned len,
                            int port) {
    return sa && len >= 8 && sa[0] == 2 && sa[1] == 0 &&
           sa[2] == (unsigned char)(port >> 8) &&
           sa[3] == (unsigned char)(port & 0xff) &&
           sa[4] == 127 && sa[5] == 0 && sa[6] == 0 && sa[7] == 1;
}

static void set_port(unsigned char *sa, int port) {
    sa[2] = (unsigned char)(port >> 8);
    sa[3] = (unsigned char)(port & 0xff);
}

int connect(int fd, const void *addr, unsigned len) {
    connect_fn real_fn = (connect_fn)dlsym(RTLD_NEXT, "connect");
    int port = dns_redirect_port();
    if (port && len <= 128 && is_loopback_port((const unsigned char *)addr, len, 53) &&
        is_udp_socket(fd)) {
        unsigned char copy[128];
        unsigned n = len < sizeof(copy) ? len : sizeof(copy);
        for (unsigned i = 0; i < n; i++)
            copy[i] = ((const unsigned char *)addr)[i];
        set_port(copy, port);
        return real_fn(fd, copy, n);
    }
    return real_fn(fd, addr, len);
}

ssize_t sendto(int fd, const void *buf, size_t len, int flags,
               const void *addr, unsigned alen) {
    sendto_fn real_fn = (sendto_fn)dlsym(RTLD_NEXT, "sendto");
    int port = dns_redirect_port();
    if (port && addr &&
        alen <= 128 && is_loopback_port((const unsigned char *)addr, alen, 53) &&
        is_udp_socket(fd)) {
        unsigned char copy[128];
        unsigned n = alen < sizeof(copy) ? alen : sizeof(copy);
        for (unsigned i = 0; i < n; i++)
            copy[i] = ((const unsigned char *)addr)[i];
        set_port(copy, port);
        return real_fn(fd, buf, len, flags, copy, n);
    }
    return real_fn(fd, buf, len, flags, addr, alen);
}

ssize_t sendmsg(int fd, const void *msg, int flags) {
    msg_fn real_fn = (msg_fn)dlsym(RTLD_NEXT, "sendmsg");
    int port = dns_redirect_port();
    const struct p3_msghdr *m = (const struct p3_msghdr *)msg;
    if (port && m && m->msg_name &&
        m->msg_namelen <= 128 &&
        is_loopback_port((const unsigned char *)m->msg_name,
                         m->msg_namelen, 53) &&
        is_udp_socket(fd)) {
        unsigned char copy[128];
        struct p3_msghdr mcopy = *m;
        unsigned n = m->msg_namelen < sizeof(copy) ? m->msg_namelen
                                                   : sizeof(copy);
        for (unsigned i = 0; i < n; i++)
            copy[i] = ((const unsigned char *)m->msg_name)[i];
        set_port(copy, port);
        mcopy.msg_name = copy;
        mcopy.msg_namelen = n;
        return real_fn(fd, &mcopy, flags);
    }
    return real_fn(fd, msg, flags);
}

ssize_t recvfrom(int fd, void *buf, size_t len, int flags, void *addr,
                 unsigned *alen) {
    recvfrom_fn real_fn = (recvfrom_fn)dlsym(RTLD_NEXT, "recvfrom");
    /* Save caller capacity before the kernel overwrites *alen with
     * the actual length: a buffer smaller than 8 bytes must never
     * be read or rewritten past its capacity. */
    unsigned capacity = alen ? *alen : 0;
    ssize_t rc = real_fn(fd, buf, len, flags, addr, alen);
    int port = dns_redirect_port();
    if (rc >= 0 && port && addr && alen && capacity >= 8 && *alen >= 8 &&
        is_udp_socket(fd) &&
        is_loopback_port((const unsigned char *)addr, *alen, port))
        set_port((unsigned char *)addr, 53);
    return rc;
}

ssize_t recvmsg(int fd, void *msg, int flags) {
    recvmsg_fn real_fn = (recvmsg_fn)dlsym(RTLD_NEXT, "recvmsg");
    struct p3_msghdr *m = (struct p3_msghdr *)msg;
    /* Same capacity rule as recvfrom: msg_namelen is overwritten
     * with the actual length, so keep the caller's capacity. */
    unsigned capacity = m ? m->msg_namelen : 0;
    ssize_t rc = real_fn(fd, msg, flags);
    int port = dns_redirect_port();
    if (rc >= 0 && port && m && m->msg_name && capacity >= 8 &&
        m->msg_namelen >= 8 && is_udp_socket(fd) &&
        is_loopback_port((const unsigned char *)m->msg_name,
                         m->msg_namelen, port))
        set_port((unsigned char *)m->msg_name, 53);
    return rc;
}
