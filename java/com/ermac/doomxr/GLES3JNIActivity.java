
package com.ermac.doomxr;


import static android.system.Os.setenv;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.RemoteException;
import android.support.annotation.NonNull;
import android.os.Environment;
import android.provider.Settings;
import android.support.v4.app.ActivityCompat;
import android.support.v4.content.ContextCompat;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.SurfaceHolder;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.drbeef.externalhapticsservice.HapticServiceClient;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

@SuppressLint("SdCardPath") public class GLES3JNIActivity extends Activity implements SurfaceHolder.Callback
{
	private static String manufacturer = "";
	private static final String NATIVE_LIBRARY_NAME = "doomxr";
	private static final String APPLICATION = "DoomXReality";
	private static final String STORAGE_DIR = "/sdcard/doomxr";
	private static final String[] LEGACY_SEARCH_DIRS = new String[]{"/sdcard/QuestZDoom", "/sdcard/questzdoom"};
	private static final String REQUIRED_MOBILE_ARGS = "+vid_preferbackend 1 +vr_mode 15";

	// Load the gles3jni library right away to make sure JNI_OnLoad() gets called as the very first thing.
	static
	{
		manufacturer = Build.MANUFACTURER.toLowerCase(Locale.ROOT);
		if (manufacturer.contains("oculus")) // rename oculus to meta as this will probably happen in the future anyway
		{
			manufacturer = "meta";
		}

		try
		{
			System.loadLibrary("openxr_loader");
			setenv("OPENXR_HMD", manufacturer, true);
		}
		catch (Throwable t)
		{
			Log.e(APPLICATION, "Failed to load openxr_loader", t);
		}

		System.loadLibrary(NATIVE_LIBRARY_NAME);
	}

	private HapticServiceClient externalHapticsServiceClient = null;

	private int permissionCount = 0;
	private static final int READ_EXTERNAL_STORAGE_PERMISSION_ID = 1;
	private static final int WRITE_EXTERNAL_STORAGE_PERMISSION_ID = 2;
	private static final int MANAGE_EXTERNAL_STORAGE_PERMISSION_ID = 3;

	private String commandLineParams;
	private String progdir = STORAGE_DIR;

	private SurfaceView mView;
	private EditText mKeyboardInputView;
	private SurfaceHolder mSurfaceHolder;
	private Surface mSurface;
	private long mNativeHandle;
	private boolean createStarted = false;
	private boolean requestedManageExternalStorage = false;
	private boolean nativePaused = false;
	private boolean activityStarted = false;
	private boolean activityResumed = false;
	private boolean nativeSurfaceCreatedSent = false;
	private boolean pendingHasIWADs = false;
	private boolean pendingHasLauncher = false;
	private boolean hasEnteredVrForeground = false;
	private long lastResumeRealtimeMs = 0L;
	private long lastFocusGainRealtimeMs = 0L;
	private boolean keyboardInputSuppressed = false;
	private boolean keyboardInputActive = false;
	private String keyboardInputLastText = "";
	private long suppressKeyboardFocusLossMenuOpenUntilMs = 0L;

	private boolean shouldSuppressFocusLossMenuOpen() {
		return keyboardInputActive && SystemClock.elapsedRealtime() < suppressKeyboardFocusLossMenuOpenUntilMs;
	}

	private boolean shouldRequestLifecycleMenuOpen() {
		return shouldTreatAsRealVrForeground() && !shouldSuppressFocusLossMenuOpen();
	}

	private boolean shouldTreatAsRealVrForeground() {
		if (!hasEnteredVrForeground || !activityResumed || mNativeHandle == 0) {
			return false;
		}
		long now = SystemClock.elapsedRealtime();
		return now - lastResumeRealtimeMs >= 2000L && now - lastFocusGainRealtimeMs >= 1500L;
	}

	public boolean isMetaQuestDevice() {
		return manufacturer.contains("meta") || manufacturer.contains("oculus");
	}

	private boolean shouldForwardLifecyclePauseToNative() {
		if (mNativeHandle == 0) {
			return false;
		}
		if (isFinishing()) {
			return true;
		}
		if (!hasEnteredVrForeground || !nativeSurfaceCreatedSent) {
			return false;
		}
		long now = SystemClock.elapsedRealtime();
		return activityStarted && activityResumed
				&& now - lastResumeRealtimeMs >= 5000L
				&& now - lastFocusGainRealtimeMs >= 4000L;
	}

	public void shutdown() {
		Log.v(APPLICATION, "shutdown()");
		if (Build.VERSION.SDK_INT >= 21) {
			// If yes, run the fancy new function to end the app and
			//  remove it from the task list.
			finishAndRemoveTask();
		} else {
			// If not, then just end the app without removing it from
			//  the task list.
			finish();
		}
		System.exit(0);
	}

	public void reload(String profile) {
		if (profile != null && !profile.isEmpty()) {
			copy_file(progdir + "/commandline_" + profile + ".txt", progdir + "/commandline.txt");
			copy_file(progdir + "/profiles/commandline_" + profile + ".txt", progdir + "/commandline.txt");
		}
		restartApplication(this);
	}

	public void haptic_event(String event, int position, int intensity, float angle, float yHeight)  {

		if (externalHapticsServiceClient.hasService()) {
			try {
				//DoomXR doesn't use repeating patterns - set flags to 0
				int flags = 0;
				externalHapticsServiceClient.getHapticsService().hapticEvent(APPLICATION, event, position, flags, intensity, angle, yHeight);
			}
			catch (RemoteException r)
			{
				Log.e(APPLICATION, r.toString());
			}
		}
	}

	public void haptic_stopevent(String event) {

		if (externalHapticsServiceClient.hasService()) {
			try {
				externalHapticsServiceClient.getHapticsService().hapticStopEvent(APPLICATION, event);
			}
			catch (RemoteException r)
			{
				Log.e(APPLICATION, r.toString());
			}
		}
	}

	public void haptic_enable() {

		if (externalHapticsServiceClient.hasService()) {
			try {
				externalHapticsServiceClient.getHapticsService().hapticEnable();
			}
			catch (RemoteException r)
			{
				Log.e(APPLICATION, r.toString());
			}
		}
	}

	public void haptic_disable() {

		if (externalHapticsServiceClient.hasService()) {
			try {
				externalHapticsServiceClient.getHapticsService().hapticDisable();
			}
			catch (RemoteException r)
			{
				Log.e(APPLICATION, r.toString());
			}
		}
	}


	@Override protected void onCreate( Bundle icicle )
	{
		Log.v(APPLICATION, "----------------------------------------------------------------" );
		Log.v(APPLICATION, "GLES3JNIActivity::onCreate()" );
		super.onCreate( icicle );

		mView = new SurfaceView( this );
		setContentView( mView );
		mView.getHolder().addCallback( this );

		// Force the screen to stay on, rather than letting it dim and shut off
		// while the user is watching a movie.
		getWindow().addFlags( WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON );

		// Force screen brightness to stay at maximum
		WindowManager.LayoutParams params = getWindow().getAttributes();
		params.screenBrightness = 1.0f;
		getWindow().setAttributes( params );

		checkPermissionsAndInitialize();
	}

	/** Initializes the Activity only if the permission has been granted. */
	private void checkPermissionsAndInitialize() {
		if (createStarted) {
			return;
		}

		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
			if (!Environment.isExternalStorageManager()) {
				Log.w(APPLICATION, "MANAGE_EXTERNAL_STORAGE is required for " + STORAGE_DIR + " and legacy content search paths.");
				if (!requestedManageExternalStorage) {
					requestedManageExternalStorage = true;
					Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
					intent.setData(Uri.parse("package:" + getPackageName()));
					try {
						startActivityForResult(intent, MANAGE_EXTERNAL_STORAGE_PERMISSION_ID);
					} catch (Exception e) {
						startActivityForResult(
								new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
								MANAGE_EXTERNAL_STORAGE_PERMISSION_ID);
					}
				}
				return;
			}
		} else if (!hasLegacyStoragePermissions()) {
			ActivityCompat.requestPermissions(
					this,
					new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE},
					WRITE_EXTERNAL_STORAGE_PERMISSION_ID);
			return;
		}

		create();
	}

	private void ensureKeyboardInputView() {
		if (mKeyboardInputView != null) {
			return;
		}

		mKeyboardInputView = new EditText(this);
		mKeyboardInputView.setSingleLine(true);
		mKeyboardInputView.setImeOptions(
				EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
		mKeyboardInputView.setInputType(
				android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
		mKeyboardInputView.setFocusable(true);
		mKeyboardInputView.setFocusableInTouchMode(true);
		mKeyboardInputView.setLongClickable(false);
		mKeyboardInputView.setAlpha(0f);
		mKeyboardInputView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
		mKeyboardInputView.addTextChangedListener(new TextWatcher() {
			@Override
			public void beforeTextChanged(CharSequence s, int start, int count, int after) {
			}

			@Override
			public void onTextChanged(CharSequence s, int start, int before, int count) {
				if (keyboardInputSuppressed || mNativeHandle == 0) {
					return;
				}

				String currentText = s.toString();
				if (currentText.equals(keyboardInputLastText)) {
					return;
				}
				if (currentText.startsWith(keyboardInputLastText)) {
					String insertedText = currentText.substring(keyboardInputLastText.length());
					if (!insertedText.isEmpty()) {
						GLES3JNILib.onTextInput(mNativeHandle, insertedText);
					}
				} else if (keyboardInputLastText.startsWith(currentText)) {
					for (int i = 0; i < keyboardInputLastText.length() - currentText.length(); i++) {
						GLES3JNILib.onTextKey(mNativeHandle, '\b');
					}
				} else {
					int prefixLength = 0;
					int maxPrefix = Math.min(keyboardInputLastText.length(), currentText.length());
					while (prefixLength < maxPrefix
							&& keyboardInputLastText.charAt(prefixLength) == currentText.charAt(prefixLength)) {
						prefixLength++;
					}
					for (int i = prefixLength; i < keyboardInputLastText.length(); i++) {
						GLES3JNILib.onTextKey(mNativeHandle, '\b');
					}
					String insertedText = currentText.substring(prefixLength);
					if (!insertedText.isEmpty()) {
						GLES3JNILib.onTextInput(mNativeHandle, insertedText);
					}
				}
				keyboardInputLastText = currentText;
			}

			@Override
			public void afterTextChanged(Editable s) {
			}
		});
		mKeyboardInputView.setOnEditorActionListener((TextView v, int actionId, KeyEvent event) -> {
			if (mNativeHandle == 0) {
				return false;
			}

			final boolean enterPressed = actionId == EditorInfo.IME_ACTION_DONE
					|| actionId == EditorInfo.IME_ACTION_GO
					|| actionId == EditorInfo.IME_ACTION_SEND
					|| (event != null && event.getAction() == KeyEvent.ACTION_UP && event.getKeyCode() == KeyEvent.KEYCODE_ENTER);
			if (enterPressed) {
				GLES3JNILib.onTextKey(mNativeHandle, '\r');
				clearKeyboardInputViewText();
				v.postDelayed(() -> reopenKeyboardInputView(false), 100);
				return true;
			}
			return false;
		});
		mKeyboardInputView.setOnFocusChangeListener((v, hasFocus) -> {
			if (!hasFocus && keyboardInputActive) {
				v.post(() -> {
					if (keyboardInputActive && mKeyboardInputView != null) {
						mKeyboardInputView.requestFocus();
					}
				});
			}
		});

		FrameLayout.LayoutParams inputLayoutParams = new FrameLayout.LayoutParams(1, 1, Gravity.TOP | Gravity.START);
		mKeyboardInputView.setLayoutParams(inputLayoutParams);
		addContentView(mKeyboardInputView, inputLayoutParams);
	}

	private void clearKeyboardInputViewText() {
		if (mKeyboardInputView == null) {
			return;
		}

		keyboardInputSuppressed = true;
		mKeyboardInputView.getText().clear();
		mKeyboardInputView.setSelection(0);
		keyboardInputSuppressed = false;
		keyboardInputLastText = "";
	}

	private void reopenKeyboardInputView(boolean clearText) {
		if (mKeyboardInputView == null || !keyboardInputActive) {
			return;
		}
		if (clearText) {
			clearKeyboardInputViewText();
		}
		mKeyboardInputView.requestFocus();
		InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
		if (imm != null) {
			imm.restartInput(mKeyboardInputView);
			imm.showSoftInput(mKeyboardInputView, InputMethodManager.SHOW_IMPLICIT);
		}
	}

	public void showTextInput() {
		if (!BuildConfig.DOOMXR_META_KEYBOARD_ENABLED || !isMetaQuestDevice()) {
			return;
		}

		runOnUiThread(() -> {
			keyboardInputActive = true;
			suppressKeyboardFocusLossMenuOpenUntilMs = SystemClock.elapsedRealtime() + 1500L;
			ensureKeyboardInputView();
			mKeyboardInputView.postDelayed(() -> reopenKeyboardInputView(true), 300);
		});
	}

	public void hideTextInput() {
		if (!BuildConfig.DOOMXR_META_KEYBOARD_ENABLED) {
			return;
		}
		runOnUiThread(() -> {
			keyboardInputActive = false;
			if (mKeyboardInputView == null) {
				return;
			}

			mKeyboardInputView.postDelayed(() -> {
				if (mKeyboardInputView == null || keyboardInputActive) {
					return;
				}
				InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
				if (imm != null) {
					imm.hideSoftInputFromWindow(mKeyboardInputView.getWindowToken(), 0);
				}
				mKeyboardInputView.clearFocus();
				clearKeyboardInputViewText();
			}, 300);
		});
	}

	private boolean hasLegacyStoragePermissions() {
		return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
				== PackageManager.PERMISSION_GRANTED
				&& ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
				== PackageManager.PERMISSION_GRANTED;
	}

	/** Handles the user accepting the permission. */
	@Override
	public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
		if (requestCode == WRITE_EXTERNAL_STORAGE_PERMISSION_ID) {
			boolean granted = results.length > 0;
			for (int result : results) {
				granted &= result == PackageManager.PERMISSION_GRANTED;
			}

			if (granted) {
				checkPermissionsAndInitialize();
			} else {
				Log.w(APPLICATION, "Legacy storage permissions denied; retrying startup checks instead of exiting.");
				checkPermissionsAndInitialize();
			}
		}
	}

	@Override
	protected void onActivityResult(int requestCode, int resultCode, Intent data) {
		super.onActivityResult(requestCode, resultCode, data);
		if (requestCode == MANAGE_EXTERNAL_STORAGE_PERMISSION_ID) {
			requestedManageExternalStorage = false;
			if (Environment.isExternalStorageManager()) {
				checkPermissionsAndInitialize();
			} else {
				shutdown();
			}
		}
	}

	private File[] listFilesSafe(String path) {
		File dir = new File(path);
		if (!dir.exists() || !dir.isDirectory()) {
			return new File[0];
		}

		File[] files = dir.listFiles();
		return files != null ? files : new File[0];
	}

	private void ensureStorageLayout(String basePath) {
		new File(basePath).mkdirs();
		new File(basePath, "res").mkdirs();
		new File(basePath, "mods").mkdirs();
		new File(basePath, "wads").mkdirs();
		new File(basePath, "soundfonts").mkdirs();
		new File(basePath, "profiles").mkdirs();
		new File(basePath, "fm_banks").mkdirs();
	}

	private boolean hasContentFiles(String path) {
		return listFilesSafe(path + "/wads").length > 0
				|| listFilesSafe(path + "/mods").length > 0;
	}

	private boolean hasWadsInAnyStorage(String targetPath) {
		if (hasContentFiles(targetPath)) {
			return true;
		}

		for (String legacyDir : LEGACY_SEARCH_DIRS) {
			if (hasContentFiles(legacyDir)) {
				return true;
			}
		}

		return false;
	}

	private void pauseNativeIfNeeded() {
		if (mNativeHandle != 0 && !nativePaused) {
			GLES3JNILib.onPause(mNativeHandle);
			nativePaused = true;
		}
	}

	private void resumeNativeIfNeeded() {
		if (mNativeHandle != 0 && nativePaused) {
			GLES3JNILib.onResume(mNativeHandle);
			nativePaused = false;
		}
	}

	private void requestMenuOpenIfPossible(String reason) {
		if (mNativeHandle != 0) {
			Log.v(APPLICATION, "requestMenuOpenIfPossible(" + reason + ")");
			GLES3JNILib.requestMenuOpen(mNativeHandle);
		}
	}

	private boolean hasValidSurface() {
		return mSurface != null;
	}

	private void startNativeIfReady(String reason) {
		if (mNativeHandle != 0) {
			return;
		}

		if (!hasValidSurface()) {
			Log.v(APPLICATION, "startNativeIfReady(" + reason + "): surface not valid yet");
			return;
		}

		Log.v(APPLICATION, "startNativeIfReady(" + reason + "): creating native app");
		mNativeHandle = GLES3JNILib.onCreate(this, mSurface, commandLineParams, pendingHasIWADs, pendingHasLauncher);
		Log.v(APPLICATION, "startNativeIfReady(" + reason + "): native handle=" + mNativeHandle);
		nativePaused = false;
		nativeSurfaceCreatedSent = hasValidSurface();

		if (activityStarted) {
			Log.v(APPLICATION, "startNativeIfReady(" + reason + "): replaying native onStart");
			GLES3JNILib.onStart(mNativeHandle, this);
		}
		if (activityResumed) {
			Log.v(APPLICATION, "startNativeIfReady(" + reason + "): replaying native onResume");
			GLES3JNILib.onResume(mNativeHandle);
		}

		dispatchSurfaceIfReady("startNativeIfReady");
	}

	private void dispatchSurfaceIfReady(String reason) {
		if (mNativeHandle == 0) {
			startNativeIfReady(reason);
			if (mNativeHandle == 0) {
				return;
			}
		}

		if (mSurfaceHolder == null || mSurface == null) {
			return;
		}

		if (mSurface == null) {
			Log.v(APPLICATION, "dispatchSurfaceIfReady(" + reason + "): surface not available yet");
			return;
		}

		if (!mSurface.isValid()) {
			Log.v(APPLICATION, "dispatchSurfaceIfReady(" + reason + "): surface callback arrived before Surface.isValid() became true");
		}

		Log.v(APPLICATION, "dispatchSurfaceIfReady(" + reason + "): sending "
				+ (nativeSurfaceCreatedSent ? "surfaceChanged" : "surfaceCreated"));
		if (!nativeSurfaceCreatedSent) {
			GLES3JNILib.onSurfaceCreated(mNativeHandle, mSurface);
			nativeSurfaceCreatedSent = true;
		} else {
			GLES3JNILib.onSurfaceChanged(mNativeHandle, mSurface);
		}
	}

	private boolean isPackageInstalled(String packageName, PackageManager packageManager) {
		try {
			packageManager.getPackageGids(packageName);
			return true;
		} catch (PackageManager.NameNotFoundException e) {
			return false;
		}
	}

	public void create() {
		createStarted = true;
		progdir = STORAGE_DIR;
		ensureStorageLayout(progdir);

		String commandLineFilePath = progdir + "/commandline.txt";
		copy_asset(progdir, "commandline.txt", false);

		copy_asset(progdir, "res/doomxr.pk3", true);
		copy_asset(progdir, "res/game_support.pk3", true);
		copy_asset(progdir, "res/lights.pk3", true);
		copy_asset(progdir, "res/brightmaps.pk3", true);

		copy_asset(progdir, "mods/Ultimate-Cheat-Menu.zip", false);
		copy_asset(progdir, "mods/laser-sight-0.5.5-vr.pk3", false);
		
		copy_asset(progdir, "profiles/commandline_Doom.txt", false);
		copy_asset(progdir, "profiles/commandline_Doom 2.txt", false);
		copy_asset(progdir, "profiles/commandline_Harmony.txt", false);
		copy_asset(progdir, "profiles/commandline_Heretic.txt", false);
		copy_asset(progdir, "profiles/commandline_Hexen.txt", false);
		copy_asset(progdir, "profiles/commandline_Strife.txt", false);

		copy_asset(progdir + "/soundfonts", "uzdoom.sf2", false);
		copy_asset(progdir + "/fm_banks", "GENMIDI.GS.wopl", false);
		copy_asset(progdir + "/fm_banks", "gs-by-papiezak-and-sneakernets.wopn", false);
		//copy_asset(progdir + "/audiopack", "snd_fluidsynth/fluidsynth.sf2", false);

		//Read these from a file and pass through
		commandLineParams = normalizeCommandLine(NATIVE_LIBRARY_NAME);

		//See if user is trying to use command line params
		GLES3JNILib.prepareEnvironment(progdir);
		if(new File(commandLineFilePath).exists()) // should exist!
		{
			BufferedReader br;
			try {
				br = new BufferedReader(new FileReader(commandLineFilePath));
				String s;
				StringBuilder sb=new StringBuilder(0);
				while ((s=br.readLine())!=null) {
					if (s.indexOf("#", 0) == 0) continue;
					sb.append(s + " ");
				}
				br.close();

				commandLineParams = normalizeCommandLine(sb.toString());
			} catch (IOException e) {
				Log.e(APPLICATION, e.toString());
				finish();
				return;
			}
		}

		externalHapticsServiceClient = new HapticServiceClient(this, (state, desc) -> {
			Log.v(APPLICATION, "ExternalHapticsService is:" + desc);
		});

		externalHapticsServiceClient.bindService();

		//If there are no IWADS, then should exit after creating the folders
		//to allow the launcher app to do its thing, otherwise it would crash anyway
		//Check that launcher is installed too
		pendingHasIWADs = hasWadsInAnyStorage(progdir);
		pendingHasLauncher = new File(progdir, "no_launcher").exists() || //Allow users to run without launcher if they _really_ want to
				isPackageInstalled("com.Baggyg.DoomXR_Launcher", this.getPackageManager()) ||
				isPackageInstalled("com.Baggyg.QuestZDoom_Launcher", this.getPackageManager());
		Log.v(APPLICATION, "create(): progdir=" + progdir + " hasIWADs=" + pendingHasIWADs + " hasLauncher=" + pendingHasLauncher);
		mView.post(() -> startNativeIfReady("create"));
	}

	private String normalizeCommandLine(String commandLine) {
		String normalized = commandLine == null ? "" : commandLine.trim();
		if (normalized.isEmpty()) {
			normalized = NATIVE_LIBRARY_NAME;
		}

		if (normalized.startsWith("qzdoom ")) {
			normalized = NATIVE_LIBRARY_NAME + normalized.substring("qzdoom".length());
		} else if (normalized.equals("qzdoom")) {
			normalized = NATIVE_LIBRARY_NAME;
		} else if (normalized.startsWith("doomxr ")) {
			normalized = NATIVE_LIBRARY_NAME + normalized.substring("doomxr".length());
		} else if (normalized.equals("doomxr")) {
			normalized = NATIVE_LIBRARY_NAME;
		}

		// Strip legacy GL/GLES selectors so older commandline.txt files cannot
		// pull the mobile wrapper back onto the deprecated GL OpenXR path.
		normalized = normalized.replaceAll("(?i)\\s-?glversion\\s+\\S+", "");
		normalized = normalized.replaceAll("(?i)\\s\\+gl_es\\s+\\d+", "");
		normalized = normalized.replaceAll("(?i)\\s\\+vid_renderer\\s+\\d+", "");
		normalized = normalized.replaceAll("(?i)\\s--supersampling\\s+\\S+", "");
		normalized = normalized.replaceAll("(?i)\\s--msaa\\s+\\S+", "");

		normalized = normalized.replaceAll("\\+vid_preferbackend\\s+\\d+", "+vid_preferbackend 1");
		normalized = normalized.replaceAll("\\+vr_mode\\s+\\d+", "+vr_mode 15");
		normalized = normalized.replaceAll("(?i)\\s\\+vr_openxr_render_scale\\s+\\S+", "");
		normalized = normalized.replaceAll("(?i)\\s\\+gl_multisample\\s+\\S+", "");

		if (!normalized.matches(".*\\+vid_preferbackend\\s+\\d+.*")) {
			normalized += " +vid_preferbackend 1";
		}
		if (!normalized.matches(".*\\+vr_mode\\s+\\d+.*")) {
			normalized += " +vr_mode 15";
		}
		if (commandLine != null) {
			final java.util.regex.Matcher supersamplingMatcher = java.util.regex.Pattern
					.compile("(?i)(?:^|\\s)--supersampling\\s+([0-9.]+)")
					.matcher(commandLine);
			if (supersamplingMatcher.find()) {
				normalized += " +vr_openxr_render_scale " + supersamplingMatcher.group(1);
			}

			final java.util.regex.Matcher msaaMatcher = java.util.regex.Pattern
					.compile("(?i)(?:^|\\s)--msaa\\s+([0-9.]+)")
					.matcher(commandLine);
			if (msaaMatcher.find()) {
				normalized += " +gl_multisample " + msaaMatcher.group(1);
			}
		}

		normalized = normalized.replaceAll("(?i)\\s\\+logfile\\s+\\S+", "");
		normalized += " +logfile " + progdir + "/doomxr.log";

		return normalized.trim();
	}

	public void copy_asset(String path, String name, boolean force) {
		File f = new File(path + "/" + name);
		if (!f.exists() || force) {
			
			//Ensure we have an appropriate folder
			String fullname = path + "/" + name;
			String directory = fullname.substring(0, fullname.lastIndexOf("/"));
			new File(directory).mkdirs();
			_copy_asset(name, path + "/" + name);
		}
	}

	public void _copy_asset(String name_in, String name_out) {
		AssetManager assets = this.getAssets();

		try {
			InputStream in = assets.open(name_in);
			OutputStream out = new FileOutputStream(name_out);

			copy_stream(in, out);

			out.close();
			in.close();

		} catch (Exception e) {

			e.printStackTrace();
		}

	}

	public void copy_file(String path_in, String path_out)
	{
		File file_in = new File(path_in);
		if (file_in.exists()) {
			File file_out = new File(path_out);
			try (
					InputStream in = new BufferedInputStream(new FileInputStream(file_in));
					OutputStream out = new BufferedOutputStream(new FileOutputStream(file_out)))
			{
				copy_stream(in, out);
			} catch (IOException e) {
				Log.e(APPLICATION, e.toString());
			}
		}
	}

	public static void copy_stream(InputStream in, OutputStream out)
			throws IOException {
		byte[] buf = new byte[1024];
		while (true) {
			int count = in.read(buf);
			if (count <= 0)
				break;
			out.write(buf, 0, count);
		}
	}

	@Override protected void onStart()
	{
		Log.v(APPLICATION, "GLES3JNIActivity::onStart()" );
		super.onStart();
		activityStarted = true;
		GLES3JNILib.setMetaKeyboardEnabled(BuildConfig.DOOMXR_META_KEYBOARD_ENABLED);

		if ( mNativeHandle != 0 )
		{
			GLES3JNILib.onStart(mNativeHandle, this);
		}

		dispatchSurfaceIfReady("onStart");
	}

	@Override protected void onResume()
	{
		Log.v(APPLICATION, "GLES3JNIActivity::onResume()" );
		super.onResume();
		activityResumed = true;
		lastResumeRealtimeMs = SystemClock.elapsedRealtime();

		resumeNativeIfNeeded();
		dispatchSurfaceIfReady("onResume");
	}

	@Override
	public void onWindowFocusChanged(boolean hasFocus) {
		super.onWindowFocusChanged(hasFocus);
		Log.v(APPLICATION, "GLES3JNIActivity::onWindowFocusChanged(" + hasFocus + ")");
		if (hasFocus) {
			if (activityResumed && hasValidSurface()) {
				hasEnteredVrForeground = true;
				lastFocusGainRealtimeMs = SystemClock.elapsedRealtime();
			}
		} else if (shouldRequestLifecycleMenuOpen()) {
			requestMenuOpenIfPossible("onWindowFocusChanged");
		}
		if (hasFocus) {
			resumeNativeIfNeeded();
		}
	}

	@Override
	public void onUserLeaveHint() {
		Log.v(APPLICATION, "GLES3JNIActivity::onUserLeaveHint()");
		if (shouldRequestLifecycleMenuOpen()) {
			requestMenuOpenIfPossible("onUserLeaveHint");
		}
		super.onUserLeaveHint();
	}

	@Override protected void onPause()
	{
		Log.v(APPLICATION, "GLES3JNIActivity::onPause()" );
		final boolean shouldPauseNative = shouldForwardLifecyclePauseToNative();
		if (shouldRequestLifecycleMenuOpen()) {
			requestMenuOpenIfPossible("onPause");
		}
		if (!shouldPauseNative) {
			Log.v(APPLICATION, "GLES3JNIActivity::onPause(): deferring native pause during startup/transient focus loss");
		}
		activityResumed = false;
		if (shouldPauseNative) {
			pauseNativeIfNeeded();
		}
		super.onPause();
	}

	@Override protected void onStop()
	{
		Log.v(APPLICATION, "GLES3JNIActivity::onStop()" );
		final boolean shouldPauseNative = shouldForwardLifecyclePauseToNative();
		activityStarted = false;
		if (shouldPauseNative) {
			pauseNativeIfNeeded();
		} else {
			Log.v(APPLICATION, "GLES3JNIActivity::onStop(): deferring native stop during startup/transient focus loss");
		}
		if ( mNativeHandle != 0 && shouldPauseNative )
		{
			GLES3JNILib.onStop(mNativeHandle);
		}
		super.onStop();
	}

	@Override protected void onDestroy()
	{
		Log.v(APPLICATION, "GLES3JNIActivity::onDestroy()" );

		if ( mNativeHandle != 0 && mSurfaceHolder != null )
		{
			GLES3JNILib.onSurfaceDestroyed( mNativeHandle );
		}

		if ( mNativeHandle != 0 )
		{
			GLES3JNILib.onDestroy(mNativeHandle);
		}

		if (externalHapticsServiceClient != null) {
			externalHapticsServiceClient.stopBinding();
		}

		super.onDestroy();
		mNativeHandle = 0;
	}

	@Override
	public void onBackPressed() {
		Log.v(APPLICATION, "GLES3JNIActivity::onBackPressed()");
		if (mNativeHandle != 0) {
			requestMenuOpenIfPossible("onBackPressed");
			return;
		}
		shutdown();
	}

	@Override public void surfaceCreated( SurfaceHolder holder )
	{
		Log.v(APPLICATION, "GLES3JNIActivity::surfaceCreated()" );
		mSurfaceHolder = holder;
		mSurface = holder.getSurface();
		if ( mNativeHandle != 0 )
		{
			dispatchSurfaceIfReady("surfaceCreated");
		}
	}

	@Override public void surfaceChanged( SurfaceHolder holder, int format, int width, int height )
	{
		Log.v(APPLICATION, "GLES3JNIActivity::surfaceChanged()" );
		mSurfaceHolder = holder;
		mSurface = holder.getSurface();
		if ( mNativeHandle != 0 )
		{
			dispatchSurfaceIfReady("surfaceChanged");
		}
	}

	@Override public void surfaceDestroyed( SurfaceHolder holder )
	{
		Log.v(APPLICATION, "GLES3JNIActivity::surfaceDestroyed()" );
		mSurfaceHolder = null;
		mSurface = null;
		if ( mNativeHandle != 0 )
		{
			GLES3JNILib.onSurfaceDestroyed( mNativeHandle );
			nativeSurfaceCreatedSent = false;
		}
	}

	/**
	 * Working method for restarting the activity
	 * @param activity
	 */
	private void restartApplication(final @NonNull Activity activity) {
		// Systems at 29/Q and later don't allow relaunch, but System.exit(0) on
		// all supported systems will relaunch ... but by killing the process, then
		// restarting the process with the back stack intact. We must make sure that
		// the launch activity is the only thing in the back stack before exiting.
		final PackageManager pm = activity.getPackageManager();
		final Intent intent = pm.getLaunchIntentForPackage(activity.getPackageName());
		activity.finishAffinity(); // Finishes all activities.
		activity.startActivity(intent);    // Start the launch activity
		System.exit(0);    // System finishes and automatically relaunches us.
	}

	/**
	 * Working method for restarting the activity
	 */
	private void restartApplicationSecondMethod() {
		Intent intent = getIntent();
		intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
		startActivity(intent);
		Runtime.getRuntime().exit(0);
	}

}
