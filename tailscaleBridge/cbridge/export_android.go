//go:build android

package main

/*
#include <jni.h>
#include <stdlib.h>

extern char* nuvio_tsbridge_start(char* state_dir);
extern void nuvio_tsbridge_stop(void);
extern void nuvio_tsbridge_free_string(char* str);

static jstring call_nuvio_tsbridge_start(JNIEnv* env, jstring jstate_dir) {
    const char* raw_dir = jstate_dir ? (*env)->GetStringUTFChars(env, jstate_dir, NULL) : NULL;
    char* res = nuvio_tsbridge_start((char*)raw_dir);
    if (jstate_dir && raw_dir) {
        (*env)->ReleaseStringUTFChars(env, jstate_dir, raw_dir);
    }
    if (!res) {
        return (*env)->NewStringUTF(env, "");
    }
    jstring out = (*env)->NewStringUTF(env, res);
    nuvio_tsbridge_free_string(res);
    return out;
}
*/
import "C"

//export Java_com_nuvio_app_features_servers_tailscale_AndroidTailscaleNativeBridge_nativeStart
func Java_com_nuvio_app_features_servers_tailscale_AndroidTailscaleNativeBridge_nativeStart(
	env *C.JNIEnv,
	_ C.jobject,
	stateDir C.jstring,
) C.jstring {
	return C.call_nuvio_tsbridge_start(env, stateDir)
}

//export Java_com_nuvio_app_features_servers_tailscale_AndroidTailscaleNativeBridge_nativeStop
func Java_com_nuvio_app_features_servers_tailscale_AndroidTailscaleNativeBridge_nativeStop(
	_ *C.JNIEnv,
	_ C.jobject,
) {
	C.nuvio_tsbridge_stop()
}
