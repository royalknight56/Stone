#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <unistd.h>

static bool load_properties(void)
{
    int (*initialize)(void) = dlsym(RTLD_DEFAULT, "__system_property_area_init");
    int (*add)(const char *, unsigned, const char *, unsigned) = dlsym(RTLD_DEFAULT, "__system_property_add");
    if (initialize == NULL || add == NULL || initialize() != 0) {
        fputs("Stone ART could not initialize Android property areas\n", stderr);
        return false;
    }

    FILE *properties = fopen("/data/local/tmp/boot.properties", "r");
    if (properties == NULL) {
        perror("Stone ART boot.properties");
        return false;
    }
    char *line = NULL;
    size_t capacity = 0;
    bool loaded = true;
    while (getline(&line, &capacity, properties) >= 0) {
        line[strcspn(line, "\r\n")] = 0;
        char *value = strchr(line, '=');
        if (value == NULL) {
            loaded = false;
            break;
        }
        *value++ = 0;
        if (add(line, (unsigned)strlen(line), value, (unsigned)strlen(value)) != 0) {
            fprintf(stderr, "Stone ART could not publish Android property %s\n", line);
            loaded = false;
            break;
        }
    }
    loaded = loaded && !ferror(properties);
    free(line);
    fclose(properties);
    return loaded;
}

static bool start_window(JNIEnv *env, int frame_fd)
{
    jclass window = (*env)->FindClass(env, "com/trebledot/stone/runtime/ApkWindow");
    if (window == NULL) return false;
    jmethodID main = (*env)->GetStaticMethodID(env, window, "main", "(I)V");
    if (main == NULL) return false;
    (*env)->CallStaticVoidMethod(env, window, main, (jint)frame_fd);
    return !(*env)->ExceptionCheck(env);
}

// This software host has no Android sensor device. A local empty manager
// preserves Java SensorManager's normal null/empty results and lets code
// continue immediately without waiting for an Android sensor HAL.
#define UNUSED __attribute__((unused))

static jlong sensor_manager_create(JNIEnv *env UNUSED, jclass type UNUSED, jstring package UNUSED)
{
    return 0;
}

static jboolean sensor_at_index(JNIEnv *env UNUSED, jclass type UNUSED, jlong manager UNUSED,
                               jobject sensor UNUSED, jint index UNUSED)
{
    return JNI_FALSE;
}

static void sensor_dynamic_list(JNIEnv *env UNUSED, jclass type UNUSED, jlong manager UNUSED, jobject list UNUSED)
{
}

static void sensor_runtime_list(JNIEnv *env UNUSED, jclass type UNUSED, jlong manager UNUSED,
                                jint device UNUSED, jobject list UNUSED)
{
}

static jboolean sensor_injection_supported(JNIEnv *env UNUSED, jclass type UNUSED, jlong manager UNUSED)
{
    return JNI_FALSE;
}

static jint sensor_create_channel(JNIEnv *env UNUSED, jclass type UNUSED, jlong manager UNUSED, jint device UNUSED,
                                  jlong size UNUSED, jint kind UNUSED, jint fd UNUSED, jobject buffer UNUSED)
{
    return -ENODEV;
}

static jint sensor_configure_channel(JNIEnv *env UNUSED, jclass type UNUSED, jlong manager UNUSED,
                                     jint channel UNUSED, jint sensor UNUSED, jint rate UNUSED)
{
    return -ENODEV;
}

static void sensor_destroy_channel(JNIEnv *env UNUSED, jclass type UNUSED, jlong manager UNUSED, jint channel UNUSED)
{
}

static jint sensor_set_parameters(JNIEnv *env UNUSED, jclass type UNUSED, jlong manager UNUSED,
                                  jint sensor UNUSED, jint operation UNUSED, jfloatArray floats UNUSED, jintArray ints UNUSED)
{
    return -ENODEV;
}

static jlong sensor_create_queue(JNIEnv *env, jclass type UNUSED, jlong manager UNUSED, jobject receiver UNUSED,
                                 jobject messages UNUSED, jstring package UNUSED, jint mode UNUSED,
                                 jstring owner UNUSED, jstring attribution UNUSED)
{
    jclass exception = (*env)->FindClass(env, "java/lang/UnsupportedOperationException");
    if (exception != NULL) (*env)->ThrowNew(env, exception, "No Android sensors are available on this host");
    return 0;
}

#undef UNUSED

static bool install_empty_sensor_manager(JNIEnv *env)
{
    const JNINativeMethod manager[] = {
        {"nativeCreate", "(Ljava/lang/String;)J", sensor_manager_create},
        {"nativeGetSensorAtIndex", "(JLandroid/hardware/Sensor;I)Z", sensor_at_index},
        {"nativeGetDefaultDeviceSensorAtIndex", "(JLandroid/hardware/Sensor;I)Z", sensor_at_index},
        {"nativeGetDynamicSensors", "(JLjava/util/List;)V", sensor_dynamic_list},
        {"nativeGetRuntimeSensors", "(JILjava/util/List;)V", sensor_runtime_list},
        {"nativeIsDataInjectionEnabled", "(J)Z", sensor_injection_supported},
        {"nativeIsReplayDataInjectionEnabled", "(J)Z", sensor_injection_supported},
        {"nativeIsHalBypassReplayDataInjectionEnabled", "(J)Z", sensor_injection_supported},
        {"nativeCreateDirectChannel", "(JIJIILandroid/hardware/HardwareBuffer;)I", sensor_create_channel},
        {"nativeConfigDirectChannel", "(JIII)I", sensor_configure_channel},
        {"nativeDestroyDirectChannel", "(JI)V", sensor_destroy_channel},
        {"nativeSetOperationParameter", "(JII[F[I)I", sensor_set_parameters},
    };
    const JNINativeMethod queue[] = {
        {"nativeInitBaseEventQueue",
         "(JLjava/lang/ref/WeakReference;Landroid/os/MessageQueue;Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;)J",
         sensor_create_queue},
    };
    jclass type = (*env)->FindClass(env, "android/hardware/SystemSensorManager");
    if (type == NULL || (*env)->RegisterNatives(env, type, manager, sizeof(manager) / sizeof(manager[0])) != JNI_OK)
        return false;
    type = (*env)->FindClass(env, "android/hardware/SystemSensorManager$BaseEventQueue");
    return type != NULL && (*env)->RegisterNatives(env, type, queue, sizeof(queue) / sizeof(queue[0])) == JNI_OK;
}

static jobject software_frame_receiver(JNIEnv *env, jclass window __attribute__((unused)))
{
    jclass type = (*env)->FindClass(env, "android/view/Choreographer$FrameDisplayEventReceiver");
    // The main Choreographer already uses Handler timers. This receiver only
    // supplies its timeline refreshes and deliberately has no SurfaceFlinger peer.
    return type == NULL ? NULL : (*env)->AllocObject(env, type);
}

static jclass frame_clock_window;
static jmethodID latest_software_timelines;

static jobject software_latest_vsync(JNIEnv *env, jclass type __attribute__((unused)), jlong native_receiver)
{
    if (native_receiver != 0) return NULL;
    return (*env)->CallStaticObjectMethod(env, frame_clock_window, latest_software_timelines);
}

static bool install_software_frame_receiver(JNIEnv *env)
{
    const JNINativeMethod frame_method = {"createSoftwareFrameReceiver", "()Ljava/lang/Object;", software_frame_receiver};
    jclass window = (*env)->FindClass(env, "com/trebledot/stone/runtime/ApkWindow");
    if (window == NULL || (*env)->RegisterNatives(env, window, &frame_method, 1) != JNI_OK) return false;
    // The refresh native is called from a boot-class method, outside the window class loader.
    frame_clock_window = (*env)->NewGlobalRef(env, window);
    latest_software_timelines = (*env)->GetStaticMethodID(env, window, "latestSoftwareFrameTimelines", "()Ljava/lang/Object;");
    if (frame_clock_window == NULL || latest_software_timelines == NULL) return false;
    const JNINativeMethod refresh_method = {
        "nativeGetLatestVsyncEventData", "(J)Landroid/view/DisplayEventReceiver$VsyncEventData;", software_latest_vsync,
    };
    jclass receiver = (*env)->FindClass(env, "android/view/DisplayEventReceiver");
    return receiver != NULL && (*env)->RegisterNatives(env, receiver, &refresh_method, 1) == JNI_OK;
}

static void *watch_isolated_service_owner(void *unused __attribute__((unused)))
{
    char byte;
    for (;;) {
        ssize_t result = read(STDIN_FILENO, &byte, 1);
        if (result == 0 || (result < 0 && errno != EINTR)) _Exit(EXIT_SUCCESS);
    }
}

int main(int argc, char **argv)
{
    __android_log_set_logger(__android_log_stderr_logger);
    if (!load_properties()) return EXIT_FAILURE;
    uid_t uid = 10000;
    const char *isolated_uid = getenv("STONE_ISOLATED_UID");
    int frame_fd = -1;
    if (isolated_uid == NULL) {
        const char *descriptor = getenv("STONE_FRAME_FD");
        char *end;
        long value = strtol(descriptor == NULL ? "" : descriptor, &end, 10);
        if (value <= STDERR_FILENO || value > INT_MAX || *end != '\0'
                || fcntl((int)value, F_SETFD, FD_CLOEXEC) < 0) {
            fputs("Stone ART invalid window frame descriptor\n", stderr);
            return EXIT_FAILURE;
        }
        frame_fd = (int)value;
        unsetenv("STONE_FRAME_FD");
    }
    if (isolated_uid != NULL) {
        char *end;
        long value = strtol(isolated_uid, &end, 10);
        if (*end != '\0' || value < 99000 || value > 99999) {
            fputs("Stone ART invalid isolated service UID\n", stderr);
            return EXIT_FAILURE;
        }
        uid = (uid_t)value;
    }
    const char *broker = getenv("STONE_ISOLATED_BROWSER");
    if (broker != NULL && strcmp(broker, "1") == 0 &&
        (chown("/dev/socket/stone_isolated", uid, uid) || chmod("/dev/socket/stone_isolated", 0600))) {
        perror("Stone ART isolated service control socket");
        return EXIT_FAILURE;
    }
    // This host runs one APK in a private guest filesystem. Drop init's
    // credentials before loading the Android framework or application code.
    if (chown("/data/user/0", uid, uid) || chown("/storage/emulated/0", uid, uid) ||
        setgroups(0, NULL) || setresgid(uid, uid, uid) || setresuid(uid, uid, uid)) {
        perror("Stone ART could not enter the application UID");
        return EXIT_FAILURE;
    }
    if (isolated_uid != NULL) {
        pthread_t watcher;
        if (pthread_create(&watcher, NULL, watch_isolated_service_owner, NULL) != 0) {
            fputs("Stone ART could not watch the isolated service owner\n", stderr);
            return EXIT_FAILURE;
        }
        pthread_detach(watcher);
    }

    void *framework = dlopen("libandroid_runtime.so", RTLD_NOW | RTLD_GLOBAL);
    if (framework == NULL) {
        fprintf(stderr, "Stone ART could not load libandroid_runtime.so: %s\n", dlerror());
        return EXIT_FAILURE;
    }

    // JniInvocation resolves libart.so in the ART APEX linker namespace.
    void *(*create_invocation)(void) = dlsym(framework, "JniInvocationCreate");
    bool (*initialize_invocation)(void *, const char *) = dlsym(framework, "JniInvocationInit");
    jint (*create_vm)(JavaVM **, void **, void *) = dlsym(framework, "JNI_CreateJavaVM");
    jint (*register_framework)(JNIEnv *) = dlsym(framework, "registerFrameworkNatives");
    void (*initialize_graphics)(void) = dlsym(framework, "init_android_graphics");
    JavaVM **framework_vm = dlsym(framework, "_ZN7android14AndroidRuntime7mJavaVME");
    if (create_invocation == NULL || initialize_invocation == NULL || create_vm == NULL ||
        register_framework == NULL || initialize_graphics == NULL || framework_vm == NULL) {
        fputs("Stone ART window requires Android 16 framework JNI exports\n", stderr);
        return EXIT_FAILURE;
    }
    void *invocation = create_invocation();
    if (invocation == NULL || !initialize_invocation(invocation, NULL)) {
        fputs("Stone ART could not initialize Android JniInvocation\n", stderr);
        return EXIT_FAILURE;
    }

    JavaVMOption options[16] = {0};
    if (argc < 2 || (size_t)(argc - 1) > sizeof(options) / sizeof(options[0])) {
        fputs("Stone ART invalid guest VM option count\n", stderr);
        return EXIT_FAILURE;
    }
    for (int i = 1; i < argc; ++i) options[i - 1].optionString = argv[i];
    JavaVMInitArgs configuration = {JNI_VERSION_1_6, argc - 1, options, JNI_FALSE};
    JavaVM *vm;
    JNIEnv *env;
    jint status = create_vm(&vm, (void **)&env, &configuration);
    if (status != JNI_OK) {
        fprintf(stderr, "Stone ART JNI_CreateJavaVM returned %d\n", status);
        return EXIT_FAILURE;
    }

    // The framework normally publishes this inside AndroidRuntime::startVm.
    *framework_vm = vm;
    __android_log_set_logger(__android_log_stderr_logger);
    initialize_graphics();
    if (register_framework(env) < 0 || !install_empty_sensor_manager(env)
            || !install_software_frame_receiver(env) || !start_window(env, frame_fd)) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionDescribe(env);
        // ART and framework worker threads can still own native resources.
        // Terminate the process without running C destructors on those resources.
        _Exit(EXIT_FAILURE);
    }
    return EXIT_SUCCESS;
}
