#pragma once
// Compile-time check only: the Rust JNI field offsets are guaranteed by
// JNI 1.4; assert against the actual JDK/NDK header on each build target.
#include <jni.h>
#include <stddef.h>

#ifdef __ANDROID__
#define JNI_TABLE JNINativeInterface
#else
#define JNI_TABLE JNINativeInterface_
#endif
#define JNI_SLOT(name, index) _Static_assert(offsetof(struct JNI_TABLE, name) == (index) * sizeof(void *), #name)
JNI_SLOT(FindClass, 6);
JNI_SLOT(Throw, 13);
JNI_SLOT(ThrowNew, 14);
JNI_SLOT(ExceptionOccurred, 15);
JNI_SLOT(ExceptionClear, 17);
JNI_SLOT(PushLocalFrame, 19);
JNI_SLOT(PopLocalFrame, 20);
JNI_SLOT(DeleteLocalRef, 23);
JNI_SLOT(IsSameObject, 24);
JNI_SLOT(NewObjectA, 30);
JNI_SLOT(GetObjectClass, 31);
JNI_SLOT(IsInstanceOf, 32);
JNI_SLOT(GetMethodID, 33);
JNI_SLOT(CallObjectMethodA, 36);
JNI_SLOT(CallBooleanMethodA, 39);
JNI_SLOT(CallIntMethodA, 51);
JNI_SLOT(CallLongMethodA, 54);
JNI_SLOT(CallVoidMethodA, 63);
JNI_SLOT(GetFieldID, 94);
JNI_SLOT(GetObjectField, 95);
JNI_SLOT(GetIntField, 100);
JNI_SLOT(SetObjectField, 104);
JNI_SLOT(SetIntField, 109);
JNI_SLOT(GetStaticMethodID, 113);
JNI_SLOT(CallStaticObjectMethodA, 116);
JNI_SLOT(CallStaticBooleanMethodA, 119);
JNI_SLOT(CallStaticVoidMethodA, 143);
JNI_SLOT(NewString, 163);
JNI_SLOT(GetStringLength, 164);
JNI_SLOT(GetStringChars, 165);
JNI_SLOT(ReleaseStringChars, 166);
JNI_SLOT(GetArrayLength, 171);
JNI_SLOT(GetObjectArrayElement, 173);
JNI_SLOT(NewByteArray, 176);
JNI_SLOT(NewIntArray, 179);
JNI_SLOT(NewLongArray, 180);
JNI_SLOT(NewFloatArray, 181);
JNI_SLOT(GetIntArrayElements, 187);
JNI_SLOT(GetDoubleArrayElements, 190);
JNI_SLOT(ReleaseIntArrayElements, 195);
JNI_SLOT(ReleaseDoubleArrayElements, 198);
JNI_SLOT(GetByteArrayRegion, 200);
JNI_SLOT(GetIntArrayRegion, 203);
JNI_SLOT(GetLongArrayRegion, 204);
JNI_SLOT(GetFloatArrayRegion, 205);
JNI_SLOT(SetByteArrayRegion, 208);
JNI_SLOT(SetIntArrayRegion, 211);
JNI_SLOT(SetLongArrayRegion, 212);
JNI_SLOT(SetFloatArrayRegion, 213);
JNI_SLOT(GetStringRegion, 220);
JNI_SLOT(GetPrimitiveArrayCritical, 222);
JNI_SLOT(ReleasePrimitiveArrayCritical, 223);
JNI_SLOT(ExceptionCheck, 228);
JNI_SLOT(GetDirectBufferAddress, 230);
JNI_SLOT(GetDirectBufferCapacity, 231);
_Static_assert(sizeof(jvalue) == sizeof(jlong) && _Alignof(jvalue) == _Alignof(jlong), "jvalue");
_Static_assert(sizeof(jboolean) == 1 && sizeof(jint) == 4 && sizeof(jlong) == 8 && sizeof(jdouble) == 8, "JNI scalar widths");
#undef JNI_SLOT
#undef JNI_TABLE
