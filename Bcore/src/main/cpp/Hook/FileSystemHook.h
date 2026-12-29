



#ifndef VIRTUALM_FILESYSTEMHOOK_H
#define VIRTUALM_FILESYSTEMHOOK_H

#include <string>
#include <vector>

class FileSystemHook {
public:
    static void init();

    /**
     * Makes the given absolute paths, and everything below them, look absent to native code
     * that asks whether they exist. Takes effect once per process.
     */
    static void hidePaths(std::vector<std::string> paths);

    /**
     * Tells the /proc/<pid>/maps virtualizer the host virtualizer's package name, so entries that
     * name it (its APK, its framework dex, its data) are filtered out of a guest's memory map.
     */
    static void setHostPackage(const char *hostPackage);
};

#endif 
