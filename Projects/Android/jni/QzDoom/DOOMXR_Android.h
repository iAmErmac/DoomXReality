#pragma once

#include <android/native_window.h>
#include <jni.h>

ANativeWindow* DOOMXR_GetNativeWindow();
JavaVM* DOOMXR_GetJavaVm();
jobject DOOMXR_GetActivityObject();
