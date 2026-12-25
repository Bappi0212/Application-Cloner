#include <sys/system_properties.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <utility>
#include <vector>
#include "./xdl.h"
#include <android/log.h>
#include <dlfcn.h>
#include "Dobby/dobby.h"
#include "VirtualSpoof.h"


#define LOG_TAG "VirtualSpoof"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

// Device spoofing of system properties.
//
// Nothing is hooked and nothing is replaced until the Java side hands over a set of properties
// for the guest app bound to this process. The host's own processes, and guest apps that have
// spoofing switched off, therefore run with an untouched libc and see the real device.

namespace {

typedef std::vector<std::pair<std::string, std::string>> PropertyTable;
typedef void (*ReadCallback)(void *cookie, const char *name, const char *value, uint32_t serial);

// Sorted by name. A published table is never freed: a reader on another thread may still be
// looking at it, and a process replaces its table at most a handful of times.
std::atomic<const PropertyTable *> g_table{nullptr};
std::once_flag g_install_once;

int (*orig_system_property_get)(const char *name, char *value) = nullptr;
int (*orig_system_property_read)(const prop_info *pi, char *name, char *value) = nullptr;
void (*orig_system_property_read_callback)(const prop_info *pi, ReadCallback callback,
                                           void *cookie) = nullptr;

// Looks a name up without allocating: these hooks can run on any thread, at any time.
const std::string *find_spoofed(const char *name) {
    const PropertyTable *table = g_table.load(std::memory_order_acquire);
    if (table == nullptr || name == nullptr || strncmp(name, "ro.", 3) != 0) {
        return nullptr;
    }
    auto found = std::lower_bound(
            table->begin(), table->end(), name,
            [](const std::pair<std::string, std::string> &entry, const char *key) {
                return strcmp(entry.first.c_str(), key) < 0;
            });
    if (found == table->end() || strcmp(found->first.c_str(), name) != 0) {
        return nullptr;
    }
    return &found->second;
}

// The legacy calls hand in a buffer of PROP_VALUE_MAX bytes, so a longer value is cut short,
// which is also what the system does for them.
int copy_bounded(const std::string &source, char *value) {
    size_t length = std::min(source.size(), static_cast<size_t>(PROP_VALUE_MAX - 1));
    memcpy(value, source.data(), length);
    value[length] = '\0';
    return static_cast<int>(length);
}

int my_system_property_get(const char *name, char *value) {
    const std::string *spoofed = value != nullptr ? find_spoofed(name) : nullptr;
    if (spoofed != nullptr) {
        return copy_bounded(*spoofed, value);
    }
    return orig_system_property_get(name, value);
}

struct ForwardedRead {
    ReadCallback callback;
    void *cookie;
};

void forward_read(void *cookie, const char *name, const char *value, uint32_t serial) {
    auto *forwarded = static_cast<ForwardedRead *>(cookie);
    const std::string *spoofed = find_spoofed(name);
    forwarded->callback(forwarded->cookie, name,
                        spoofed != nullptr ? spoofed->c_str() : value, serial);
}

void my_system_property_read_callback(const prop_info *pi, ReadCallback callback, void *cookie) {
    if (callback == nullptr || g_table.load(std::memory_order_acquire) == nullptr) {
        orig_system_property_read_callback(pi, callback, cookie);
        return;
    }
    ForwardedRead forwarded{callback, cookie};
    orig_system_property_read_callback(pi, forward_read, &forwarded);
}

void capture_spoofed(void *cookie, const char *name, const char *, uint32_t) {
    *static_cast<const std::string **>(cookie) = find_spoofed(name);
}

int my_system_property_read(const prop_info *pi, char *name, char *value) {
    int result = orig_system_property_read(pi, name, value);
    if (pi == nullptr || value == nullptr
        || g_table.load(std::memory_order_acquire) == nullptr) {
        return result;
    }
    const std::string *spoofed = nullptr;
    if (orig_system_property_read_callback != nullptr) {
        // The name this call returns is cut at 31 characters; ask for the whole one.
        orig_system_property_read_callback(pi, capture_spoofed, &spoofed);
    } else if (name != nullptr) {
        spoofed = find_spoofed(name);
    }
    return spoofed != nullptr ? copy_bounded(*spoofed, value) : result;
}

void *find_libc_symbol(void *libc, const char *symbol) {
    void *address = xdl_sym(libc, symbol, nullptr);
    return address != nullptr ? address : xdl_dsym(libc, symbol, nullptr);
}

void hook(void *libc, const char *symbol, void *replacement, void **original) {
    void *target = find_libc_symbol(libc, symbol);
    if (target == nullptr) {
        // __system_property_read_callback does not exist before Android 8.
        LOGD("%s is not available", symbol);
        return;
    }
    if (DobbyHook(target, replacement, original) != 0) {
        *original = nullptr;
        LOGD("Could not hook %s", symbol);
    }
}

void install_property_hooks() {
    void *libc = xdl_open("libc.so", XDL_DEFAULT);
    if (libc == nullptr) {
        LOGD("libc.so not found; system properties are not spoofed");
        return;
    }
    // The callback reader goes first: the legacy reader below relies on its original.
    hook(libc, "__system_property_read_callback",
         reinterpret_cast<void *>(my_system_property_read_callback),
         reinterpret_cast<void **>(&orig_system_property_read_callback));
    hook(libc, "__system_property_read",
         reinterpret_cast<void *>(my_system_property_read),
         reinterpret_cast<void **>(&orig_system_property_read));
    hook(libc, "__system_property_get",
         reinterpret_cast<void *>(my_system_property_get),
         reinterpret_cast<void **>(&orig_system_property_get));
    xdl_close(libc);
    LOGD("System property hooks installed");
}

}  // namespace

void setSpoofedProperties(std::vector<std::pair<std::string, std::string>> properties) {
    // Only what this process can really read is replaced. A property the device does not have,
    // or does not let apps read (the serial number), stays exactly as absent as it really is:
    // an app must never find more here than on the real device, and a lookup by name must
    // agree with a lookup through __system_property_find, which cannot invent an entry.
    properties.erase(
            std::remove_if(properties.begin(), properties.end(),
                           [](const std::pair<std::string, std::string> &entry) {
                               return __system_property_find(entry.first.c_str()) == nullptr;
                           }),
            properties.end());
    if (properties.empty()) {
        g_table.store(nullptr, std::memory_order_release);
        return;
    }
    std::sort(properties.begin(), properties.end());
    size_t count = properties.size();
    std::call_once(g_install_once, install_property_hooks);
    g_table.store(new PropertyTable(std::move(properties)), std::memory_order_release);
    LOGD("Spoofing %zu system properties", count);
}
