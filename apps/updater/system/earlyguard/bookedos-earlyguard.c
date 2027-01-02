// SPDX-License-Identifier: AGPL-3.0-only
/*
 * BookedOS early boot guard: the boot guard's start count and undo, as a static binary that runs in init.rc's
 * `on early-init` right before `exec_start apexd-bootstrap` (docs/A17-QPR2-PROGRESS.md 8e, 2026-11-12).
 *
 * Why a binary: before apexd-bootstrap no program that loads through /system/bin/linker64 can start (it points into
 * /apex, which bootstrap mounts), so the shell guard cannot run there, and a failing bootstrap sent the device to the
 * bootloader uncounted (the first QPR2 try). This file is static (musl, static-pie, no loader, no libraries).
 *
 * It reads and writes exactly the files of the shell guard (apps/updater/system/bookedos-bootguard.sh), which keeps
 * every other step: arm, ok, fail, status, ack, data and the late watchdog.
 *
 *   bookedos-earlyguard check            count this start; on start LIMIT (3), or at once for a patch whose switch
 *                                        was cut short, put the old state back and restart; never blocks init long
 *   bookedos-earlyguard test-fail-bootstrap | test-hang-bootstrap   stand-ins for apexd-bootstrap in test images
 *   bookedos-earlyguard watch-bootstrap  (init service bookedos-earlywatch, started right after check) a pending
 *                                        update whose start never reaches the late watchdog (the shell guard's
 *                                        `watch`, started `on init`, checks in through HANDOFF) within 120 s is
 *                                        restarted, so a hang in apexd-bootstrap is a counted start too. Meanwhile
 *                                        it keeps the kernel log of the start in kmsg-start<N>.txt, so the next
 *                                        start can read why it failed (a separate service,
 *                                        not a child of init's exec, which init may kill).
 *
 * Built for the device by tools/gsi/build-earlyguard.sh; the same file builds on the Mac for the test suite
 * (BootGuardTest runs every `check` test through it), with these environment overrides:
 *   BOOTGUARD_DIR, BOOTGUARD_ROOT, BOOTGUARD_LIMIT   as the shell guard
 *   BOOTGUARD_REBOOT_FILE    create this file instead of restarting
 *   BOOTGUARD_NO_REMOUNT     do not remount / (patch undo)
 *   BOOTGUARD_MOUNTS         read this file instead of /proc/mounts
 *   BOOTGUARD_NO_KMSG        no kernel log capture
 *   BOOTGUARD_HANDOFF        the file the late watchdog creates (default /dev/.bookedos-late-watch; /dev is
 *                            a fresh tmpfs every start)
 *   BOOTGUARD_WAIT           seconds watch-bootstrap waits for it (default 120)
 *   BOOTGUARD_KMSG           read this instead of /dev/kmsg
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <poll.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#ifdef __linux__
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/sysmacros.h>
#include <sys/reboot.h>
#endif

#define STAGED ".bookedos-new"
#define KMSG_MAX (256 * 1024)          /* per start; only starts 1..LIMIT are kept: at most 768 KiB */
#define KMSG_SECONDS 180
#define KMSG_FREE_MIN (2 << 20)
#define KMSG_MAX_TRIAL (1024 * 1024)    /* one trial start, which runs longer (to late-fs): one file only */         /* never capture into a /metadata with less than this free */

static const char *DIR_, *ROOT;
static int LIMIT = 3;

static const char *env(const char *k, const char *dflt) {
    const char *v = getenv(k);
    return v && *v ? v : dflt;
}

static void path(char *out, size_t n, const char *a, const char *b) { snprintf(out, n, "%s/%s", a, b); }

static int exists(const char *p) { struct stat st; return stat(p, &st) == 0; }

static int is_dir(const char *p) { struct stat st; return stat(p, &st) == 0 && S_ISDIR(st.st_mode); }

static int is_number(const char *s) {
    if (!s || !*s) return 0;
    for (; *s; s++) if (*s < '0' || *s > '9') return 0;
    return 1;
}

/* the whole file, NUL-terminated (at most cap bytes); NULL when it cannot be read */
static char *slurp(const char *p, size_t cap, size_t *len) {
    int fd = open(p, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return NULL;
    char *buf = malloc(cap + 1);
    size_t have = 0;
    if (!buf) { close(fd); return NULL; }
    for (;;) {
        ssize_t r = read(fd, buf + have, cap - have);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) break;
        have += (size_t)r;
        if (have == cap) break;
    }
    close(fd);
    buf[have] = 0;
    if (len) *len = have;
    return buf;
}

static void trim(char *s) {
    size_t n = strlen(s);
    while (n && (s[n - 1] == '\n' || s[n - 1] == '\r' || s[n - 1] == ' ')) s[--n] = 0;
}

static void fsync_dir_of(const char *p) {
    char d[512];
    snprintf(d, sizeof d, "%s", p);
    char *slash = strrchr(d, '/');
    if (!slash) return;
    if (slash == d) slash[1] = 0; else *slash = 0;
    int fd = open(d, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd >= 0) { fsync(fd); close(fd); }
}

/* replace a file in one step: tmp, fsync, rename, fsync the folder (the shell's put, made durable) */
static int put(const char *p, const char *text) {
    char tmp[512];
    snprintf(tmp, sizeof tmp, "%s.tmp", p);
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return -1;
    size_t n = strlen(text);
    int ok = write(fd, text, n) == (ssize_t)n && write(fd, "\n", 1) == 1 && fsync(fd) == 0;
    close(fd);
    if (!ok || rename(tmp, p) != 0) { unlink(tmp); return -1; }
    fsync_dir_of(p);
    return 0;
}

static void uptime(char *out, size_t n) {
    char *u = slurp("/proc/uptime", 64, NULL);
    if (u) { char *sp = strchr(u, ' '); if (sp) *sp = 0; snprintf(out, n, "%s", u); free(u); return; }
#ifdef CLOCK_BOOTTIME
    struct timespec ts;
    if (clock_gettime(CLOCK_BOOTTIME, &ts) == 0) { snprintf(out, n, "%ld.%02ld", (long)ts.tv_sec, ts.tv_nsec / 10000000L); return; }
#endif
    snprintf(out, n, "?");
}

static void logf_(const char *fmt, ...) {
    if (!is_dir(DIR_)) return;
    char p[512], up[32], when[32], msg[1024];
    path(p, sizeof p, DIR_, "log");
    struct stat st;
    if (stat(p, &st) == 0 && st.st_size > 65536) truncate(p, 0);
    time_t t = time(NULL);
    struct tm tm;
    gmtime_r(&t, &tm);
    strftime(when, sizeof when, "%Y-%m-%d %H:%M:%S", &tm);
    uptime(up, sizeof up);
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof msg, fmt, ap);
    va_end(ap);
    int fd = open(p, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) return;
    char line[1200];
    int n = snprintf(line, sizeof line, "%s up=%s %s\n", when, up, msg);
    if (n > 0) write(fd, line, (size_t)(n < (int)sizeof line ? n : (int)sizeof line - 1));
    fsync(fd);
    close(fd);
}

/* the text after KEY= in FILE (the shell's value) */
static int value(const char *file, const char *key, char *out, size_t n) {
    char *t = slurp(file, 8192, NULL);
    if (!t) return -1;
    size_t kl = strlen(key);
    int found = -1;
    for (char *line = t, *next; line && *line; line = next) {
        next = strchr(line, '\n');
        if (next) *next++ = 0;
        if (strncmp(line, key, kl) == 0 && line[kl] == '=') {
            snprintf(out, n, "%s", line + kl + 1);
            trim(out);
            found = 0;
            break;
        }
    }
    free(t);
    return found;
}

/* True when a hard restart could lose data: /data is mounted, or any block device other than /metadata is mounted
 * read-write. At early-init only /metadata is (first stage); /system is read-only. Unreadable: assume unsafe. */
static int unsafe_mounts(void) {
    char *m = slurp(env("BOOTGUARD_MOUNTS", "/proc/mounts"), 1 << 20, NULL);
    if (!m) return 1;
    int bad = 0;
    for (char *line = m, *next; line && *line && !bad; line = next) {
        next = strchr(line, '\n');
        if (next) *next++ = 0;
        char dev[256], dir[256], type[64], opts[512];
        if (sscanf(line, "%255s %255s %63s %511s", dev, dir, type, opts) != 4) continue;
        if (!strcmp(dir, "/data")) bad = 1;
        else if (!strncmp(dev, "/dev/block/", 11) && !strncmp(opts, "rw", 2) && (opts[2] == 0 || opts[2] == ',') && strcmp(dir, "/metadata")) bad = 1;
    }
    free(m);
    return bad;
}

/* True when /data is mounted (a trial's log stops there: the diagnostic image ends its start before that). */
static int data_mounted(void) {
    char *m = slurp(env("BOOTGUARD_MOUNTS", "/proc/mounts"), 1 << 20, NULL);
    if (!m) return 0;
    int yes = strstr(m, " /data ") != NULL;
    free(m);
    return yes;
}

/* restart now. Only called with nothing but /metadata writable (unsafe_mounts() checked first) and everything
 * synced, so the syscall needs no shutdown sequence. If it returns, it is tried again; the marker "restart-needed"
 * (written before) makes the late watchdog restart through init if this start goes on anyway. */
static void restart(void) {
    const char *f = getenv("BOOTGUARD_REBOOT_FILE");
    if (f && *f) { int fd = open(f, O_WRONLY | O_CREAT | O_TRUNC, 0644); if (fd >= 0) close(fd); return; }
    for (int i = 0; i < 5; i++) {
        if (unsafe_mounts()) { logf_("not restarting: something besides /metadata is writable"); return; }
        sync();
#ifdef __linux__
        reboot(RB_AUTOBOOT);
#endif
        sleep(1);
    }
    logf_("the restart did not happen");
}

/* ------------------------------------------------------------------------------------------------ SHA-256 */

typedef struct { uint32_t s[8]; uint64_t len; uint8_t buf[64]; size_t n; } sha256_t;
static const uint32_t K[64] = {
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01,
    0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc,
    0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147,
    0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116, 0x1e376c08,
    0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
    0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2};
#define ROR(x, n) (((x) >> (n)) | ((x) << (32 - (n))))
static void sha_block(sha256_t *c, const uint8_t *p) {
    uint32_t w[64], a, b, d, e, f, g, h, cc;
    for (int i = 0; i < 16; i++) w[i] = (uint32_t)p[4 * i] << 24 | (uint32_t)p[4 * i + 1] << 16 | (uint32_t)p[4 * i + 2] << 8 | p[4 * i + 3];
    for (int i = 16; i < 64; i++) {
        uint32_t s0 = ROR(w[i - 15], 7) ^ ROR(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = ROR(w[i - 2], 17) ^ ROR(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    a = c->s[0]; b = c->s[1]; cc = c->s[2]; d = c->s[3]; e = c->s[4]; f = c->s[5]; g = c->s[6]; h = c->s[7];
    for (int i = 0; i < 64; i++) {
        uint32_t t1 = h + (ROR(e, 6) ^ ROR(e, 11) ^ ROR(e, 25)) + ((e & f) ^ (~e & g)) + K[i] + w[i];
        uint32_t t2 = (ROR(a, 2) ^ ROR(a, 13) ^ ROR(a, 22)) + ((a & b) ^ (a & cc) ^ (b & cc));
        h = g; g = f; f = e; e = d + t1; d = cc; cc = b; b = a; a = t1 + t2;
    }
    c->s[0] += a; c->s[1] += b; c->s[2] += cc; c->s[3] += d; c->s[4] += e; c->s[5] += f; c->s[6] += g; c->s[7] += h;
}
static void sha_init(sha256_t *c) {
    static const uint32_t iv[8] = {0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};
    memcpy(c->s, iv, sizeof iv); c->len = 0; c->n = 0;
}
static void sha_update(sha256_t *c, const uint8_t *p, size_t n) {
    c->len += n;
    while (n) {
        size_t take = 64 - c->n < n ? 64 - c->n : n;
        memcpy(c->buf + c->n, p, take); c->n += take; p += take; n -= take;
        if (c->n == 64) { sha_block(c, c->buf); c->n = 0; }
    }
}
static void sha_hex(sha256_t *c, char out[65]) {
    uint64_t bits = c->len * 8;
    uint8_t pad = 0x80, z = 0, l[8];
    sha_update(c, &pad, 1);
    while (c->n != 56) sha_update(c, &z, 1);
    for (int i = 0; i < 8; i++) l[i] = (uint8_t)(bits >> (56 - 8 * i));
    sha_update(c, l, 8);
    for (int i = 0; i < 8; i++) sprintf(out + 8 * i, "%08x", c->s[i]);
}

/* ------------------------------------------------------------------------------------------------ undo: system */

static int pread_all(int fd, uint8_t *b, size_t n, off_t at) {
    while (n) { ssize_t r = pread(fd, b, n, at); if (r < 0 && errno == EINTR) continue; if (r <= 0) return -1; b += r; n -= (size_t)r; at += r; }
    return 0;
}
static int pwrite_all(int fd, const uint8_t *b, size_t n, off_t at) {
    while (n) { ssize_t r = pwrite(fd, b, n, at); if (r < 0 && errno == EINTR) continue; if (r <= 0) return -1; b += r; n -= (size_t)r; at += r; }
    return 0;
}

/* the saved table back to both of its places, each read back (the shell's restore_table) */
static int restore_table(void) {
    char envf[512], binf[512], super[256], size_s[32], prim_s[32], back_s[32], want[80];
    path(envf, sizeof envf, DIR_, "rollback-lp.env");
    path(binf, sizeof binf, DIR_, "rollback-lp.bin");
    if (!exists(envf) || !exists(binf)) { logf_("no saved table to put back"); return -1; }
    want[0] = 0;
    if (value(envf, "SUPER", super, sizeof super) || value(envf, "SIZE", size_s, sizeof size_s) ||
        value(envf, "PRIMARY", prim_s, sizeof prim_s) || value(envf, "BACKUP", back_s, sizeof back_s) ||
        !is_number(size_s) || !is_number(prim_s) || !is_number(back_s) || !*super) {
        logf_("the saved table's description is damaged"); return -1;
    }
    value(envf, "SHA256", want, sizeof want);
    long long size = atoll(size_s), at[2] = {atoll(prim_s), atoll(back_s)};
    if (size <= 0 || size > (16 << 20) || size % 4096 || at[0] % 4096 || at[1] % 4096) { logf_("the saved table's offsets are not whole blocks"); return -1; }
    size_t have = 0;
    uint8_t *bin = (uint8_t *)slurp(binf, (size_t)size + 1, &have);
    if (!bin || have != (size_t)size) { free(bin); logf_("the saved table has the wrong size"); return -1; }
    if (*want) {
        sha256_t c; char hex[65];
        sha_init(&c); sha_update(&c, bin, have); sha_hex(&c, hex);
        if (strcmp(hex, want) != 0) { free(bin); logf_("the saved table does not match its checksum"); return -1; }
    }
    if (!exists(super)) { free(bin); logf_("super is not at %s", super); return -1; }
    int fd = open(super, O_RDWR | O_CLOEXEC);
    if (fd < 0) { free(bin); logf_("cannot open %s: %s", super, strerror(errno)); return -1; }
    off_t end = lseek(fd, 0, SEEK_END);
    if (end < 0 || at[0] + size > end || at[1] + size > end) { close(fd); free(bin); logf_("the saved table does not fit %s", super); return -1; }
    /* one copy at a time: written, flushed and read back before the other is touched, so a valid copy (the old
     * one or the restored one) is on the device at every moment */
    int rc = 0;
    uint8_t *back = malloc(have);
    for (int i = 0; i < 2 && !rc; i++) {
        if (pwrite_all(fd, bin, have, (off_t)at[i]) || fsync(fd)) { logf_("writing the table at %lld failed", at[i]); rc = -1; break; }
        if (!back || pread_all(fd, back, have, (off_t)at[i]) || memcmp(back, bin, have)) { logf_("the table at %lld did not read back", at[i]); rc = -1; }
    }
    free(back);
    free(bin);
    close(fd);
    return rc;
}

/* ------------------------------------------------------------------------------------------------ undo: patch */

static int plain_system_path(const char *p) { return strncmp(p, "/system/", 8) == 0 && !strstr(p, ".."); }

static int unlink_f(const char *p) { return unlink(p) == 0 || errno == ENOENT ? 0 : -1; }

#ifdef __linux__
#ifndef BLKROSET
#define BLKROSET _IO(0x12, 93)
#endif
/* init marks the block device of a read-only mount read-only as well, and then the kernel refuses to mount it writable
 * (2027-01-01: no small update could be undone here, and a start marked not well restarted for ever). Android's own mount
 * command takes that mark off first; so does this. Its own node: nothing has made one under a known name this early. */
static void unlock_root(void) {
    const char *node = "/dev/.bookedos-root";
    struct stat st;
    int off = 0, fd;
    if (stat("/", &st)) return;
    unlink(node);
    if (mknod(node, S_IFBLK | 0600, st.st_dev)) { logf_("no node for the system's device %u:%u: %s", major(st.st_dev), minor(st.st_dev), strerror(errno)); return; }
    fd = open(node, O_RDONLY | O_CLOEXEC);
    if (fd < 0 || ioctl(fd, BLKROSET, &off)) logf_("the system's device stays read-only: %s", strerror(errno));
    if (fd >= 0) close(fd);
    unlink(node);
}
#endif

static int remount(int rw) {
    if (getenv("BOOTGUARD_NO_REMOUNT")) return 0;
#ifdef __linux__
    if (rw) unlock_root();
    return mount(NULL, "/", NULL, MS_REMOUNT | (rw ? 0 : MS_RDONLY), NULL);
#else
    return -1;
#endif
}

static int pending_value(const char *key, char *out, size_t n) {
    char p[512];
    path(p, sizeof p, DIR_, "pending");
    return value(p, key, out, n);
}

/* True when the pending patch's journal says every file was switched (the shell's patch_switched). */
static int patch_switched(void) {
    char dir[256], j[768];
    if (pending_value("undo", dir, sizeof dir)) return 0;
    snprintf(j, sizeof j, "%s%s/journal", ROOT, dir);
    char *t = slurp(j, 1 << 20, NULL);
    if (!t) return 0;
    int done = 0;
    for (char *line = t, *next; line && *line; line = next) {
        next = strchr(line, '\n');
        if (next) *next++ = 0;
        trim(line);
        if (strcmp(line, "done") == 0) { done = 1; break; }
    }
    free(t);
    return done;
}

/* The patch's replaced files renamed back (the shell's restore_files): every step must succeed before the list is
 * dropped, otherwise everything stays for the next start (each step is safe to repeat). */
static int restore_files(void) {
    char dir[256], list[768];
    if (pending_value("undo", dir, sizeof dir) || strncmp(dir, "/system/", 8) != 0) { logf_("the patch's rollback folder is not under /system"); return -1; }
    if (strstr(dir, "..")) { logf_("the patch's rollback folder is not a plain path"); return -1; }
    snprintf(list, sizeof list, "%s%s/undo.list", ROOT, dir);
    char *t = slurp(list, 4 << 20, NULL);
    if (!t) { logf_("no undo list at %s", dir); return -1; }
    if (remount(1)) { free(t); logf_("could not make /system writable: %s", strerror(errno)); return -1; }
    int bad = 0;
    for (char *line = t, *next; line && *line; line = next) {
        next = strchr(line, '\n');
        if (next) *next++ = 0;
        char *op = strtok(line, " \t"), *a = op ? strtok(NULL, " \t") : NULL, *b = a ? strtok(NULL, "\n") : NULL;
        if (b) { while (*b == ' ' || *b == '\t') b++; trim(b); }
        if (!op || !a) continue;
        char pa[1024], pb[1024], ps[1100];
        if (!strcmp(op, "restore")) {
            if (!is_number(a) || !b || !plain_system_path(b)) continue;
            snprintf(pa, sizeof pa, "%s%s/%s", ROOT, dir, a);
            snprintf(pb, sizeof pb, "%s%s", ROOT, b);
            struct stat sa, sb;
            if (stat(pa, &sa) == 0) {
                if (stat(pb, &sb) == 0 && sa.st_dev == sb.st_dev && sa.st_ino == sb.st_ino) { if (unlink_f(pa)) bad = 1; }
                else if (rename(pa, pb) != 0) { bad = 1; logf_("could not put %s back", b); }
            }
            snprintf(ps, sizeof ps, "%s%s%s", ROOT, b, STAGED);
            if (unlink_f(ps)) bad = 1;
        } else if (!strcmp(op, "delete")) {
            if (!plain_system_path(a)) continue;
            snprintf(pa, sizeof pa, "%s%s", ROOT, a);
            snprintf(ps, sizeof ps, "%s%s%s", ROOT, a, STAGED);
            if (unlink_f(pa) || unlink_f(ps)) { bad = 1; logf_("could not remove %s", a); }
        } else if (!strcmp(op, "rmdir")) {
            if (!plain_system_path(a)) continue;
            snprintf(pa, sizeof pa, "%s%s", ROOT, a);
            rmdir(pa);
        }
    }
    free(t);
    if (bad) {
        sync();
        if (remount(0)) logf_("could not make /system read-only again");
        logf_("the patch is not fully undone yet: the next start tries again");
        return -1;
    }
    char p[800];
    snprintf(p, sizeof p, "%s%s/journal", ROOT, dir); unlink_f(p);
    unlink_f(list);
    snprintf(p, sizeof p, "%s.tmp", list); unlink_f(p);
    snprintf(p, sizeof p, "%s%s", ROOT, dir); rmdir(p);
    char *slash = strrchr(p, '/'); if (slash) { *slash = 0; rmdir(p); }
    sync();
    if (remount(0)) logf_("could not make /system read-only again");
    return 0;
}

/* ------------------------------------------------------------------------------------------------ check */

/* What the guard saw when it started (2026-11-12, QPR2 try 2 left no trace at all): uptime, its SELinux domain and
 * the mounts in its namespace, so the next failed start shows how far it got. */
static void breadcrumb(void) {
    char p[512], up[32], text[512];
    uptime(up, sizeof up);
    char *con = slurp("/proc/self/attr/current", 128, NULL);
    if (con) trim(con);
    snprintf(text, sizeof text, "up=%s pid=%d domain=%s", up, (int)getpid(), con ? con : "?");
    free(con);
    path(p, sizeof p, DIR_, "bc-guard-entry");
    put(p, text);
    char *m = slurp("/proc/self/mountinfo", 64 * 1024, NULL);
    if (m) { path(p, sizeof p, DIR_, "bc-guard-mountinfo.txt"); put(p, m); free(m); }
}

static int check(void) {
    char p[512], up[32];
    alarm(20);                     /* the counting part never holds init back for long (cancelled before an undo) */
    if (!is_dir(DIR_)) return 0;
    breadcrumb();
    path(p, sizeof p, DIR_, "restart-needed");
    unlink_f(p);                                        /* this is the start that marker asked for */
    path(p, sizeof p, DIR_, "capture");
    unlink_f(p);                                        /* a trial's capture marker is for its own start only */
    path(p, sizeof p, DIR_, "last-check");
    uptime(up, sizeof up);
    put(p, up);
    char pending[512];
    path(pending, sizeof pending, DIR_, "pending");
    if (!exists(pending)) return 0;
    /* keep every userspace line of this start in the kernel log: by default the kernel drops lines from a chatty
     * process (2026-11-12, J2: 54 of apexd's lines lost), and init itself may not change this setting */
    int dk = open(env("BOOTGUARD_DEVKMSG", "/proc/sys/kernel/printk_devkmsg"), O_WRONLY | O_TRUNC | O_CLOEXEC);
    if (dk >= 0) { if (write(dk, "on\n", 3) != 3) logf_("could not turn off the kernel log rate limit"); close(dk); }
    char kind[32] = "", build[32] = "", why[64] = "starts";
    pending_value("kind", kind, sizeof kind);
    pending_value("build", build, sizeof build);
    path(p, sizeof p, DIR_, "starts");
    char *s = slurp(p, 32, NULL);
    if (s) trim(s);
    int n = (s && is_number(s) ? atoi(s) : 0) + 1;
    free(s);
    char num[16];
    snprintf(num, sizeof num, "%d", n);
    /* the count must be on disk, or the next start reads the same old number and the undo never comes: a start that cannot be counted is undone now */
    int counted = put(p, num) == 0;
    if (counted) {
        char *again = slurp(p, 32, NULL);
        if (again) trim(again);
        counted = again && !strcmp(again, num);
        free(again);
    }
    sync();
    char super_[256] = "", envf[512];
    path(envf, sizeof envf, DIR_, "rollback-lp.env");
    if (value(envf, "SUPER", super_, sizeof super_) || !*super_) snprintf(super_, sizeof super_, "/dev/block/by-name/super");
    logf_("start %d on an unconfirmed %s update (build %s; super %s; early guard)", n, kind, build, exists(super_) ? "present" : "absent");
    path(p, sizeof p, DIR_, "failed");
    char *f = slurp(p, 64, NULL);
    if (f) {
        trim(f);
        int word = *f != 0;
        for (char *c = f; *c; c++) if (*c < 'a' || *c > 'z') word = 0;
        if (word) snprintf(why, sizeof why, "%s", f);
        free(f);
    }
    /* A trial (pending has trial=1, set for a diagnostic start): the previous table goes back on disk now, before
     * anything of the new system runs, and this start carries on on the mappings first-stage init already made, so
     * whatever happens next, the next start is the previous system. Nothing restarts here; the trial image ends its
     * own start (QPR2 diagnosis, 2026-11-12). */
    char trial[8] = "";
    pending_value("trial", trial, sizeof trial);
    /* a diagnostic image says so itself: /system/etc/bookedos/trial in the system being started */
    char mark[512];
    snprintf(mark, sizeof mark, "%s%s", ROOT, env("BOOTGUARD_TRIAL_MARK", "/system/etc/bookedos/trial"));
    if (exists(mark)) snprintf(trial, sizeof trial, "1");
    if (!strcmp(trial, "1") && !strcmp(kind, "system")) {
        if (unsafe_mounts()) { logf_("trial: something besides /metadata is writable: not touching the table"); return 0; }
        alarm(0);
        if (restore_table()) { logf_("trial: the previous table could NOT be put back"); return 0; }
        char rb[512], text[256];
        snprintf(text, sizeof text, "kind=%s\nbuild=%s\nstarts=%d\nreason=trial", kind, build, n);
        path(rb, sizeof rb, DIR_, "rolled-back");
        put(rb, text);
        path(p, sizeof p, DIR_, "capture");
        put(p, num);
        const char *done[] = {"pending", "starts", "failed", "rollback-lp.bin", "rollback-lp.env"};
        for (size_t i = 0; i < sizeof done / sizeof *done; i++) { path(p, sizeof p, DIR_, done[i]); unlink_f(p); }
        fsync_dir_of(pending);
        sync();
        logf_("trial start %d of build %s: the previous table is back on disk; this start goes on for diagnosis", n, build);
        return 0;
    }
    if (!strcmp(kind, "patch") && !patch_switched()) snprintf(why, sizeof why, "interrupted");
    else if (!counted) { snprintf(why, sizeof why, "uncounted"); logf_("start %d could not be recorded: undoing now", n); }
    else if (n < LIMIT) return 0;
    if (unsafe_mounts()) { logf_("not undoing now: something besides /metadata is writable (not at early-init?)"); return 0; }
    alarm(0);                      /* an undo is never cut short: a half-done undo must not let the start go on */
    int rc;
    if (!strcmp(kind, "system")) rc = restore_table();
    else if (!strcmp(kind, "patch")) rc = restore_files();
    else { logf_("unknown kind '%s'", kind); return 0; }
    if (rc) return 0;
    path(p, sizeof p, DIR_, "restart-needed");
    put(p, build);
    char rb[512], text[256];
    snprintf(text, sizeof text, "kind=%s\nbuild=%s\nstarts=%d\nreason=%s", kind, build, n, why);
    path(rb, sizeof rb, DIR_, "rolled-back");
    put(rb, text);
    const char *gone[] = {"pending", "starts", "failed", "rollback-lp.bin", "rollback-lp.env"};
    for (size_t i = 0; i < sizeof gone / sizeof *gone; i++) { path(p, sizeof p, DIR_, gone[i]); unlink_f(p); }
    fsync_dir_of(pending);
    sync();
    logf_("build %s is undone (%s, start %d): the previous %s state is back, restarting", build, why, n, kind);
    restart();
    return 0;
}

static volatile sig_atomic_t stopping;
static void on_term(int sig) { (void)sig; stopping = 1; }

/* Copies every kernel log record available now to out, in large writes (one record per read() from /dev/kmsg).
 * Returns -1 when the capture is over (cap reached, write failed, end of input). */
static char kbuf[64 * 1024];
static size_t kmsg_cap = KMSG_MAX;
static int drain(int in, int out, size_t *total) {
    size_t used = 0;
    int over = 0;
    for (;;) {
        ssize_t r = read(in, kbuf + used, sizeof kbuf - used);
        if (r < 0 && (errno == EPIPE || errno == EINTR)) continue;   /* EPIPE: records overwritten, go on */
        if (r < 0 && errno == EAGAIN) break;
        if (r <= 0 || *total + used + (size_t)r > kmsg_cap) { over = 1; break; }
        used += (size_t)r;
        if (sizeof kbuf - used < 8192) {
            if (write(out, kbuf, used) != (ssize_t)used) return -1;
            *total += used; used = 0;
        }
    }
    if (used) { if (write(out, kbuf, used) != (ssize_t)used) return -1; *total += used; }
    return over ? -1 : 0;
}

/* A pending update whose start never reaches the late watchdog: restart it, so a hang in apexd-bootstrap is a
 * counted start. While it waits it copies the kernel log of the start to kmsg-start<N>.txt (N = this start). */
static int watch_bootstrap(void) {
    char pending[512], p[512];
    path(pending, sizeof pending, DIR_, "pending");
    path(p, sizeof p, DIR_, "capture");
    int trial = !exists(pending) && exists(p);          /* a trial start: keep its log, never restart */
    if (!exists(pending) && !trial) return 0;
    if (trial) kmsg_cap = KMSG_MAX_TRIAL;
    const char *handoff = env("BOOTGUARD_HANDOFF", "/dev/.bookedos-late-watch");
    int wait = atoi(env("BOOTGUARD_WAIT", "120"));
    if (wait < 1) wait = 120;
    int fast = getenv("BOOTGUARD_REBOOT_FILE") != NULL;     /* tests: no real waiting */

    int start = 0, in = -1, out = -1;
    size_t total = 0;
    path(p, sizeof p, DIR_, trial ? "capture" : "starts");
    char *s = slurp(p, 32, NULL);
    if (s) { trim(s); if (is_number(s)) start = atoi(s); free(s); }
    struct statvfs vf;
    /* also start 0: a check that could not count must not leave the start without its log */
    if (!getenv("BOOTGUARD_NO_KMSG") && start >= 0 && start <= LIMIT && statvfs(DIR_, &vf) == 0 &&
        (unsigned long long)vf.f_bavail * vf.f_frsize >= KMSG_FREE_MIN) {
        char name[32];
        if (trial) snprintf(name, sizeof name, "kmsg-trial.txt");
        else snprintf(name, sizeof name, "kmsg-start%d.txt", start);
        path(p, sizeof p, DIR_, name);
        in = open(env("BOOTGUARD_KMSG", "/dev/kmsg"), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        out = in >= 0 ? open(p, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600) : -1;
        if (out < 0 && in >= 0) { close(in); in = -1; }
    }

    /* init stops this service when the start ends (a failed bootstrap restarts at once): finish the copy first, so
     * the records of the failure itself are kept (2026-11-12, 17.0.13: without this the copy stopped at 3.3 s) */
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_term;
    sigaction(SIGTERM, &sa, NULL);
    struct timespec t0;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    int handed = 0;
    for (;;) {
        /* the kernel log: whatever is there now, never blocking */
        if (in >= 0 && drain(in, out, &total) < 0) { fsync(out); close(out); close(in); in = out = -1; }
        if (out >= 0) fdatasync(out);
        struct timespec t1;
        clock_gettime(CLOCK_MONOTONIC, &t1);
        long elapsed = (long)(t1.tv_sec - t0.tv_sec);    /* not the wall clock, which can jump */
        if (!handed && exists(handoff)) handed = 1;
        if (stopping) {
            /* init asked this to stop: keep the records that still come (the failure, the restart) for one more
             * second, then go; init's own SIGKILL comes later */
            for (int i = 0; i < 20 && in >= 0; i++) {
                struct pollfd pf = {in, POLLIN, 0};
                poll(&pf, 1, 50);
                if (drain(in, out, &total) < 0) break;
            }
            break;
        }
        if (trial) {
            /* a trial keeps its log until init stops it (the diagnostic image ends its start), /data appears, or 3 min */
            if (in < 0 || elapsed >= KMSG_SECONDS || data_mounted()) break;
            if (in >= 0) { struct pollfd pf = {in, POLLIN, 0}; poll(&pf, 1, fast ? 0 : 1000); }
            if (fast) break;
            continue;
        }
        if (!exists(pending)) break;
        if (handed && (in < 0 || unsafe_mounts() || elapsed >= KMSG_SECONDS)) break;
        if (!handed && (fast || elapsed >= wait)) {
            if (unsafe_mounts()) { logf_("the late watchdog never started, but something besides /metadata is writable: not restarting"); break; }
            if (out >= 0) { fsync(out); close(out); close(in); in = out = -1; }
            logf_("start %d never reached the late watchdog within %d s (apexd-bootstrap hung?): restarting", start, wait);
            path(p, sizeof p, DIR_, "restart-needed");
            put(p, "watch-bootstrap");
            restart();
            return 0;
        }
        if (in >= 0) { struct pollfd pf = {in, POLLIN, 0}; poll(&pf, 1, fast ? 0 : 1000); }
        else if (!fast) sleep(1);
        if (fast && handed) break;
    }
    if (out >= 0) { fsync(out); close(out); }
    if (in >= 0) close(in);
    return 0;
}

int main(int argc, char **argv) {
    DIR_ = env("BOOTGUARD_DIR", "/metadata/bookedos");
    ROOT = env("BOOTGUARD_ROOT", "");
    const char *l = getenv("BOOTGUARD_LIMIT");
    if (l && is_number(l) && atoi(l) > 0) LIMIT = atoi(l);
    if (argc >= 2 && !strcmp(argv[1], "check")) return check();
    if (argc >= 2 && !strcmp(argv[1], "watch-bootstrap")) return watch_bootstrap();
    /* stand-ins for apexd-bootstrap in test images only (tools/gsi/m8_guard_image.py): a bootstrap that fails, one
     * that hangs; both run before /apex exists because this binary is static */
    if (argc >= 2 && !strcmp(argv[1], "test-fail-bootstrap")) return 1;
    if (argc >= 2 && !strcmp(argv[1], "test-hang-bootstrap")) { for (;;) pause(); }
    fprintf(stderr, "usage: %s check | watch-bootstrap\n", argv[0]);
    return 2;
}
