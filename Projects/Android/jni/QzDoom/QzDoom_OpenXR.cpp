#include <stdio.h>
#include <ctype.h>
#include <stdlib.h>
#include <time.h>
#include <unistd.h>
#include <pthread.h>
#include <string.h>
#include <sys/prctl.h>					// for prctl( PR_SET_NAME )
#include <android/log.h>
#include <android/native_window_jni.h>	// for native window JNI
#include <android/input.h>
#include <atomic>

#include "m_argv.h"
#include "cmdlib.h"
#include "argtable3.h"
#include "common/engine/d_eventbase.h"
#include "common/utility/utf8.h"
#include "DOOMXR_Android.h"
#include "VrInput.h"
#include "hw_vrmodes.h"


//#define ENABLE_GL_DEBUG
#define ENABLE_GL_DEBUG_VERBOSE 1

//Let's go to the maximum!
extern int NUM_MULTI_SAMPLES;
extern int REFRESH	         ;
extern float SS_MULTIPLIER    ;


/* global arg_xxx structs */
struct arg_dbl *ss;
struct arg_int *cpu;
struct arg_int *gpu;
struct arg_int *msaa;
struct arg_int *refresh;
struct arg_end *end;

char **argv;
int argc=0;


//Define all variables here that were externs in the VrCommon.h
bool doomxr_initialised;
long long global_time;
float playerYaw;
bool resetDoomYaw;
bool resetPreviousPitch;
float doomYaw;
float previousPitch;
vec3_t worldPosition;
vec3_t hmdPosition;
vec3_t hmdorientation;
vec3_t positionDeltaThisFrame;
vec3_t weaponangles;
vec3_t weaponoffset;
bool weaponStabilised;

vec3_t offhandangles;
vec3_t offhandoffset;
bool player_moving;
bool shutdown;
bool ready_teleport;
bool trigger_teleport;
bool cinemamode;
bool vrApplyingHmdYaw;

//This is now controlled by the engine
static bool useVirtualScreen = false;

static bool hasIWADs = false;
static bool hasLauncher = false;

extern const char* M_GetActiveProfile();
EXTERN_CVAR(Bool, vr_meta_keyboard);

// The command line arguments.
FArgs *Args;

/*
================================================================================

DoomXR mobile wrapper bridge

================================================================================
*/

void DOOMXR_setUseScreenLayer(bool use)
{
	useVirtualScreen = use;
	if (!use)
	{
		DOOMXR_HideTextInput();
	}
}

void QzDoom_setUseScreenLayer(bool use)
{
	DOOMXR_setUseScreenLayer(use);
}

int DOOMXR_SetRefreshRate(int refreshRate)
{
	const auto* vrmode = VRMode::GetVRModeCached(true);
	if (vrmode == nullptr || !vrmode->IsVR())
	{
		return 0;
	}

	vrmode->ApplyRefreshRate();
	return 0;
}

int QzDoom_SetRefreshRate(int refreshRate)
{
	return DOOMXR_SetRefreshRate(refreshRate);
}

void DOOMXR_GetScreenRes(uint32_t *width, uint32_t *height)
{
	uint32_t outWidth = 1680;
	uint32_t outHeight = 1680;

	if (const auto* vrmode = VRMode::GetVRModeCached(true); vrmode != nullptr)
	{
		int recommendedWidth = 0;
		int recommendedHeight = 0;
		if (vrmode->GetRecommendedRenderSize(recommendedWidth, recommendedHeight) &&
			recommendedWidth > 0 && recommendedHeight > 0)
		{
			outWidth = (uint32_t)recommendedWidth;
			outHeight = (uint32_t)recommendedHeight;
		}
	}

	if (ANativeWindow* nativeWindow = DOOMXR_GetNativeWindow(); nativeWindow != nullptr)
	{
		const int nativeWidth = ANativeWindow_getWidth(nativeWindow);
		const int nativeHeight = ANativeWindow_getHeight(nativeWindow);
		if (nativeWidth > 0 && nativeHeight > 0)
		{
			outWidth = (uint32_t)nativeWidth;
			outHeight = (uint32_t)nativeHeight;
		}
	}

	*width = outWidth;
	*height = outHeight;
}

void QzDoom_GetScreenRes(uint32_t *width, uint32_t *height)
{
	DOOMXR_GetScreenRes(width, height);
}

bool VR_UseScreenLayer()
{
	return useVirtualScreen || cinemamode;
}

float VR_GetScreenLayerDistance()
{
	return 4.0f;
}

static void UnEscapeQuotes( char *arg )
{
	char *last = NULL;
	while( *arg ) {
		if( *arg == '"' && *last == '\\' ) {
			char *c_curr = arg;
			char *c_last = last;
			while( *c_curr ) {
				*c_last = *c_curr;
				c_last = c_curr;
				c_curr++;
			}
			*c_last = '\0';
		}
		last = arg;
		arg++;
	}
}

static int ParseCommandLine(char *cmdline, char **argv)
{
	char *bufp;
	char *lastp = NULL;
	int argc, last_argc;
	argc = last_argc = 0;
	for ( bufp = cmdline; *bufp; ) {
		while ( isspace(*bufp) ) {
			++bufp;
		}
		if ( *bufp == '"' ) {
			++bufp;
			if ( *bufp ) {
				if ( argv ) {
					argv[argc] = bufp;
				}
				++argc;
			}
			while ( *bufp && ( *bufp != '"' || *lastp == '\\' ) ) {
				lastp = bufp;
				++bufp;
			}
		} else {
			if ( *bufp ) {
				if ( argv ) {
					argv[argc] = bufp;
				}
				++argc;
			}
			while ( *bufp && ! isspace(*bufp) ) {
				++bufp;
			}
		}
		if ( *bufp ) {
			if ( argv ) {
				*bufp = '\0';
			}
			++bufp;
		}
		if( argv && last_argc != argc ) {
			UnEscapeQuotes( argv[last_argc] );
		}
		last_argc = argc;
	}
	if ( argv ) {
		argv[argc] = NULL;
	}
	return(argc);
}


void VR_SetHMDOrientation(float pitch, float yaw, float roll)
{
	VectorSet(hmdorientation, pitch, yaw, roll);

	if (!VR_UseScreenLayer())
    {
    	playerYaw = yaw;
	}
}

void VR_SetHMDPosition(float x, float y, float z )
{
 	VectorSet(hmdPosition, x, y, z);

    positionDeltaThisFrame[0] = (worldPosition[0] - x);
    positionDeltaThisFrame[1] = (worldPosition[1] - y);
    positionDeltaThisFrame[2] = (worldPosition[2] - z);

    worldPosition[0] = x;
    worldPosition[1] = y;
    worldPosition[2] = z;
}

void VR_GetMove(float *joy_forward, float *joy_side, float *hmd_forward, float *hmd_side, float *up,
				float *yaw, float *pitch, float *roll)
{
    *joy_forward = remote_movementForward;
    *hmd_forward = positional_movementForward;
    *up = remote_movementUp;
    *joy_side = remote_movementSideways;
    *hmd_side = positional_movementSideways;
	*yaw = cinemamode ? cinemamodeYaw : hmdorientation[YAW] + snapTurn;
	*pitch = cinemamode ? cinemamodePitch : hmdorientation[PITCH];
	*roll = cinemamode ? 0.0f : hmdorientation[ROLL];
}

void VR_DoomMain(int argc, char** argv);

void VR_Init()
{
	//Initialise all our variables
	playerYaw = 0.0f;
    resetDoomYaw = true;
	resetPreviousPitch = true;
	remote_movementSideways = 0.0f;
	remote_movementForward = 0.0f;
	remote_movementUp = 0.0f;
	positional_movementSideways = 0.0f;
	positional_movementForward = 0.0f;
	snapTurn = 0.0f;
	cinemamodeYaw = 0.0f;
	cinemamodePitch = 0.0f;

	//init randomiser
	srand(time(NULL));

	shutdown = false;
    ready_teleport = false;
    trigger_teleport = false;

	cinemamode = false;

	if (progdir.IsNotEmpty())
	{
		chdir(progdir.GetChars());
	}
	else
	{
		chdir("/sdcard/doomxr");
	}
}

void * AppThreadFunction(void * parm ) {
	gAppThread = (ovrAppThread *) parm;

	java.Vm = gAppThread->JavaVm;
	java.Vm->AttachCurrentThread(&java.Env, NULL);
	java.ActivityObject = gAppThread->ActivityObject;

	jclass cls = java.Env->GetObjectClass(java.ActivityObject);

	// Note that AttachCurrentThread will reset the thread name.
	prctl(PR_SET_NAME, (long) "AppThreadFunction", 0, 0, 0);

	//Set device defaults
	if (SS_MULTIPLIER == 0.0f)
	{
		//GB Override as refresh is now 72 by default as we decided a higher res is better as 90hz has stutters
		SS_MULTIPLIER = 1.25f;
	}
	else if (SS_MULTIPLIER > 1.5f)
	{
		SS_MULTIPLIER = 1.5f;
	}

	gAppState.MainThreadTid = gettid();

	VR_Init();

	if (hasIWADs)
	{
		//Should now be all set up and ready - start the Doom main loop
		ALOGV("Entering VR_DoomMain with argc=%d hasLauncher=%d", argc, hasLauncher ? 1 : 0);
		VR_DoomMain(argc, argv);
		ALOGV("VR_DoomMain returned; shutdown=%d", shutdown ? 1 : 0);
	}
	else
	{
		ALOGE("Skipping VR_DoomMain because no IWADs were detected. hasLauncher=%d", hasLauncher ? 1 : 0);
	}

	//Ask Java to shut down
    VR_Shutdown();

	return NULL;
}

//All the stuff we want to do each frame specifically for this game
void VR_FrameSetup()
{

}

bool VR_GetVRProjection(int eye, float zNear, float zFar, float* projection)
{
    if (strstr(gAppState.OpenXRHMD, "pico") != NULL)
    {
            XrMatrix4x4f_CreateProjectionFov(
                &(gAppState.ProjectionMatrices[eye]), GRAPHICS_VULKAN,
                gAppState.Projections[eye].fov, zNear, zFar);
    }

    if (strstr(gAppState.OpenXRHMD, "meta") != NULL)
    {
        XrFovf fov = {};
        for (int eye = 0; eye < ovrMaxNumEyes; eye++)
        {
            fov.angleLeft += gAppState.Projections[eye].fov.angleLeft / 2.0f;
            fov.angleRight += gAppState.Projections[eye].fov.angleRight / 2.0f;
            fov.angleUp += gAppState.Projections[eye].fov.angleUp / 2.0f;
            fov.angleDown += gAppState.Projections[eye].fov.angleDown / 2.0f;
        }
        XrMatrix4x4f_CreateProjectionFov(
                &(gAppState.ProjectionMatrices[eye]), GRAPHICS_VULKAN,
                fov, zNear, zFar);
    }

	memcpy(projection, gAppState.ProjectionMatrices[eye].m, 16 * sizeof(float));
	return true;
}


extern "C" {
void jni_haptic_event(const char *event, int position, int intensity, float angle, float yHeight);
void jni_haptic_updateevent(const char *event, int intensity, float angle);
void jni_haptic_stopevent(const char *event);
void jni_haptic_endframe();
void jni_haptic_enable();
void jni_haptic_disable();
};

void VR_ExternalHapticEvent(const char* event, int position, int flags, int intensity, float angle, float yHeight )
{
	jni_haptic_event(event, position, intensity, angle, yHeight);
}

void VR_HapticStopEvent(const char* event)
{
	jni_haptic_stopevent(event);
}

void VR_HapticEnable()
{
	static bool firstTime = true;
	if (firstTime) {
		jni_haptic_enable();
		firstTime = false;
		jni_haptic_event("fire_pistol", 0, 100, 0, 0);
	}
}

void VR_HapticDisable()
{
	jni_haptic_disable();
}

void VR_HapticEvent(const char* event, int position, int intensity, float angle, float yHeight )
{
    static char buffer[256];

    memset(buffer, 0, 256);
    for(int i = 0; event[i]; i++)
    {
        buffer[i] = tolower(event[i]);
    }

    jni_haptic_event(buffer, position, intensity, angle, yHeight);
}

void DOOMXR_Vibrate(float duration, int channel, float intensity )
{
	const auto* vrmode = VRMode::GetVRModeCached(true);
	if (vrmode != nullptr)
	{
		vrmode->Vibrate(duration, channel, intensity);
	}
}

void QzDoom_Vibrate(float duration, int channel, float intensity )
{
	DOOMXR_Vibrate(duration, channel, intensity);
}

void VR_HandleControllerInput() {
	TBXR_UpdateControllers();

    //Call additional control schemes here
    switch (vr_control_scheme)
    {
            case RIGHT_HANDED_DEFAULT:
    	        HandleInput_Default(vr_control_scheme,
    	                &rightTrackedRemoteState_new, &rightTrackedRemoteState_old, &rightRemoteTracking_new,
                                &leftTrackedRemoteState_new, &leftTrackedRemoteState_old, &leftRemoteTracking_new,
                                xrButton_A, xrButton_B, xrButton_X, xrButton_Y);
                    break;
            case LEFT_HANDED_DEFAULT:
			case LEFT_HANDED_ALT:
	            HandleInput_Default(vr_control_scheme,
	                                &leftTrackedRemoteState_new, &leftTrackedRemoteState_old, &leftRemoteTracking_new,
                                        &rightTrackedRemoteState_new, &rightTrackedRemoteState_old, &rightRemoteTracking_new,
                                        xrButton_X, xrButton_Y, xrButton_A, xrButton_B);
                    break;
    }
}

/*
================================================================================

Activity lifecycle

================================================================================
*/

jmethodID android_shutdown;
jmethodID android_reload;
jmethodID android_showTextInput;
jmethodID android_hideTextInput;
static JavaVM *jVM;
static jobject jniCallbackObj=0;
static std::atomic<bool> gOpenMenuRequested{false};
static std::atomic<bool> gMetaKeyboardEnabled{false};
static std::atomic<bool> gTextInputActive{false};
static bool DOOMXR_AttachEnv(JNIEnv** outEnv);

JavaVM* DOOMXR_GetJavaVm()
{
	return jVM != nullptr ? jVM : java.Vm;
}

jobject DOOMXR_GetActivityObject()
{
	return java.ActivityObject != nullptr ? java.ActivityObject : jniCallbackObj;
}

static bool IsMetaKeyboardPopupEnabled()
{
	return gMetaKeyboardEnabled.load() && !!vr_meta_keyboard;
}

void DOOMXR_ShowTextInput()
{
	JNIEnv *env = nullptr;
	if (!IsMetaKeyboardPopupEnabled() || !DOOMXR_AttachEnv(&env) || jniCallbackObj == 0 || android_showTextInput == nullptr)
	{
		return;
	}

	env->CallVoidMethod(jniCallbackObj, android_showTextInput);
}

void DOOMXR_HideTextInput()
{
	JNIEnv *env = nullptr;
	if (!DOOMXR_AttachEnv(&env) || jniCallbackObj == 0 || android_hideTextInput == nullptr)
	{
		return;
	}

	env->CallVoidMethod(jniCallbackObj, android_hideTextInput);
}

void DOOMXR_SetMetaKeyboardEnabled(bool enabled)
{
	gMetaKeyboardEnabled.store(enabled);
	if (!enabled)
	{
		gTextInputActive.store(false);
		DOOMXR_HideTextInput();
	}
}

bool DOOMXR_IsMetaKeyboardEnabled()
{
	return gMetaKeyboardEnabled.load();
}

void DOOMXR_SetTextInputActive(bool active)
{
	const bool popupActive = active && IsMetaKeyboardPopupEnabled();
	const bool wasActive = gTextInputActive.exchange(popupActive);
	if (popupActive && !wasActive)
	{
		DOOMXR_ShowTextInput();
	}
	else if (!popupActive && wasActive)
	{
		DOOMXR_HideTextInput();
	}
}

bool DOOMXR_IsTextInputActive()
{
	return IsMetaKeyboardPopupEnabled() && gTextInputActive.load();
}

void DOOMXR_RequestOpenMenu()
{
	gOpenMenuRequested.store(true);
}

bool DOOMXR_ConsumeOpenMenuRequest()
{
	return gOpenMenuRequested.exchange(false);
}

static void PostGuiText(const char* text)
{
	if (text == nullptr || *text == '\0')
	{
		return;
	}

	const uint8_t* cursor = reinterpret_cast<const uint8_t*>(text);
	while (auto chr = GetCharFromString(cursor))
	{
		event_t ev = {};
		ev.type = EV_GUI_Event;
		ev.subtype = EV_GUI_Char;
		ev.data1 = chr;
		D_PostEvent(&ev);
	}
}

static void PostGuiKey(int key)
{
	event_t ev = {};
	ev.type = EV_GUI_Event;
	ev.subtype = EV_GUI_KeyDown;
	ev.data1 = key;
	D_PostEvent(&ev);
}

static bool DOOMXR_AttachEnv(JNIEnv** outEnv)
{
	if (jVM == nullptr || outEnv == nullptr)
	{
		return false;
	}

	if (jVM->GetEnv((void**)outEnv, JNI_VERSION_1_4) < 0)
	{
		jVM->AttachCurrentThread(outEnv, NULL);
	}

	return *outEnv != nullptr;
}

void jni_shutdown()
{
	ALOGV("Calling: jni_shutdown");
	JNIEnv *env = nullptr;
	if (!DOOMXR_AttachEnv(&env) || jniCallbackObj == 0 || android_shutdown == nullptr)
	{
		ALOGE("Skipping jni_shutdown because callback is not ready (obj=%p method=%p)", jniCallbackObj, android_shutdown);
		return;
	}
	env->CallVoidMethod(jniCallbackObj, android_shutdown);
}

void VR_Shutdown()
{
	jni_shutdown();
}

void jni_reload(const char* profile)
{
	ALOGV("Calling: jni_reload");
	JNIEnv *env = nullptr;
	if (!DOOMXR_AttachEnv(&env) || jniCallbackObj == 0 || android_reload == nullptr)
	{
		ALOGE("Skipping jni_reload because callback is not ready (obj=%p method=%p)", jniCallbackObj, android_reload);
		return;
	}
	jstring jprofile = env->NewStringUTF(profile);
	env->CallVoidMethod(jniCallbackObj, android_reload, jprofile);
	env->DeleteLocalRef(jprofile);
}


void DOOMXR_Restart()
{
	const char* profile = M_GetActiveProfile();
	//Ask Java to restart the app
	jni_reload(profile);
}

void QzDoom_Restart()
{
	DOOMXR_Restart();
}


jmethodID android_haptic_event;
jmethodID android_haptic_stopevent;
jmethodID android_haptic_enable;
jmethodID android_haptic_disable;

void jni_haptic_event(const char* event, int position, int intensity, float angle, float yHeight)
{
	JNIEnv *env = nullptr;
	if (!DOOMXR_AttachEnv(&env) || jniCallbackObj == 0 || android_haptic_event == nullptr)
	{
		return;
	}

	jstring StringArg1 = env->NewStringUTF(event);
	env->CallVoidMethod(jniCallbackObj, android_haptic_event, StringArg1, position, intensity, angle, yHeight);
	env->DeleteLocalRef(StringArg1);
}

void jni_haptic_stopevent(const char* event)
{
	ALOGV("Calling: jni_haptic_stopevent");
	JNIEnv *env = nullptr;
	if (!DOOMXR_AttachEnv(&env) || jniCallbackObj == 0 || android_haptic_stopevent == nullptr)
	{
		return;
	}

	jstring StringArg1 = env->NewStringUTF(event);
	env->CallVoidMethod(jniCallbackObj, android_haptic_stopevent, StringArg1);
	env->DeleteLocalRef(StringArg1);
}


void jni_haptic_enable()
{
	ALOGV("Calling: jni_haptic_enable");
	JNIEnv *env = nullptr;
	if (!DOOMXR_AttachEnv(&env) || jniCallbackObj == 0 || android_haptic_enable == nullptr)
	{
		return;
	}

	env->CallVoidMethod(jniCallbackObj, android_haptic_enable);
}

void jni_haptic_disable()
{
	ALOGV("Calling: jni_haptic_disable");
	JNIEnv *env = nullptr;
	if (!DOOMXR_AttachEnv(&env) || jniCallbackObj == 0 || android_haptic_disable == nullptr)
	{
		return;
	}

	env->CallVoidMethod(jniCallbackObj, android_haptic_disable);
}

extern "C" {

jint JNI_OnLoad(JavaVM* vm, void* reserved)
{
	JNIEnv *env;
    jVM = vm;
	if(vm->GetEnv((void**) &env, JNI_VERSION_1_4) != JNI_OK)
	{
		ALOGE("Failed JNI_OnLoad");
		return JNI_ERR;
	}

	return JNI_VERSION_1_4;
}

JNIEXPORT jlong JNICALL Java_com_ermac_doomxr_GLES3JNILib_onCreate( JNIEnv * env, jclass activityClass, jobject activity,
																		jobject surface, jstring commandLineParams, jboolean jHasIWADs, jboolean jHasLauncher)
{
	ALOGV( "    GLES3JNILib::onCreate()" );

	/* the global arg_xxx structs are initialised within the argtable */
	void *argtable[] = {
			ss    = arg_dbl0("s", "supersampling", "<double>", "super sampling value (default: Q1: 1.2, Q2: 1.35)"),
            cpu   = arg_int0("c", "cpu", "<int>", "CPU perf index 1-4 (default: 2)"),
            gpu   = arg_int0("g", "gpu", "<int>", "GPU perf index 1-4 (default: 3)"),
            msaa  = arg_int0("m", "msaa", "<int>", "MSAA (default: 1)"),
            refresh  = arg_int0("r", "refresh", "<int>", "Refresh Rate (default: Q1: 72, Q2: 72)"),
            end   = arg_end(20)
	};

	hasIWADs = jHasIWADs != 0;
	hasLauncher = jHasLauncher != 0;

	jboolean iscopy;
	const char *arg = env->GetStringUTFChars(commandLineParams, &iscopy);

	char *cmdLine = NULL;
	if (arg && strlen(arg))
	{
		cmdLine = strdup(arg);
	}

	env->ReleaseStringUTFChars(commandLineParams, arg);

	ALOGV("Command line %s", cmdLine);
	argv = (char**)malloc(sizeof(char*) * 255);
	argc = ParseCommandLine(strdup(cmdLine), argv);

	/* verify the argtable[] entries were allocated sucessfully */
	if (arg_nullcheck(argtable) == 0) {
		/* Parse the command line as defined by argtable[] */
		arg_parse(argc, argv, argtable);

        if (ss->count > 0 && ss->dval[0] > 0.0)
        {
            SS_MULTIPLIER = ss->dval[0];
        }

        if (msaa->count > 0 && msaa->ival[0] > 0 && msaa->ival[0] < 10)
        {
            NUM_MULTI_SAMPLES = msaa->ival[0];
        }

        if (refresh->count > 0 && refresh->ival[0] > 0 && refresh->ival[0] <= 120)
        {
            REFRESH = refresh->ival[0];
        }
	}

	ovrAppThread * appThread = (ovrAppThread *) malloc( sizeof( ovrAppThread ) );
	ovrAppThread_Create( appThread, env, activity, activityClass );

	if (surface != NULL)
	{
		ANativeWindow * seedNativeWindow = ANativeWindow_fromSurface( env, surface );
		if ( seedNativeWindow != NULL )
		{
			ALOGV( "        Seed NativeWindow = ANativeWindow_fromSurface( env, surface ) during onCreate" );
			appThread->NativeWindow = seedNativeWindow;
		}
	}

	surfaceMessageQueue_Enable(&appThread->MessageQueue, true);
	srufaceMessage message;
	surfaceMessage_Init(&message, MESSAGE_ON_CREATE, MQ_WAIT_NONE);
	surfaceMessageQueue_PostMessage(&appThread->MessageQueue, &message);

	if (appThread->NativeWindow != NULL)
	{
		surfaceMessage_Init(&message, MESSAGE_ON_SURFACE_CREATED, MQ_WAIT_NONE);
		surfaceMessage_SetPointerParm(&message, 0, appThread->NativeWindow);
		surfaceMessageQueue_PostMessage(&appThread->MessageQueue, &message);
	}

	return (jlong)((size_t)appThread);
}


JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_onStart( JNIEnv * env, jobject obj, jlong handle, jobject obj1)
{
	ALOGV( "    GLES3JNILib::onStart()" );


	jniCallbackObj = (jobject)env->NewGlobalRef( obj1);
	jclass callbackClass = env->GetObjectClass( jniCallbackObj);

	android_shutdown = env->GetMethodID(callbackClass,"shutdown","()V");
	android_reload = env->GetMethodID(callbackClass,"reload","(Ljava/lang/String;)V");
	android_showTextInput = env->GetMethodID(callbackClass, "showTextInput", "()V");
	android_hideTextInput = env->GetMethodID(callbackClass, "hideTextInput", "()V");
	android_haptic_event = env->GetMethodID(callbackClass, "haptic_event", "(Ljava/lang/String;IIFF)V");
	android_haptic_stopevent = env->GetMethodID(callbackClass, "haptic_stopevent", "(Ljava/lang/String;)V");
	android_haptic_enable = env->GetMethodID(callbackClass, "haptic_enable", "()V");
	android_haptic_disable = env->GetMethodID(callbackClass, "haptic_disable", "()V");

	ovrAppThread * appThread = (ovrAppThread *)((size_t)handle);
	srufaceMessage message;
	surfaceMessage_Init(&message, MESSAGE_ON_START, MQ_WAIT_NONE);
	surfaceMessageQueue_PostMessage(&appThread->MessageQueue, &message);
}

JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_onResume( JNIEnv * env, jobject obj, jlong handle )
{
	ALOGV( "    GLES3JNILib::onResume()" );
	ovrAppThread * appThread = (ovrAppThread *)((size_t)handle);
	srufaceMessage message;
	surfaceMessage_Init(&message, MESSAGE_ON_RESUME, MQ_WAIT_NONE);
	surfaceMessageQueue_PostMessage(&appThread->MessageQueue, &message);
}

JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_onPause( JNIEnv * env, jobject obj, jlong handle )
{
	ALOGV( "    GLES3JNILib::onPause()" );
	ovrAppThread * appThread = (ovrAppThread *)((size_t)handle);
	srufaceMessage message;
	surfaceMessage_Init(&message, MESSAGE_ON_PAUSE, MQ_WAIT_NONE);
	surfaceMessageQueue_PostMessage(&appThread->MessageQueue, &message);
}

JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_onStop( JNIEnv * env, jobject obj, jlong handle )
{
	ALOGV( "    GLES3JNILib::onStop()" );
	ovrAppThread * appThread = (ovrAppThread *)((size_t)handle);
	srufaceMessage message;
	surfaceMessage_Init(&message, MESSAGE_ON_STOP, MQ_WAIT_NONE);
	surfaceMessageQueue_PostMessage(&appThread->MessageQueue, &message);
}

	JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_requestMenuOpen( JNIEnv * env, jobject obj, jlong handle )
	{
		ALOGV( "    GLES3JNILib::requestMenuOpen()" );
		gOpenMenuRequested.store(true);
	}

	JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_setMetaKeyboardEnabled(JNIEnv*, jclass, jboolean enabled)
	{
		DOOMXR_SetMetaKeyboardEnabled(enabled != 0);
	}

	JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_onTextInput(JNIEnv* env, jobject obj, jlong handle, jstring text)
	{
	if (env == nullptr || text == nullptr)
	{
		return;
	}

	const char* utfText = env->GetStringUTFChars(text, nullptr);
	if (utfText == nullptr)
	{
		return;
	}

	PostGuiText(utfText);
	env->ReleaseStringUTFChars(text, utfText);
}

JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_onTextKey(JNIEnv*, jobject, jlong handle, jint key)
{
	PostGuiKey(static_cast<int>(key));
}

JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_onDestroy( JNIEnv * env, jobject obj, jlong handle )
{
	ALOGV( "    GLES3JNILib::onDestroy()" );
	ovrAppThread * appThread = (ovrAppThread *)((size_t)handle);
	srufaceMessage message;
	surfaceMessage_Init(&message, MESSAGE_ON_DESTROY, MQ_WAIT_PROCESSED);
	surfaceMessageQueue_PostMessage(&appThread->MessageQueue, &message);
	surfaceMessageQueue_Enable(&appThread->MessageQueue, false);

	ovrAppThread_Destroy( appThread, env );
	free( appThread );
}

/*
================================================================================

Surface lifecycle

================================================================================
*/

JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_onSurfaceCreated( JNIEnv * env, jobject obj, jlong handle, jobject surface )
{
	ALOGV( "    GLES3JNILib::onSurfaceCreated()" );
	ovrAppThread * appThread = (ovrAppThread *)((size_t)handle);

	ANativeWindow * newNativeWindow = ANativeWindow_fromSurface( env, surface );
	if ( ANativeWindow_getWidth( newNativeWindow ) < ANativeWindow_getHeight( newNativeWindow ) )
	{
		// An app that is relaunched after pressing the home button gets an initial surface with
		// the wrong orientation even though android:screenOrientation="landscape" is set in the
		// manifest. The choreographer callback will also never be called for this surface because
		// the surface is immediately replaced with a new surface with the correct orientation.
		ALOGE( "        Surface not in landscape mode!" );
	}

	ALOGV( "        NativeWindow = ANativeWindow_fromSurface( env, surface )" );
	appThread->NativeWindow = newNativeWindow;
	srufaceMessage message;
	surfaceMessage_Init(&message, MESSAGE_ON_SURFACE_CREATED, MQ_WAIT_NONE);
	surfaceMessage_SetPointerParm(&message, 0, appThread->NativeWindow);
	surfaceMessageQueue_PostMessage(&appThread->MessageQueue, &message);
}

JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_onSurfaceChanged( JNIEnv * env, jobject obj, jlong handle, jobject surface )
{
	ALOGV( "    GLES3JNILib::onSurfaceChanged()" );
	ovrAppThread * appThread = (ovrAppThread *)((size_t)handle);

	ANativeWindow * newNativeWindow = ANativeWindow_fromSurface( env, surface );
	if ( ANativeWindow_getWidth( newNativeWindow ) < ANativeWindow_getHeight( newNativeWindow ) )
	{
		// An app that is relaunched after pressing the home button gets an initial surface with
		// the wrong orientation even though android:screenOrientation="landscape" is set in the
		// manifest. The choreographer callback will also never be called for this surface because
		// the surface is immediately replaced with a new surface with the correct orientation.
		ALOGE( "        Surface not in landscape mode!" );
	}

	if ( newNativeWindow != appThread->NativeWindow )
	{
		if ( appThread->NativeWindow != NULL )
		{
			srufaceMessage message;
			surfaceMessage_Init(&message, MESSAGE_ON_SURFACE_DESTROYED, MQ_WAIT_NONE);
			surfaceMessageQueue_PostMessage(&appThread->MessageQueue, &message);
			ALOGV( "        ANativeWindow_release( NativeWindow )" );
			ANativeWindow_release( appThread->NativeWindow );
			appThread->NativeWindow = NULL;
		}
		if ( newNativeWindow != NULL )
		{
			ALOGV( "        NativeWindow = ANativeWindow_fromSurface( env, surface )" );
			appThread->NativeWindow = newNativeWindow;
			srufaceMessage message;
			surfaceMessage_Init(&message, MESSAGE_ON_SURFACE_CREATED, MQ_WAIT_NONE);
			surfaceMessage_SetPointerParm(&message, 0, appThread->NativeWindow);
			surfaceMessageQueue_PostMessage(&appThread->MessageQueue, &message);
		}
	}
	else if ( newNativeWindow != NULL )
	{
		ANativeWindow_release( newNativeWindow );
	}
}

JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_onSurfaceDestroyed( JNIEnv * env, jobject obj, jlong handle )
{
	ALOGV( "    GLES3JNILib::onSurfaceDestroyed()" );
	ovrAppThread * appThread = (ovrAppThread *)((size_t)handle);
	srufaceMessage message;
	surfaceMessage_Init(&message, MESSAGE_ON_SURFACE_DESTROYED, MQ_WAIT_NONE);
	surfaceMessageQueue_PostMessage(&appThread->MessageQueue, &message);
	ALOGV( "        ANativeWindow_release( NativeWindow )" );
	ANativeWindow_release( appThread->NativeWindow );
	appThread->NativeWindow = NULL;
}

JNIEXPORT void JNICALL Java_com_ermac_doomxr_GLES3JNILib_prepareEnvironment(JNIEnv * env, jclass obj, jstring path) {
	auto p = env->GetStringUTFChars(path, NULL);
	progdir = p;
	chdir(progdir.GetChars());
	env->ReleaseStringUTFChars(path, p);
}

}
