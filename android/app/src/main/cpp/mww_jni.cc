// JNI bindings for dev.frizz.tablet.wake.MicroFrontend
#include <jni.h>

#include "mww_frontend.h"

extern "C" {

/** ABI this library was compiled for (what actually got loaded on the device). */
JNIEXPORT jstring JNICALL Java_dev_frizz_tablet_wake_MicroFrontend_nativeAbi(JNIEnv* env, jclass) {
#if defined(__aarch64__)
  const char* abi = "arm64-v8a";
#elif defined(__arm__)
  const char* abi = "armeabi-v7a";
#elif defined(__x86_64__)
  const char* abi = "x86_64";
#elif defined(__i386__)
  const char* abi = "x86";
#else
  const char* abi = "unknown";
#endif
  return env->NewStringUTF(abi);
}

JNIEXPORT jlong JNICALL Java_dev_frizz_tablet_wake_MicroFrontend_nativeCreate(JNIEnv*, jclass, jint stepMs) {
  return reinterpret_cast<jlong>(mww_frontend_create(stepMs));
}

JNIEXPORT void JNICALL Java_dev_frizz_tablet_wake_MicroFrontend_nativeFree(JNIEnv*, jclass, jlong h) {
  mww_frontend_free(reinterpret_cast<MwwFrontend*>(h));
}

JNIEXPORT void JNICALL Java_dev_frizz_tablet_wake_MicroFrontend_nativeReset(JNIEnv*, jclass, jlong h) {
  mww_frontend_reset(reinterpret_cast<MwwFrontend*>(h));
}

/** Writes int8 features (40 per slice) into out; returns the slice count, or -1 on bad arguments. */
JNIEXPORT jint JNICALL Java_dev_frizz_tablet_wake_MicroFrontend_nativeProcess(
    JNIEnv* env, jclass, jlong h, jshortArray pcm, jint len, jbyteArray out) {
  auto* f = reinterpret_cast<MwwFrontend*>(h);
  if (!f || len < 0 || env->GetArrayLength(pcm) < len) return -1;
  size_t cap = static_cast<size_t>(env->GetArrayLength(out)) / MWW_FEATURE_SIZE;
  if (cap < mww_frontend_max_slices(static_cast<size_t>(len))) return -1;
  jshort* in = env->GetShortArrayElements(pcm, nullptr);
  jbyte* o = env->GetByteArrayElements(out, nullptr);
  if (!in || !o) {
    if (in) env->ReleaseShortArrayElements(pcm, in, JNI_ABORT);
    if (o) env->ReleaseByteArrayElements(out, o, JNI_ABORT);
    return -1;
  }
  size_t n = mww_frontend_process(f, reinterpret_cast<const int16_t*>(in), static_cast<size_t>(len),
                                  reinterpret_cast<int8_t*>(o), nullptr);
  env->ReleaseShortArrayElements(pcm, in, JNI_ABORT);
  env->ReleaseByteArrayElements(out, o, 0);
  return static_cast<jint>(n);
}

}  // extern "C"
