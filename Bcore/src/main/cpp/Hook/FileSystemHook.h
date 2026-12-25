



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
};

#endif 
