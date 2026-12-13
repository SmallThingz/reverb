#pragma once
// Compile-time check only: the Rust JNI field offsets are guaranteed by
// JNI 1.2; assert against the actual JDK/NDK header on each build target.
#include <jni.h>
#include <stddef.h>

#ifdef __ANDROID__
#define JNI_TABLE JNINativeInterface
#else
#define JNI_TABLE JNINativeInterface_
#endif
#define JNI_SLOT(name, index) _Static_assert(offsetof(struct JNI_TABLE, name) == (index) * sizeof(void *), #name)
JNI_SLOT(GetObjectClass, 31);
JNI_SLOT(GetMethodID, 33);
JNI_SLOT(CallBooleanMethodA, 39);
JNI_SLOT(NewByteArray, 176);
JNI_SLOT(GetByteArrayRegion, 200);
JNI_SLOT(SetByteArrayRegion, 208);
JNI_SLOT(SetLongArrayRegion, 212);
JNI_SLOT(ExceptionCheck, 228);
_Static_assert(sizeof(jvalue) == sizeof(jlong) && _Alignof(jvalue) == _Alignof(jlong), "jvalue");
_Static_assert(sizeof(jboolean) == 1 && sizeof(jint) == 4 && sizeof(jlong) == 8, "JNI scalar widths");
#undef JNI_SLOT
#undef JNI_TABLE
