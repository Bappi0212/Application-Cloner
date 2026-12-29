



#include "BoxCore.h"
#include "Log.h"
#include "IO.h"
#include <jni.h>
#include <string>
#include <utility>
#include <vector>
#include <JniHook/JniHook.h>
#include <Hook/VMClassLoaderHook.h>
#include <Hook/UnixFileSystemHook.h>
#include <Hook/FileSystemHook.h>
#include <Hook/BinderHook.h>
#include <Hook/DexFileHook.h>
#include <Hook/RuntimeHook.h>
#include "Utils/HexDump.h"
#include "Utils/VirtualSpoof.h"
#include "Utils/LinkerReservationHook.h"
#include "hidden_api.h"

struct {
    JavaVM *vm;
    jclass NativeCoreClass;
    jmethodID getCallingUidId;
    jmethodID redirectPathString;
    jmethodID redirectPathFile;
    jmethodID loadEmptyDex;
    jmethodID loadEmptyDexL;
    int api_level;
} VMEnv;


JNIEnv *getEnv() {
    JNIEnv *env;
    VMEnv.vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    return env;
}

JNIEnv *ensureEnvCreated() {
    JNIEnv *env = getEnv();
    if (env == NULL) {
        VMEnv.vm->AttachCurrentThread(&env, NULL);
    }
    return env;
}

int BoxCore::getCallingUid(JNIEnv *env, int orig) {
    env = ensureEnvCreated();
    return env->CallStaticIntMethod(VMEnv.NativeCoreClass, VMEnv.getCallingUidId, orig);
}

jstring BoxCore::redirectPathString(JNIEnv *env, jstring path) {
    env = ensureEnvCreated();
    return (jstring) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathString, path);
}

jobject BoxCore::redirectPathFile(JNIEnv *env, jobject path) {
    env = ensureEnvCreated();
    return env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathFile, path);
}

jlongArray BoxCore::loadEmptyDex(JNIEnv *env) {
    env = ensureEnvCreated();
    return (jlongArray) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.loadEmptyDex);
}

int BoxCore::getApiLevel() {
    return VMEnv.api_level;
}

JavaVM *BoxCore::getJavaVM() {
    return VMEnv.vm;
}

void nativeHook(JNIEnv *env) {
    BaseHook::init(env);
    UnixFileSystemHook::init(env);
    FileSystemHook::init();
    VMClassLoaderHook::init(env);

    BinderHook::init(env);
    DexFileHook::init(env);
}

void hideXposed(JNIEnv *env, jclass clazz) {
    ALOGD("set hideXposed");
    VMClassLoaderHook::hideXposed();
}

void init(JNIEnv *env, jobject clazz, jint api_level) {
    ALOGD("NativeCore init.");
    VMEnv.api_level = api_level;
    VMEnv.NativeCoreClass = (jclass) env->NewGlobalRef(env->FindClass(VMCORE_CLASS));
    VMEnv.getCallingUidId = env->GetStaticMethodID(VMEnv.NativeCoreClass, "getCallingUid", "(I)I");
    VMEnv.redirectPathString = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                      "(Ljava/lang/String;)Ljava/lang/String;");
    VMEnv.redirectPathFile = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                    "(Ljava/io/File;)Ljava/io/File;");
    VMEnv.loadEmptyDex = env->GetStaticMethodID(VMEnv.NativeCoreClass, "loadEmptyDex",
                                                "()[J");

    JniHook::InitJniHook(env, api_level);
}

void addIORule(JNIEnv *env, jclass clazz, jstring target_path,
               jstring relocate_path) {
    ALOGD("set addIORule");
    if (target_path == nullptr || relocate_path == nullptr) {
        return;
    }
    const char *target = env->GetStringUTFChars(target_path, nullptr);
    if (target == nullptr) {
        return;
    }
    const char *relocate = env->GetStringUTFChars(relocate_path, nullptr);
    if (relocate == nullptr) {
        env->ReleaseStringUTFChars(target_path, target);
        return;
    }
    IO::addRule(target, relocate);
    env->ReleaseStringUTFChars(target_path, target);
    env->ReleaseStringUTFChars(relocate_path, relocate);
}

void enableIO(JNIEnv *env, jclass clazz) {
    ALOGD("set enableIO");
    IO::init(env);
    nativeHook(env);
}

bool disableHiddenApi(JNIEnv *env, jclass clazz) {
    ALOGD("set disableHiddenApi");
    if(!disable_hidden_api(env)){
        ALOGD("set disableHiddenApi Fail!!!");
        return false;
    }
    return true;
}

bool disableResourceLoading(JNIEnv *env, jclass clazz) {
    ALOGD("set disableResourceLoading");
    if(!disable_resource_loading()){
        ALOGD("set disableResourceLoading Fail!!!");
        return false;
    }
    return true;
}

void enableChromiumLinkerReservationCompatibility(JNIEnv *env, jclass clazz,
                                                  jstring nativeLibraryDirectory) {
    const char *directory = nativeLibraryDirectory == nullptr
            ? nullptr : env->GetStringUTFChars(nativeLibraryDirectory, nullptr);
    installChromiumLinkerReservationHook(directory);
    if (directory != nullptr) {
        env->ReleaseStringUTFChars(nativeLibraryDirectory, directory);
    }
}

void jniHidePaths(JNIEnv *env, jclass clazz, jobjectArray paths) {
    std::vector<std::string> hidden;
    if (paths != nullptr) {
        const jsize count = env->GetArrayLength(paths);
        hidden.reserve(static_cast<size_t>(count));
        for (jsize i = 0; i < count; i++) {
            auto path = (jstring) env->GetObjectArrayElement(paths, i);
            if (path == nullptr) {
                continue;
            }
            const char *c_path = env->GetStringUTFChars(path, nullptr);
            if (c_path != nullptr) {
                if (c_path[0] == '/') {
                    hidden.emplace_back(c_path);
                }
                env->ReleaseStringUTFChars(path, c_path);
            }
            env->DeleteLocalRef(path);
        }
    }
    FileSystemHook::hidePaths(std::move(hidden));
}

void jniSetSpoofedProperties(JNIEnv *env, jclass clazz, jobjectArray names, jobjectArray values) {
    std::vector<std::pair<std::string, std::string>> properties;
    if (names != nullptr && values != nullptr) {
        jsize count = env->GetArrayLength(names);
        if (env->GetArrayLength(values) < count) {
            count = env->GetArrayLength(values);
        }
        properties.reserve(static_cast<size_t>(count));
        for (jsize i = 0; i < count; i++) {
            auto name = (jstring) env->GetObjectArrayElement(names, i);
            auto value = (jstring) env->GetObjectArrayElement(values, i);
            if (name != nullptr && value != nullptr) {
                const char *c_name = env->GetStringUTFChars(name, nullptr);
                const char *c_value = env->GetStringUTFChars(value, nullptr);
                if (c_name != nullptr && c_value != nullptr) {
                    properties.emplace_back(c_name, c_value);
                }
                if (c_name != nullptr) env->ReleaseStringUTFChars(name, c_name);
                if (c_value != nullptr) env->ReleaseStringUTFChars(value, c_value);
            }
            if (name != nullptr) env->DeleteLocalRef(name);
            if (value != nullptr) env->DeleteLocalRef(value);
        }
    }
    setSpoofedProperties(std::move(properties));
}

void setHostPackage(JNIEnv *env, jclass clazz, jstring host_package) {
    if (host_package == nullptr) {
        return;
    }
    const char *pkg = env->GetStringUTFChars(host_package, nullptr);
    if (pkg == nullptr) {
        return;
    }
    FileSystemHook::setHostPackage(pkg);
    env->ReleaseStringUTFChars(host_package, pkg);
}

static JNINativeMethod gMethods[] = {
        {"setHostPackage", "(Ljava/lang/String;)V",                (void *) setHostPackage},
        {"disableHiddenApi", "()Z",                               (void *) disableHiddenApi},
        {"disableResourceLoading", "()Z",                         (void *) disableResourceLoading},
        {"enableChromiumLinkerReservationCompatibility", "(Ljava/lang/String;)V", (void *) enableChromiumLinkerReservationCompatibility},
        {"hideXposed", "()V",                                     (void *) hideXposed},
        {"addIORule",  "(Ljava/lang/String;Ljava/lang/String;)V", (void *) addIORule},
        {"enableIO",   "()V",                                     (void *) enableIO},
        {"hidePaths",  "([Ljava/lang/String;)V",                  (void *) jniHidePaths},
        {"init",       "(I)V",                                    (void *) init},
        {"setSpoofedProperties", "([Ljava/lang/String;[Ljava/lang/String;)V", (void *) jniSetSpoofedProperties},
};

int registerNativeMethods(JNIEnv *env, const char *className,
                          JNINativeMethod *gMethods, int numMethods) {
    jclass clazz;
    clazz = env->FindClass(className);
    if (clazz == nullptr) {
        return JNI_FALSE;
    }
    if (env->RegisterNatives(clazz, gMethods, numMethods) < 0) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

int registerNatives(JNIEnv *env) {
    if (!registerNativeMethods(env, VMCORE_CLASS, gMethods,
                               sizeof(gMethods) / sizeof(gMethods[0])))
        return JNI_FALSE;
    return JNI_TRUE;
}

void registerMethod(JNIEnv *jenv) {
    registerNatives(jenv);
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    VMEnv.vm = vm;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_EVERSION;
    }
    registerMethod(env);
    return JNI_VERSION_1_6;
}
