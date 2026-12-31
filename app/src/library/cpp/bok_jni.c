/* Connects net.tigr.bok.core.Native with the library, see bok.h.
 *
 * Texts are passed as UTF-8 in byte arrays, because the text functions of JNI use another
 * encoding and fail with characters outside of it. */
#include <jni.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "bok.h"

#define NATIVE(type, name) JNIEXPORT type JNICALL Java_net_tigr_bok_core_Native_##name

/* Copies an argument. A missing one becomes NULL. Returns false, with nothing to release, if
 * there is no memory or the text contains a zero byte, which would cut it off. */
static bool copy(JNIEnv *env, jbyteArray from, char **to)
{
    *to = NULL;
    if (from == NULL)
        return true;
    size_t length = (size_t)(*env)->GetArrayLength(env, from);
    char *text = malloc(length + 1);
    if (text == NULL)
        return false;
    (*env)->GetByteArrayRegion(env, from, 0, (jsize)length, (jbyte *)text);
    text[length] = 0;
    if (memchr(text, 0, length) != NULL) {
        free(text);
        return false;
    }
    *to = text;
    return true;
}

static jbyteArray bytes(JNIEnv *env, const char *text)
{
    if (text == NULL)
        return NULL;
    jsize length = (jsize)strlen(text);
    jbyteArray array = (*env)->NewByteArray(env, length);
    if (array != NULL)
        (*env)->SetByteArrayRegion(env, array, 0, length, (const jbyte *)text);
    return array;
}

/* Converts a text of the library and releases it. */
static jbyteArray result(JNIEnv *env, char *text)
{
    jbyteArray array = bytes(env, text);
    bok_free(text);
    return array;
}

struct arguments {
    char *config, *keys, *pki, *names;
};

static void release(struct arguments *a)
{
    free(a->config);
    free(a->keys);
    free(a->pki);
    free(a->names);
}

/* On an error everything is released. */
static bool take(JNIEnv *env, struct arguments *a, jbyteArray config, jbyteArray keys, jbyteArray pki,
                 jbyteArray names)
{
    *a = (struct arguments){0};
    if (copy(env, config, &a->config) && copy(env, keys, &a->keys) && copy(env, pki, &a->pki)
        && copy(env, names, &a->names))
        return true;
    release(a);
    return false;
}

NATIVE(jbyteArray, version)(JNIEnv *env, jclass class)
{
    (void)class;
    return result(env, bok_version());
}

NATIVE(jbyteArray, check)(JNIEnv *env, jclass class, jbyteArray config, jbyteArray keys, jbyteArray pki)
{
    (void)class;
    struct arguments a;
    if (!take(env, &a, config, keys, pki, NULL))
        return bytes(env, "{\"code\": \"config\", \"error\": \"config: zero byte or not enough memory\"}");
    char *text = bok_check(a.config, a.keys, a.pki);
    release(&a);
    return result(env, text);
}

/* tun_fd and names_fd are closed in every case, like in bok_start_names. */
NATIVE(jbyteArray, startNames)(JNIEnv *env, jclass class, jbyteArray config, jbyteArray keys, jbyteArray pki,
                               jbyteArray names, jint tun_fd, jint log_fd, jint names_fd)
{
    (void)class;
    struct arguments a;
    if (!take(env, &a, config, keys, pki, names)) {
        close(tun_fd);
        if (names_fd >= 0)
            close(names_fd);
        return bytes(env, "config: zero byte or not enough memory");
    }
    char *text = bok_start_names(a.config, a.keys, a.pki, a.names, tun_fd, log_fd, names_fd);
    release(&a);
    return result(env, text);
}

NATIVE(jbyteArray, names)(JNIEnv *env, jclass class, jbyteArray config, jbyteArray pki, jbyteArray names)
{
    (void)class;
    struct arguments a;
    if (!take(env, &a, config, NULL, pki, names))
        return bytes(env, "{\"code\": \"config\", \"error\": \"config: zero byte or not enough memory\"}");
    char *text = bok_names(a.config, a.pki, a.names);
    release(&a);
    return result(env, text);
}

/* The node key is always a new one. */
NATIVE(jbyteArray, enrollRequest)(JNIEnv *env, jclass class, jbyteArray name)
{
    (void)class;
    char *n;
    if (!copy(env, name, &n))
        return bytes(env, "{\"code\": \"name\", \"error\": \"name: zero byte or not enough memory\"}");
    char *text = bok_enroll_request(n, NULL);
    free(n);
    return result(env, text);
}

NATIVE(jbyteArray, enrollOpen)(JNIEnv *env, jclass class, jbyteArray state, jbyteArray reply, jbyteArray known_ca)
{
    (void)class;
    char *s = NULL, *r = NULL, *ca = NULL;
    jbyteArray answer;
    if (!copy(env, reply, &r))
        answer = bytes(env, "{\"code\": \"format\", \"error\": \"reply: zero byte or not enough memory\"}");
    else if (!copy(env, state, &s) || !copy(env, known_ca, &ca))
        answer = bytes(env, "{\"code\": \"internal\", \"error\": \"state or known_ca: zero byte or not enough memory\"}");
    else
        answer = result(env, bok_enroll_open(s, r, ca));
    free(s);
    free(r);
    free(ca);
    return answer;
}

NATIVE(jbyteArray, inviteOpen)(JNIEnv *env, jclass class, jbyteArray invitation, jboolean scanned, jbyteArray password,
    jbyteArray known_ca)
{
    (void)class;
    char *i = NULL, *p = NULL, *ca = NULL;
    jbyteArray answer;
    if (!copy(env, invitation, &i))
        answer = bytes(env, "{\"code\": \"format\", \"error\": \"invitation: zero byte or not enough memory\"}");
    else if (!copy(env, password, &p) || !copy(env, known_ca, &ca))
        answer = bytes(env, "{\"code\": \"internal\", \"error\": \"password or known_ca: zero byte or not enough memory\"}");
    else
        answer = result(env, bok_invite_open(i, scanned == JNI_TRUE, p, ca));
    free(i);
    free(p);
    free(ca);
    return answer;
}

NATIVE(jbyteArray, updateBegin)(JNIEnv *env, jclass class, jbyteArray used, jbyteArray seen, jboolean ask,
    jbyteArray problem, jbyteArray problem_with)
{
    (void)class;
    char *u = NULL, *s = NULL, *p = NULL, *w = NULL;
    jbyteArray answer;
    if (!copy(env, used, &u) || !copy(env, seen, &s) || !copy(env, problem, &p) || !copy(env, problem_with, &w))
        answer = bytes(env, "update: zero byte or not enough memory");
    else
        answer = result(env, bok_update_begin(u, s, ask == JNI_TRUE, p, w));
    free(u);
    free(s);
    free(p);
    free(w);
    return answer;
}

/* Blocks. The text can contain private keys. */
NATIVE(jbyteArray, updateWait)(JNIEnv *env, jclass class)
{
    (void)class;
    return result(env, bok_update_wait());
}

NATIVE(jbyteArray, await)(JNIEnv *env, jclass class)
{
    (void)class;
    return result(env, bok_wait());
}

NATIVE(void, stop)(JNIEnv *env, jclass class)
{
    (void)env;
    (void)class;
    bok_stop();
}

NATIVE(void, rebind)(JNIEnv *env, jclass class)
{
    (void)env;
    (void)class;
    bok_rebind();
}

NATIVE(jbyteArray, status)(JNIEnv *env, jclass class)
{
    (void)class;
    return result(env, bok_status());
}
