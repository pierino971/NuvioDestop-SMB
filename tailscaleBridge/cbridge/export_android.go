//go:build android

package main

/*
#include <jni.h>
#include <stdlib.h>

static const char* nuvio_jni_get_utf(JNIEnv* env, jstring s) {
    return s ? (*env)->GetStringUTFChars(env, s, NULL) : NULL;
}

static void nuvio_jni_release_utf(JNIEnv* env, jstring s, const char* c) {
    if (s && c) {
        (*env)->ReleaseStringUTFChars(env, s, c);
    }
}

static jstring nuvio_jni_new_string(JNIEnv* env, const char* c) {
    return (*env)->NewStringUTF(env, c ? c : "");
}
*/
import "C"

import "unsafe"

//export Java_com_nuvio_app_features_servers_tailscale_AndroidTailscaleNativeBridge_nativeStart
func Java_com_nuvio_app_features_servers_tailscale_AndroidTailscaleNativeBridge_nativeStart(
	env *C.JNIEnv,
	thiz C.jobject,
	stateDir C.jstring,
) C.jstring {
	_ = thiz
	cDir := C.nuvio_jni_get_utf(env, stateDir)
	dir := ""
	if cDir != nil {
		dir = C.GoString(cDir)
		C.nuvio_jni_release_utf(env, stateDir, cDir)
	}
	result, err := startBridgeGo(dir)
	if err != nil {
		result = "ERR|" + err.Error()
	}
	cResult := C.CString(result)
	defer C.free(unsafe.Pointer(cResult))
	return C.nuvio_jni_new_string(env, cResult)
}

//export Java_com_nuvio_app_features_servers_tailscale_AndroidTailscaleNativeBridge_nativeStop
func Java_com_nuvio_app_features_servers_tailscale_AndroidTailscaleNativeBridge_nativeStop(
	env *C.JNIEnv,
	thiz C.jobject,
) {
	_ = env
	_ = thiz
	stopBridgeGo()
}
