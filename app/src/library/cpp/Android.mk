LOCAL_PATH := $(call my-dir)
BOK := $(LOCAL_PATH)/../../../../bok/build/android

include $(CLEAR_VARS)
LOCAL_MODULE := bok
LOCAL_SRC_FILES := $(BOK)/$(TARGET_ARCH_ABI)/libbok.so
LOCAL_EXPORT_C_INCLUDES := $(BOK)
include $(PREBUILT_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := bokjni
LOCAL_SRC_FILES := bok_jni.c
LOCAL_CFLAGS := -std=c11 -Wall -Wextra -Werror
LOCAL_LDFLAGS := -Wl,--build-id=none
LOCAL_SHARED_LIBRARIES := bok
include $(BUILD_SHARED_LIBRARY)
