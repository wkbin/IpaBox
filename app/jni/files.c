// SPDX-License-Identifier: GPL-3.0-or-later
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/fs.h>
#include <sys/syscall.h>
#include <unistd.h>

JNIEXPORT jint JNICALL
Java_dev_ipabox_app_ContainerFiles_00024ImportCommit_renameNoReplace(
    JNIEnv *env, jclass type, jbyteArray source, jbyteArray target) {
    (void)type;
    jbyte *from = (*env)->GetByteArrayElements(env, source, NULL);
    if (from == NULL) return ENOMEM;
    jbyte *to = (*env)->GetByteArrayElements(env, target, NULL);
    int error = ENOMEM;
    if (to != NULL) {
        error = syscall(__NR_renameat2, AT_FDCWD, from, AT_FDCWD, to, RENAME_NOREPLACE) == 0
            ? 0 : errno;
        (*env)->ReleaseByteArrayElements(env, target, to, JNI_ABORT);
    }
    (*env)->ReleaseByteArrayElements(env, source, from, JNI_ABORT);
    return error;
}
