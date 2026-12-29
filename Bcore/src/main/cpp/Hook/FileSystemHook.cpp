#include "FileSystemHook.h"

#include "Dobby/dobby.h"
#include "IO.h"
#include "Log.h"
#include "xdl.h"

#include <cctype>
#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <linux/memfd.h>
#include <string>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <utility>
#include <vector>

using OpenFunction = int (*)(const char *pathname, int flags, ...);
using OpenAtFunction = int (*)(int dirfd, const char *pathname, int flags, ...);
using FopenFunction = FILE *(*)(const char *pathname, const char *mode);

static OpenFunction orig_open = nullptr;
static OpenFunction orig_open64 = nullptr;
static OpenAtFunction orig_openat = nullptr;
static OpenAtFunction orig_openat64 = nullptr;
static FopenFunction orig_fopen = nullptr;
static FopenFunction orig_fopen64 = nullptr;

static bool isBlockedPath(const char *pathname) {
    return pathname != nullptr && (
            strstr(pathname, "resource-cache") != nullptr ||
            strstr(pathname, "@idmap") != nullptr ||
            strstr(pathname, ".frro") != nullptr ||
            strstr(pathname, "systemui") != nullptr ||
            strstr(pathname, "data@resource-cache@") != nullptr);
}

static bool isNativeSavePath(const char *pathname) {
    return pathname != nullptr && (
            strstr(pathname, "CCGameManager") != nullptr ||
            strstr(pathname, "CCLocalLevels") != nullptr);
}

static bool requiresMode(int flags) {
    if ((flags & O_CREAT) != 0) {
        return true;
    }
#ifdef O_TMPFILE
    return (flags & O_TMPFILE) == O_TMPFILE;
#else
    return false;
#endif
}

static int callOriginalOpen(OpenFunction original, const char *pathname, int flags,
                            va_list args) {
    if (original == nullptr) {
        errno = ENOSYS;
        return -1;
    }
    if (requiresMode(flags)) {
        const mode_t mode = va_arg(args, mode_t);
        return original(pathname, flags, mode);
    }
    return original(pathname, flags);
}

static int callOriginalOpenAt(OpenAtFunction original, int dirfd, const char *pathname,
                              int flags, va_list args) {
    if (original == nullptr) {
        errno = ENOSYS;
        return -1;
    }
    if (requiresMode(flags)) {
        const mode_t mode = va_arg(args, mode_t);
        return original(dirfd, pathname, flags, mode);
    }
    return original(dirfd, pathname, flags);
}

// ---------------------------------------------------------------------------------------------
// /proc re-entrancy guard
//
// Apps that ship their own inline-hook engine (e.g. bKash's "netvm") also hook libc open/openat.
// When our redirect calls the libc original, that app's hook is re-entered and can deadlock
// during the app's own bootstrap -- observed as an ANR with the main thread stuck reading
// /proc/self/maps on relaunch. For /proc paths we therefore issue the openat(2) syscall directly,
// which no libc-level hook can intercept, and wrap the fd with fdopen for the FILE* variants.
// /proc files are plain sequential reads, so this matches open/fopen behaviour for them.
// ---------------------------------------------------------------------------------------------

static bool isProcPath(const char *pathname) {
    return pathname != nullptr && strncmp(pathname, "/proc/", 6) == 0;
}

static int rawOpenAt(int dirfd, const char *pathname, int flags, mode_t mode) {
    return static_cast<int>(syscall(__NR_openat, dirfd, pathname, flags, mode));
}

static int callRawOpen(int dirfd, const char *pathname, int flags, va_list args) {
    mode_t mode = 0;
    if (requiresMode(flags)) {
        mode = va_arg(args, mode_t);
    }
    return rawOpenAt(dirfd, pathname, flags, mode);
}

static int openFlagsFromMode(const char *mode) {
    if (mode == nullptr) {
        return O_RDONLY;
    }
    int flags;
    switch (mode[0]) {
        case 'w': flags = O_WRONLY | O_CREAT | O_TRUNC; break;
        case 'a': flags = O_WRONLY | O_CREAT | O_APPEND; break;
        case 'r':
        default:  flags = O_RDONLY; break;
    }
    for (const char *c = mode + 1; *c != '\0'; ++c) {
        if (*c == '+') {
            flags = (flags & ~O_ACCMODE) | O_RDWR;
        } else if (*c == 'e') {
            flags |= O_CLOEXEC;
        }
    }
    return flags;
}

static FILE *fopenViaRawSyscall(const char *pathname, const char *mode) {
    const int fd = rawOpenAt(AT_FDCWD, pathname, openFlagsFromMode(mode), 0666);
    if (fd < 0) {
        return nullptr;  // errno set by the syscall wrapper
    }
    FILE *file = fdopen(fd, mode);
    if (file == nullptr) {
        const int savedErrno = errno;
        close(fd);
        errno = savedErrno;
    }
    return file;
}

// ---------------------------------------------------------------------------------------------
// /proc/<pid>/maps virtualization
//
// A faithful sandbox presents a consistent virtualized view of a process's memory map. We rebuild
// the maps/smaps text so that (1) virtualized guest data paths are rewritten back to the paths the
// guest expects, and (2) the host virtualizer's own entries (its engine library, and anything
// still naming the host package -- its APK, framework dex and data) are blanked, leaving the
// region but dropping the give-away name. The region count and every address/perms/offset/dev/
// inode column are preserved untouched, so the runtime's own maps parsing is unaffected. All I/O
// here uses raw syscalls, so an app that has itself hooked libc open/read is never re-entered.
// ---------------------------------------------------------------------------------------------

static std::string g_host_package;

static bool isVirtualizedMapsPath(const char *pathname) {
    if (pathname == nullptr || strncmp(pathname, "/proc/", 6) != 0) {
        return false;
    }
    const size_t len = strlen(pathname);
    if (len >= 5 && strcmp(pathname + len - 5, "/maps") == 0) {
        return true;
    }
    return len >= 6 && strcmp(pathname + len - 6, "/smaps") == 0;
}

static bool isMapsHeaderLine(const std::string &line) {
    // A region line is "<hex>-<hex> perms ..."; detail lines (smaps "Size:" etc.) are left alone.
    if (line.empty() || isxdigit(static_cast<unsigned char>(line[0])) == 0) {
        return false;
    }
    const size_t dash = line.find('-');
    const size_t space = line.find(' ');
    return dash != std::string::npos && space != std::string::npos && dash < space;
}

static std::string transformMapsPathname(const std::string &rawPathname) {
    static const std::string kDeleted = " (deleted)";
    std::string suffix;
    std::string path = rawPathname;
    if (path.size() >= kDeleted.size() &&
        path.compare(path.size() - kDeleted.size(), kDeleted.size(), kDeleted) == 0) {
        suffix = kDeleted;
        path.resize(path.size() - kDeleted.size());
    }
    if (!path.empty() && path[0] == '/') {
        path = IO::toGuestPath(path);
    }
    // The engine library and anything still naming the host package must not be visible to a guest.
    if (path.find("libblackbox.so") != std::string::npos) {
        return "";
    }
    if (!g_host_package.empty() && path.find(g_host_package) != std::string::npos) {
        return "";
    }
    return path + suffix;
}

static std::string transformMapsLine(const std::string &line) {
    if (!isMapsHeaderLine(line)) {
        return line;
    }
    size_t i = 0, fields = 0;
    const size_t n = line.size();
    while (i < n && fields < 5) {
        while (i < n && line[i] == ' ') i++;
        while (i < n && line[i] != ' ') i++;
        fields++;
    }
    size_t pathStart = i;
    while (pathStart < n && line[pathStart] == ' ') pathStart++;
    if (pathStart >= n) {
        return line;  // an anonymous region, nothing to rewrite
    }
    const std::string newPath = transformMapsPathname(line.substr(pathStart));
    if (newPath.empty()) {
        std::string prefix = line.substr(0, pathStart);
        while (!prefix.empty() && prefix.back() == ' ') prefix.pop_back();
        return prefix;
    }
    return line.substr(0, pathStart) + newPath;
}

static std::string buildVirtualizedMaps(int realFd) {
    std::string raw;
    char buf[65536];
    ssize_t r;
    while ((r = static_cast<ssize_t>(syscall(__NR_read, realFd, buf, sizeof(buf)))) > 0) {
        raw.append(buf, static_cast<size_t>(r));
    }
    std::string out;
    out.reserve(raw.size() + 64);
    size_t start = 0;
    while (start < raw.size()) {
        size_t nl = raw.find('\n', start);
        if (nl == std::string::npos) {
            out += transformMapsLine(raw.substr(start));
            break;
        }
        out += transformMapsLine(raw.substr(start, nl - start));
        out += '\n';
        start = nl + 1;
    }
    return out;
}

// Returns a sealed-off memfd holding the virtualized maps text, or -1 to fall back to the real file.
static int virtualizedMapsFd(const char *redirectedPath) {
    const int realFd = rawOpenAt(AT_FDCWD, redirectedPath, O_RDONLY | O_CLOEXEC, 0);
    if (realFd < 0) {
        return -1;
    }
    const std::string content = buildVirtualizedMaps(realFd);
    syscall(__NR_close, realFd);

    const int memFd = static_cast<int>(syscall(__NR_memfd_create, "maps", MFD_CLOEXEC));
    if (memFd < 0) {
        return -1;
    }
    size_t written = 0;
    while (written < content.size()) {
        const ssize_t w = static_cast<ssize_t>(
                syscall(__NR_write, memFd, content.data() + written, content.size() - written));
        if (w <= 0) {
            syscall(__NR_close, memFd);
            return -1;
        }
        written += static_cast<size_t>(w);
    }
    syscall(__NR_lseek, memFd, 0, SEEK_SET);
    return memFd;
}

// For a /proc path: returns a virtualized maps memfd, else a direct (un-hooked) openat.
static int openProcPath(int dirfd, const char *pathname, const char *redirectedPath,
                        int flags, va_list args) {
    if (isVirtualizedMapsPath(pathname)) {
        const int fd = virtualizedMapsFd(redirectedPath);
        if (fd >= 0) {
            return fd;
        }
    }
    return callRawOpen(dirfd, redirectedPath, flags, args);
}

static FILE *fopenProcPath(const char *pathname, const char *redirectedPath, const char *mode) {
    if (isVirtualizedMapsPath(pathname)) {
        const int fd = virtualizedMapsFd(redirectedPath);
        if (fd >= 0) {
            FILE *file = fdopen(fd, mode);
            if (file == nullptr) {
                const int savedErrno = errno;
                syscall(__NR_close, fd);
                errno = savedErrno;
            }
            return file;
        }
    }
    return fopenViaRawSyscall(redirectedPath, mode);
}

static void logSaveFileAttempt(const char *operation, const char *originalPath,
                               const char *redirectedPath, const char *details,
                               int result, int savedErrno) {
    if (!isNativeSavePath(originalPath)) {
        return;
    }
    ALOGD("FileSystemHook: %s %s -> %s %s result=%d errno=%d", operation,
          originalPath, redirectedPath == nullptr ? "(null)" : redirectedPath,
          details == nullptr ? "" : details, result, result < 0 ? savedErrno : 0);
}

static int new_open(const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic file access: %s", pathname);
        errno = ENOENT;
        return -1;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    va_list args;
    va_start(args, flags);
    const int result = isProcPath(pathname)
            ? openProcPath(AT_FDCWD, pathname, redirectedPath, flags, args)
            : callOriginalOpen(orig_open, redirectedPath, flags, args);
    va_end(args);
    const int savedErrno = errno;
    if (isNativeSavePath(pathname)) {
        char details[24];
        snprintf(details, sizeof(details), "flags=0x%x", flags);
        logSaveFileAttempt("open", pathname, redirectedPath, details, result, savedErrno);
    }
    errno = savedErrno;
    return result;
}

static int new_open64(const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic file access (64): %s", pathname);
        errno = ENOENT;
        return -1;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    va_list args;
    va_start(args, flags);
    const int result = isProcPath(pathname)
            ? openProcPath(AT_FDCWD, pathname, redirectedPath, flags, args)
            : callOriginalOpen(orig_open64, redirectedPath, flags, args);
    va_end(args);
    const int savedErrno = errno;
    if (isNativeSavePath(pathname)) {
        char details[24];
        snprintf(details, sizeof(details), "flags=0x%x", flags);
        logSaveFileAttempt("open64", pathname, redirectedPath, details, result, savedErrno);
    }
    errno = savedErrno;
    return result;
}

static int new_openat(int dirfd, const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic file access (at): %s", pathname);
        errno = ENOENT;
        return -1;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    va_list args;
    va_start(args, flags);
    const int result = isProcPath(pathname)
            ? openProcPath(dirfd, pathname, redirectedPath, flags, args)
            : callOriginalOpenAt(orig_openat, dirfd, redirectedPath, flags, args);
    va_end(args);
    const int savedErrno = errno;
    if (isNativeSavePath(pathname)) {
        char details[24];
        snprintf(details, sizeof(details), "flags=0x%x", flags);
        logSaveFileAttempt("openat", pathname, redirectedPath, details, result, savedErrno);
    }
    errno = savedErrno;
    return result;
}

static int new_openat64(int dirfd, const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic file access (at64): %s", pathname);
        errno = ENOENT;
        return -1;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    va_list args;
    va_start(args, flags);
    const int result = isProcPath(pathname)
            ? openProcPath(dirfd, pathname, redirectedPath, flags, args)
            : callOriginalOpenAt(orig_openat64, dirfd, redirectedPath, flags, args);
    va_end(args);
    const int savedErrno = errno;
    if (isNativeSavePath(pathname)) {
        char details[24];
        snprintf(details, sizeof(details), "flags=0x%x", flags);
        logSaveFileAttempt("openat64", pathname, redirectedPath, details, result, savedErrno);
    }
    errno = savedErrno;
    return result;
}

static FILE *new_fopen(const char *pathname, const char *mode) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic fopen access: %s", pathname);
        errno = ENOENT;
        return nullptr;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    FILE *result;
    if (isProcPath(pathname)) {
        result = fopenProcPath(pathname, redirectedPath, mode);
    } else {
        result = orig_fopen == nullptr ? nullptr : orig_fopen(redirectedPath, mode);
        if (orig_fopen == nullptr) {
            errno = ENOSYS;
        }
    }
    const int savedErrno = errno;
    logSaveFileAttempt("fopen", pathname, redirectedPath, mode,
                       result == nullptr ? -1 : 0, savedErrno);
    errno = savedErrno;
    return result;
}

static FILE *new_fopen64(const char *pathname, const char *mode) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic fopen64 access: %s", pathname);
        errno = ENOENT;
        return nullptr;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    FILE *result;
    if (isProcPath(pathname)) {
        result = fopenProcPath(pathname, redirectedPath, mode);
    } else {
        result = orig_fopen64 == nullptr ? nullptr : orig_fopen64(redirectedPath, mode);
        if (orig_fopen64 == nullptr) {
            errno = ENOSYS;
        }
    }
    const int savedErrno = errno;
    logSaveFileAttempt("fopen64", pathname, redirectedPath, mode,
                       result == nullptr ? -1 : 0, savedErrno);
    errno = savedErrno;
    return result;
}

template<typename Function>
static bool installHook(void *target, void *replacement, Function *original,
                        const char *symbolName) {
    if (target == nullptr) {
        ALOGD("FileSystemHook: libc %s symbol was not found", symbolName);
        return false;
    }

    void *trampoline = nullptr;
    const int result = DobbyHook(target, replacement, &trampoline);
    if (result != 0 || trampoline == nullptr) {
        *original = reinterpret_cast<Function>(target);
        ALOGE("FileSystemHook: Could not hook libc %s (result=%d)", symbolName, result);
        return false;
    }

    *original = reinterpret_cast<Function>(trampoline);
    ALOGD("FileSystemHook: Hooked libc %s", symbolName);
    return true;
}

// ---------------------------------------------------------------------------------------------
// Hidden paths
//
// A hidden path already fails to open: its relocation rule points at a name that does not
// exist. access(), stat() and lstat() open nothing, so they are answered here with "no such
// file". Code that issues the system call itself, without libc, is out of reach.
// ---------------------------------------------------------------------------------------------

// Set once, before the hooks that read it exist, and never changed afterwards.
static const std::vector<std::string> *hidden_paths = nullptr;

static bool isHiddenPath(const char *pathname) {
    const std::vector<std::string> *paths = hidden_paths;
    if (paths == nullptr || pathname == nullptr || pathname[0] != '/') {
        return false;
    }
    for (const std::string &hidden : *paths) {
        const size_t length = hidden.length();
        if (strncmp(pathname, hidden.c_str(), length) == 0
                && (pathname[length] == '\0' || pathname[length] == '/')) {
            return true;
        }
    }
    return false;
}

#if defined(__aarch64__)

// Each replacement does what libc's own function does, through the *at() call it is defined
// by, so nothing depends on running the instructions that the hook moved out of the way.

static int new_access(const char *pathname, int mode) {
    if (isHiddenPath(pathname)) {
        errno = ENOENT;
        return -1;
    }
    return faccessat(AT_FDCWD, pathname, mode, 0);
}

static int new_stat(const char *pathname, struct stat *buffer) {
    if (isHiddenPath(pathname)) {
        errno = ENOENT;
        return -1;
    }
    return fstatat(AT_FDCWD, pathname, buffer, 0);
}

static int new_lstat(const char *pathname, struct stat *buffer) {
    if (isHiddenPath(pathname)) {
        errno = ENOENT;
        return -1;
    }
    return fstatat(AT_FDCWD, pathname, buffer, AT_SYMLINK_NOFOLLOW);
}

// In an arm64 libc these three functions are five instructions long, and a hook rewrites at
// most the first four. A function that is shorter than that is left alone.
static const size_t kSmallestHookableFunction = 20;

static void *unused_trampoline = nullptr;

static void hookExistenceCheck(void *libc, const char *symbolName, void *replacement) {
    size_t size = 0;
    void *target = xdl_sym(libc, symbolName, &size);
    if (target == nullptr) {
        ALOGD("FileSystemHook: libc %s symbol was not found", symbolName);
        return;
    }
    if (size < kSmallestHookableFunction) {
        ALOGE("FileSystemHook: libc %s is only %zu bytes long, not hooking it", symbolName, size);
        return;
    }
    const int result = DobbyHook(target, replacement, &unused_trampoline);
    if (result != 0) {
        ALOGE("FileSystemHook: Could not hook libc %s (result=%d)", symbolName, result);
        return;
    }
    ALOGD("FileSystemHook: Hooked libc %s", symbolName);
}

#endif

void FileSystemHook::setHostPackage(const char *hostPackage) {
    if (hostPackage != nullptr && hostPackage[0] != '\0') {
        g_host_package = hostPackage;
        ALOGD("FileSystemHook: host package set for /proc maps virtualization");
    }
}

void FileSystemHook::hidePaths(std::vector<std::string> paths) {
    if (hidden_paths != nullptr || paths.empty()) {
        return;
    }
    hidden_paths = new std::vector<std::string>(std::move(paths));
    ALOGD("FileSystemHook: Hiding %zu paths from native existence checks", hidden_paths->size());

#if defined(__aarch64__)
    void *handle = xdl_open("libc.so", XDL_DEFAULT);
    if (handle == nullptr) {
        ALOGE("FileSystemHook: Failed to open libc.so");
        return;
    }
    hookExistenceCheck(handle, "access", reinterpret_cast<void *>(new_access));
    hookExistenceCheck(handle, "stat", reinterpret_cast<void *>(new_stat));
    hookExistenceCheck(handle, "lstat", reinterpret_cast<void *>(new_lstat));
    xdl_close(handle);
#else
    // Not verified on 32-bit ARM: there only the open() family and the Java file API hide them.
    ALOGD("FileSystemHook: access() and stat() are not hooked on this ABI");
#endif
}

void FileSystemHook::init() {
    ALOGD("FileSystemHook: Initializing native path redirection");

    void *handle = xdl_open("libc.so", XDL_DEFAULT);
    if (handle == nullptr) {
        ALOGE("FileSystemHook: Failed to open libc.so");
        return;
    }

    void *openAddress = xdl_sym(handle, "open", nullptr);
    void *open64Address = xdl_sym(handle, "open64", nullptr);
    installHook(openAddress, reinterpret_cast<void *>(new_open), &orig_open, "open");
    if (open64Address == openAddress && orig_open != nullptr) {
        orig_open64 = orig_open;
    } else if (open64Address != nullptr) {
        installHook(open64Address, reinterpret_cast<void *>(new_open64), &orig_open64, "open64");
    } else {
        orig_open64 = orig_open;
    }

    void *openatAddress = xdl_sym(handle, "openat", nullptr);
    void *openat64Address = xdl_sym(handle, "openat64", nullptr);
    installHook(openatAddress, reinterpret_cast<void *>(new_openat), &orig_openat, "openat");
    if (openat64Address == openatAddress && orig_openat != nullptr) {
        orig_openat64 = orig_openat;
    } else if (openat64Address != nullptr) {
        installHook(openat64Address, reinterpret_cast<void *>(new_openat64),
                    &orig_openat64, "openat64");
    } else {
        orig_openat64 = orig_openat;
    }

    void *fopenAddress = xdl_sym(handle, "fopen", nullptr);
    void *fopen64Address = xdl_sym(handle, "fopen64", nullptr);
    installHook(fopenAddress, reinterpret_cast<void *>(new_fopen), &orig_fopen, "fopen");
    if (fopen64Address == fopenAddress && orig_fopen != nullptr) {
        orig_fopen64 = orig_fopen;
    } else if (fopen64Address != nullptr) {
        installHook(fopen64Address, reinterpret_cast<void *>(new_fopen64),
                    &orig_fopen64, "fopen64");
    } else {
        orig_fopen64 = orig_fopen;
    }

    xdl_close(handle);
}
