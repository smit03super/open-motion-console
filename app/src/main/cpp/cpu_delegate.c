/*
 * Creates TensorFlow Lite's fast CPU delegate (XNNPACK) with a chosen number of threads.
 *
 * TensorFlow Lite's Java library creates this delegate itself, but with default options: the number given
 * to Interpreter.Options.setNumThreads never reaches it, so the CPU always works on one core. That holds for
 * 2.16.1 and for LiteRT up to at least 1.4.1. The library exports the C functions, so this calls them directly.
 */
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>

/*
 * TfLiteXNNPackDelegateOptions starts with the thread count. The rest differs between versions, so it is left
 * as the library fills it in; the padding is far larger than any version of the struct.
 */
typedef struct {
    _Alignas(16) int32_t num_threads;
    uint8_t rest[252];
} DelegateOptions;

typedef DelegateOptions (*OptionsDefault)(void);
typedef void *(*Create)(const DelegateOptions *);
typedef void (*Delete)(void *);

/* Already loaded by the interpreter; opening it again only returns the handle, which is never closed. */
static void *symbol(const char *name) {
    void *library = dlopen("libtensorflowlite_jni.so", RTLD_NOW);
    return library == NULL ? NULL : dlsym(library, name);
}

/* The delegate's address, or 0 if this library version does not offer it. */
JNIEXPORT jlong JNICALL
Java_dev_openmotion_console_CpuDelegate_createNative(JNIEnv *env, jclass type, jint threads) {
    (void) env;
    (void) type;
    const OptionsDefault defaults = (OptionsDefault) symbol("TfLiteXNNPackDelegateOptionsDefault");
    const Create create = (Create) symbol("TfLiteXNNPackDelegateCreate");
    if (defaults == NULL || create == NULL || symbol("TfLiteXNNPackDelegateDelete") == NULL) return 0;
    DelegateOptions options = defaults();
    options.num_threads = threads;
    return (jlong) (intptr_t) create(&options);
}

JNIEXPORT void JNICALL
Java_dev_openmotion_console_CpuDelegate_destroyNative(JNIEnv *env, jclass type, jlong delegate) {
    (void) env;
    (void) type;
    const Delete destroy = (Delete) symbol("TfLiteXNNPackDelegateDelete");
    if (destroy != NULL && delegate != 0) destroy((void *) (intptr_t) delegate);
}
