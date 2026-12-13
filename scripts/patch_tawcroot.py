"""Nestbox patch for tawcroot (Wayondroid a45f80b): hide dead entries from a process's own fd listing.

On HyperOS 3 (Redmi Note 14 Pro+) every guest process lists an fd 4 in /proc/self/fd that
neither fstat nor readlink can reach. Zygote's FileDescriptorTable aborts on it
("JNI FatalError called: (system_server) Unable to stat 4"), so system_server never starts.
An fd listing should only name fds the caller can use, so entries of the caller's own fd
directory that fstat rejects are dropped, the same way tawcroot already hides its reserved fds.
"""
import os
import sys

path = sys.argv[1]
s = open(path, encoding="utf-8").read()

if "nb_drop_dead_fds" not in s:
    helpers = r'''
/* Nestbox: entries of the caller's OWN fd directory that fstat cannot
 * reach are dropped from the listing. HyperOS 3 shows every guest a
 * phantom fd 4 that fstat and readlink both reject; zygote's fd table
 * check aborts on it ("Unable to stat 4") before system_server forks.
 * Only own-process listings are touched: another process's fd numbers
 * mean nothing to our fstat. */
static int nb_is_own_fd_dir(const char *link, long n)
{
	if (n == 13 && tawc_starts_with(link, "/proc/self/fd")) return 1;
	if (n < 10 || !tawc_starts_with(link, "/proc/")) return 0;
	long pid = 0;
	long i = 6;
	while (i < n && link[i] >= '0' && link[i] <= '9') {
		pid = pid * 10 + (link[i] - '0');
		i++;
	}
	if (i == 6 || i + 3 != n) return 0;
	if (link[i] != '/' || link[i + 1] != 'f' || link[i + 2] != 'd') return 0;
	return pid == TAWC_RAW(TAWC_SYS_getpid, 0, 0, 0, 0, 0, 0);
}

static long nb_drop_dead_fds(void *buf, long n)
{
	unsigned char *p = (unsigned char *)buf;
	long out = 0, in = 0;
	while (in < n) {
		unsigned short reclen;
		__builtin_memcpy(&reclen, p + in + 16, 2);
		if (reclen < 20 || in + (long)reclen > n)
			return out == in ? n : out;
		int has_nul = 0;
		for (long k = 19; k < (long)reclen; k++) {
			if (p[in + k] == 0) { has_nul = 1; break; }
		}
		if (!has_nul) return out == in ? n : out;
		int keep = 1;
		int fd;
		if (tawcroot_dirent_filter_dname_to_fd((const char *)(p + in + 19), &fd)) {
			struct stat st;
			if (TAWC_RAW(TAWC_SYS_fstat, fd, (long)&st, 0, 0, 0, 0) < 0)
				keep = 0;
		}
		if (keep) {
			if (out != in) __builtin_memmove(p + out, p + in, reclen);
			out += reclen;
		}
		in += reclen;
	}
	return out;
}
'''

    old_loop = '''	for (;;) {
		long compacted = tawcroot_dirent_filter_compact(
			buf, n, tawcroot_reserved_fds,
			tawcroot_n_reserved_fds);
		if (compacted > 0) return compacted;'''
    new_loop = '''	int nb_own = nb_is_own_fd_dir(proc_link, ln);
	for (;;) {
		long compacted = tawcroot_dirent_filter_compact(
			buf, n, tawcroot_reserved_fds,
			tawcroot_n_reserved_fds);
		if (nb_own && compacted > 0) compacted = nb_drop_dead_fds(buf, compacted);
		if (compacted > 0) return compacted;'''
    if old_loop not in s:
        raise SystemExit("getdents loop not found")
    s = s.replace(old_loop, new_loop)

    idx = s.index(new_loop)
    func_start = s.rfind("\nstatic long ", 0, idx)
    if func_start < 0:
        raise SystemExit("handler start not found")
    s = s[:func_start] + "\n" + helpers + s[func_start:]
    open(path, "w", encoding="utf-8").write(s)
    print("patched", path)

tawc_root = os.path.dirname(os.path.dirname(os.path.abspath(path)))


def replace_once(rel_path, old, new, sentinel):
    p = os.path.join(tawc_root, rel_path)
    text = open(p, encoding="utf-8").read()
    if sentinel in text:
        return
    if old not in text:
        raise SystemExit(f"{sentinel}: target not found in {rel_path}")
    open(p, "w", encoding="utf-8").write(text.replace(old, new, 1))
    print("patched", p)


replace_once(
    "include/binder.h",
    "#include <stddef.h>\n#include <ucontext.h>\n\nlong tawcroot_binder_open(int dirfd, const char *path, int flags);\nlong tawcroot_binder_ioctl(int fd, unsigned int cmd, long arg, ucontext_t *uc);",
    "#include <stddef.h>\n#include <stdint.h>\n#include <ucontext.h>\n\nlong tawcroot_binder_open(int dirfd, const char *path, int flags);\nlong tawcroot_binder_ioctl(int fd, unsigned int cmd, long arg, ucontext_t *uc);\nlong tawcroot_binder_ioctl_fast(int fd, unsigned int cmd, long arg, int has_mask, uint64_t guest_mask);",
    "tawcroot_binder_ioctl_fast",
)

replace_once(
    "src/binder.c",
    "static long round_trip(struct thread_slot *t, int nsend, int *nfds, ucontext_t *uc)\n{\n\tint *fds = (int *)(t->stage + SCRATCH_FDS);\n\tstruct bw_msg m = { .magic = BW_MAGIC, .type = BW_GO, .nfds = (uint32_t)nsend };\n\tlong rv = send_msg(t->sock, &m, (const int *)(t->stage + SCRATCH_FDS), nsend);\n\tif (rv) return rv;\n\tint cancelled = 0;\n\tfor (;;) {\n\t\tstruct k_pollfd pf[2] = { { t->sock, POLLIN_, 0 }, { -1, POLLIN_, 0 } };\n\t\tif (uc && !cancelled) {\n\t\t\tuint64_t mask = ~*(uint64_t *)&uc->uc_sigmask;",
    "static long round_trip_mask(struct thread_slot *t, int nsend, int *nfds, int has_mask, uint64_t guest_mask)\n{\n\tint *fds = (int *)(t->stage + SCRATCH_FDS);\n\tstruct bw_msg m = { .magic = BW_MAGIC, .type = BW_GO, .nfds = (uint32_t)nsend };\n\tlong rv = send_msg(t->sock, &m, (const int *)(t->stage + SCRATCH_FDS), nsend);\n\tif (rv) return rv;\n\tint cancelled = 0;\n\tfor (;;) {\n\t\tstruct k_pollfd pf[2] = { { t->sock, POLLIN_, 0 }, { -1, POLLIN_, 0 } };\n\t\tif (has_mask && !cancelled) {\n\t\t\tuint64_t mask = ~guest_mask;",
    "round_trip_mask(",
)

replace_once(
    "src/binder.c",
    "static long write_read(struct binder_slot *s, struct thread_slot *t, long arg, ucontext_t *uc)",
    "static long write_read_mask(struct binder_slot *s, struct thread_slot *t, long arg, int has_mask, uint64_t guest_mask)",
    "write_read_mask(",
)

replace_once(
    "src/binder.c",
    "\tlong rv = round_trip(t, nsend, &nfds, uc);",
    "\tlong rv = round_trip_mask(t, nsend, &nfds, has_mask, guest_mask);",
    "round_trip_mask(t, nsend",
)

replace_once(
    "src/binder.c",
    "\tlong rv = round_trip(t, 0, &nfds, 0);",
    "\tlong rv = round_trip_mask(t, 0, &nfds, 0, 0);",
    "round_trip_mask(t, 0",
)

replace_once(
    "src/binder.c",
    "long tawcroot_binder_ioctl(int fd, unsigned int cmd, long arg, ucontext_t *uc)\n{\n\tif (_IOC_TYPE(cmd) != 'b') return TAWC_ENOSYS;\n\tstruct binder_slot *s = find_binder(fd);\n\tif (!s) return TAWC_ENOSYS;\n\t/* A forked child shares the fd but not the binder process. */\n\tif (s->owner != self_pid()) return TAWC_EINVAL;\n\tif (cmd == BINDER_VERSION) {\n\t\tstruct binder_version v = { BINDER_CURRENT_PROTOCOL_VERSION };\n\t\treturn tawc_copy_to_guest((void *)arg, &v, sizeof v) ? TAWC_EFAULT : 0;\n\t}\n\tif (cmd == BINDER_THREAD_EXIT) {\n\t\tdrop_thread(s);\n\t\treturn 0;\n\t}\n\tstruct thread_slot *t = get_thread(s);\n\tif (!t) return TAWC_ENOMEM;\n\tif (cmd == BINDER_WRITE_READ) return write_read(s, t, arg, uc);\n\treturn plain_ioctl(s, t, cmd, arg);\n}",
    "long tawcroot_binder_ioctl_fast(int fd, unsigned int cmd, long arg, int has_mask, uint64_t guest_mask)\n{\n\tif (_IOC_TYPE(cmd) != 'b') return TAWC_ENOSYS;\n\tstruct binder_slot *s = find_binder(fd);\n\tif (!s) return TAWC_ENOSYS;\n\t/* A forked child shares the fd but not the binder process. */\n\tif (s->owner != self_pid()) return TAWC_EINVAL;\n\tif (cmd == BINDER_VERSION) {\n\t\tstruct binder_version v = { BINDER_CURRENT_PROTOCOL_VERSION };\n\t\treturn tawc_copy_to_guest((void *)arg, &v, sizeof v) ? TAWC_EFAULT : 0;\n\t}\n\tif (cmd == BINDER_THREAD_EXIT) {\n\t\tdrop_thread(s);\n\t\treturn 0;\n\t}\n\tstruct thread_slot *t = get_thread(s);\n\tif (!t) return TAWC_ENOMEM;\n\tif (cmd == BINDER_WRITE_READ) return write_read_mask(s, t, arg, has_mask, guest_mask);\n\treturn plain_ioctl(s, t, cmd, arg);\n}\n\nlong tawcroot_binder_ioctl(int fd, unsigned int cmd, long arg, ucontext_t *uc)\n{\n\treturn tawcroot_binder_ioctl_fast(fd, cmd, arg, uc != 0, uc ? *(const uint64_t *)&uc->uc_sigmask : 0);\n}",
    "tawcroot_binder_ioctl_fast(",
)

replace_once(
    "src/fastpath.c",
    "#include \"arch.h\"\n#include \"chroot.h\"\n#include \"fastpath.h\"",
    "#include \"arch.h\"\n#include \"binder.h\"\n#include \"blocking.h\"\n#include \"chroot.h\"\n#include \"errno_neg.h\"\n#include \"fastpath.h\"\n#include \"fdtab.h\"",
    "\"binder.h\"",
)

replace_once(
    "src/fastpath.c",
    "#define FP_MIN_TRAPS   64",
    "#define FP_MIN_TRAPS   8",
    "#define FP_MIN_TRAPS   8",
)

replace_once(
    "src/fastpath.c",
    "\tcase TAWC_SYS_readlinkat: case TAWC_SYS_faccessat:\n\tcase TAWC_SYS_faccessat2: case TAWC_SYS_getdents64:\n\tcase TAWC_SYS_getcwd:\n\t\treturn 1;",
    "\tcase TAWC_SYS_readlinkat: case TAWC_SYS_faccessat:\n\tcase TAWC_SYS_faccessat2: case TAWC_SYS_getdents64:\n\tcase TAWC_SYS_getcwd:\n\tcase TAWC_SYS_ioctl:\n\tcase TAWC_SYS_sendto: case TAWC_SYS_sendmsg:\n\t\treturn 1;",
    "TAWC_SYS_sendmsg",
)

replace_once(
    "src/fastpath.c",
    "\tlong rv;\n\tfor (;;) {\n\t\trv = tawcroot_fs_sync();\n\t\tif (!rv) {\n\t\t\tif (nr == TAWC_SYS_ioctl && a >= TAWCROOT_RESERVED_FD_BASE) {\n#if TAWCROOT_FASTPATH == 1\n\t\t\t\trv = tawcroot_binder_ioctl_fast((int)a, (unsigned int)b, c, mask, mask ? old : 0);\n#else\n\t\t\t\trv = tawcroot_binder_ioctl_fast((int)a, (unsigned int)b, c, 0, 0);\n#endif\n\t\t\t\tif (rv == TAWC_ENOSYS) rv = tawcroot_dispatch_call(&args, NULL);\n\t\t\t} else {\n\t\t\t\trv = tawcroot_dispatch_call(&args, NULL);\n\t\t\t}\n\t\t}\n\t\tif (rv != TAWC_ERESTARTSYS) break;\n#if TAWCROOT_FASTPATH == 1\n\t\tif (!mask) break;\n\t\tTAWC_RAW(TAWC_SYS_rt_sigprocmask, SIG_SETMASK, (long)&old, 0, 8, 0, 0);\n\t\tTAWC_RAW(TAWC_SYS_rt_sigprocmask, SIG_SETMASK, (long)&all, (long)&old, 8, 0, 0);\n#else\n\t\tbreak;\n#endif\n\t}",
    "\tlong rv;\n\tfor (;;) {\n\t\trv = tawcroot_fs_sync();\n\t\tif (!rv) {\n\t\t\tif (nr == TAWC_SYS_ioctl && a >= TAWCROOT_RESERVED_FD_BASE) {\n#if TAWCROOT_FASTPATH == 1\n\t\t\t\trv = tawcroot_binder_ioctl_fast((int)a, (unsigned int)b, c, mask, mask ? old : 0);\n#else\n\t\t\t\trv = tawcroot_binder_ioctl_fast((int)a, (unsigned int)b, c, 0, 0);\n#endif\n\t\t\t\tif (rv == TAWC_ENOSYS) rv = tawcroot_dispatch_call(&args, NULL);\n\t\t\t} else {\n\t\t\t\trv = tawcroot_dispatch_call(&args, NULL);\n\t\t\t}\n\t\t}\n\t\tif (rv != TAWC_ERESTARTSYS) break;\n#if TAWCROOT_FASTPATH == 1\n\t\tif (!mask) break;\n\t\tTAWC_RAW(TAWC_SYS_rt_sigprocmask, SIG_SETMASK, (long)&old, 0, 8, 0, 0);\n\t\tTAWC_RAW(TAWC_SYS_rt_sigprocmask, SIG_SETMASK, (long)&all, (long)&old, 8, 0, 0);\n#else\n\t\tbreak;\n#endif\n\t}",
    "tawcroot_binder_ioctl_fast",
)

replace_once(
    "src/fastpath.c",
    "long tawcroot_fast_entry(long a, long b, long c, long d, long e, long f,\n\t\t\t long nr)\n{",
    "static inline long nb_fast_direct(long a, long b, long c, long d, long e, long f, long nr, long *out)\n{\n\tif (a >= TAWCROOT_RESERVED_FD_BASE) return 0;\n\tif (nr == TAWC_SYS_sendmsg && b != 0) {\n\t\tstruct {\n\t\t\tuint64_t msg_name;\n\t\t\tuint32_t msg_namelen, _pad;\n\t\t\tuint64_t msg_iov, msg_iovlen, msg_control, msg_controllen;\n\t\t\tint32_t msg_flags;\n\t\t\tuint32_t _pad2;\n\t\t} mh;\n\t\tif (tawc_copy_from_guest(&mh, sizeof mh, (const void *)(uintptr_t)b) == 0 &&\n\t\t    (mh.msg_name == 0 || mh.msg_namelen == 0) && mh.msg_controllen < 28) {\n\t\t\t*out = TAWC_RAW(TAWC_SYS_sendmsg, a, b, c, 0, 0, 0);\n\t\t\treturn 1;\n\t\t}\n\t} else if (nr == TAWC_SYS_sendto && (e == 0 || f <= 0)) {\n\t\t*out = TAWC_RAW(TAWC_SYS_sendto, a, b, c, d, 0, 0);\n\t\treturn 1;\n\t} else if (nr == TAWC_SYS_ioctl) {\n\t\tuint32_t tp = ((uint32_t)b >> 8) & 0xffu;\n\t\tif (tp != 0x89u && tp != 'E' && tp != 'T') {\n\t\t\t*out = TAWC_RAW(TAWC_SYS_ioctl, a, b, c, d, e, f);\n\t\t\treturn 1;\n\t\t}\n\t}\n\treturn 0;\n}\n\nlong tawcroot_fast_entry(long a, long b, long c, long d, long e, long f,\n\t\t\t long nr)\n{\n\tlong nb_rv;\n\tif (nb_fast_direct(a, b, c, d, e, f, nr, &nb_rv)) return nb_rv;",
    "nb_fast_direct",
)
