#ifdef __ANDROID__
#include <jni.h>
#include <stdint.h>
#include "_cgo_export.h"

JNIEXPORT void JNICALL
Java_com_example_network_NativeGateway_nativeSetNetworkHandle(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    NexlinkSetNetworkHandle((int64_t)handle);
}

JNIEXPORT jstring JNICALL
Java_com_example_network_NativeGateway_nativeStartGateway(
    JNIEnv *env,
    jobject thiz,
    jstring jPrivHex,
    jstring jPeerPubHex,
    jstring jEndpoint,
    jint listenPort,
    jstring jAllowedIPs,
    jstring jLocalIPv4,
    jstring jLocalIPv6
) {
    (void)thiz;
    const char *priv = jPrivHex ? (*env)->GetStringUTFChars(env, jPrivHex, NULL) : "";
    const char *peer = jPeerPubHex ? (*env)->GetStringUTFChars(env, jPeerPubHex, NULL) : "";
    const char *endpoint = jEndpoint ? (*env)->GetStringUTFChars(env, jEndpoint, NULL) : "";
    const char *allowed = jAllowedIPs ? (*env)->GetStringUTFChars(env, jAllowedIPs, NULL) : "";
    const char *localV4 = jLocalIPv4 ? (*env)->GetStringUTFChars(env, jLocalIPv4, NULL) : "";
    const char *localV6 = jLocalIPv6 ? (*env)->GetStringUTFChars(env, jLocalIPv6, NULL) : "";

    char *err = NexlinkStartGateway(
        (char *)priv,
        (char *)peer,
        (char *)endpoint,
        (int)listenPort,
        (char *)allowed,
        (char *)localV4,
        (char *)localV6
    );

    if (jPrivHex && priv) (*env)->ReleaseStringUTFChars(env, jPrivHex, priv);
    if (jPeerPubHex && peer) (*env)->ReleaseStringUTFChars(env, jPeerPubHex, peer);
    if (jEndpoint && endpoint) (*env)->ReleaseStringUTFChars(env, jEndpoint, endpoint);
    if (jAllowedIPs && allowed) (*env)->ReleaseStringUTFChars(env, jAllowedIPs, allowed);
    if (jLocalIPv4 && localV4) (*env)->ReleaseStringUTFChars(env, jLocalIPv4, localV4);
    if (jLocalIPv6 && localV6) (*env)->ReleaseStringUTFChars(env, jLocalIPv6, localV6);

    if (err == NULL) {
        return NULL;
    }
    jstring jErr = (*env)->NewStringUTF(env, err);
    NexlinkFreeString(err);
    return jErr;
}

JNIEXPORT jstring JNICALL
Java_com_example_network_NativeGateway_nativeUpdatePeer(
    JNIEnv *env,
    jobject thiz,
    jstring jPeerPubHex,
    jstring jEndpoint,
    jstring jAllowedIPs
) {
    (void)thiz;
    const char *peer = jPeerPubHex ? (*env)->GetStringUTFChars(env, jPeerPubHex, NULL) : "";
    const char *endpoint = jEndpoint ? (*env)->GetStringUTFChars(env, jEndpoint, NULL) : "";
    const char *allowed = jAllowedIPs ? (*env)->GetStringUTFChars(env, jAllowedIPs, NULL) : "";

    char *err = NexlinkUpdatePeer((char *)peer, (char *)endpoint, (char *)allowed);

    if (jPeerPubHex && peer) (*env)->ReleaseStringUTFChars(env, jPeerPubHex, peer);
    if (jEndpoint && endpoint) (*env)->ReleaseStringUTFChars(env, jEndpoint, endpoint);
    if (jAllowedIPs && allowed) (*env)->ReleaseStringUTFChars(env, jAllowedIPs, allowed);

    if (err == NULL) {
        return NULL;
    }
    jstring jErr = (*env)->NewStringUTF(env, err);
    NexlinkFreeString(err);
    return jErr;
}

JNIEXPORT jstring JNICALL
Java_com_example_network_NativeGateway_nativeRemovePeer(
    JNIEnv *env,
    jobject thiz,
    jstring jPeerPubHex
) {
    (void)thiz;
    const char *peer = jPeerPubHex ? (*env)->GetStringUTFChars(env, jPeerPubHex, NULL) : "";
    char *err = NexlinkRemovePeer((char *)peer);
    if (jPeerPubHex && peer) (*env)->ReleaseStringUTFChars(env, jPeerPubHex, peer);
    if (err == NULL) {
        return NULL;
    }
    jstring jErr = (*env)->NewStringUTF(env, err);
    NexlinkFreeString(err);
    return jErr;
}

JNIEXPORT void JNICALL
Java_com_example_network_NativeGateway_nativeStopGateway(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    NexlinkStopGateway();
}

JNIEXPORT jlongArray JNICALL
Java_com_example_network_NativeGateway_nativeGetStats(JNIEnv *env, jobject thiz) {
    (void)thiz;
    uint64_t rx = 0, tx = 0;
    int64_t flows = 0;
    int running = 0;
    NexlinkGetStats(&rx, &tx, &flows, &running);

    jlong vals[4] = {(jlong)rx, (jlong)tx, (jlong)flows, (jlong)running};
    jlongArray arr = (*env)->NewLongArray(env, 4);
    if (arr != NULL) {
        (*env)->SetLongArrayRegion(env, arr, 0, 4, vals);
    }
    return arr;
}

JNIEXPORT jstring JNICALL
Java_com_example_network_NativeGateway_nativeRunSelfTest(JNIEnv *env, jobject thiz) {
    (void)thiz;
    char *res = NexlinkRunSelfTest();
    if (res == NULL) {
        return (*env)->NewStringUTF(env, "ERR: null result");
    }
    jstring jRes = (*env)->NewStringUTF(env, res);
    NexlinkFreeString(res);
    return jRes;
}
#endif
