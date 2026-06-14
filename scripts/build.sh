#!/usr/bin/env sh
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PROJECT_ROOT=$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd)
ANDROID_PROJECT="$PROJECT_ROOT/Projects/Android"
CONFIGURATION="${1:-Debug}"
GRADLE_USER_HOME_DEFAULT="$PROJECT_ROOT/.gradle-mobile"
REPO_LOCAL_SDK="$PROJECT_ROOT/.android-sdk"

if [ -z "${DOOMXR_LOCAL_PATH:-}" ] && [ -d "$PROJECT_ROOT/../DoomXR" ]; then
  DOOMXR_LOCAL_PATH=$(CDPATH= cd -- "$PROJECT_ROOT/../DoomXR" && pwd)
  export DOOMXR_LOCAL_PATH
fi

if [ -z "${ANDROID_HOME:-}" ] && [ -d "$REPO_LOCAL_SDK" ]; then
  ANDROID_HOME="$REPO_LOCAL_SDK"
  export ANDROID_HOME
elif [ -z "${ANDROID_HOME:-}" ] && [ -n "${LOCALAPPDATA:-}" ]; then
  ANDROID_HOME="$LOCALAPPDATA/Android/Sdk"
  export ANDROID_HOME
fi

if [ -z "${ANDROID_SDK_ROOT:-}" ] && [ -n "${ANDROID_HOME:-}" ]; then
  ANDROID_SDK_ROOT="$ANDROID_HOME"
  export ANDROID_SDK_ROOT
fi

if [ -z "${ANDROID_NDK_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk/27.2.12479018" ]; then
  ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"
  export ANDROID_NDK_HOME
fi

if [ -z "${NDK_HOME:-}" ] && [ -n "${ANDROID_NDK_HOME:-}" ]; then
  NDK_HOME="$ANDROID_NDK_HOME"
  export NDK_HOME
fi

if [ -z "${GRADLE_USER_HOME:-}" ]; then
  GRADLE_USER_HOME="$GRADLE_USER_HOME_DEFAULT"
  export GRADLE_USER_HOME
fi

if [ -z "${DOOMXR_NDK_JOBS:-}" ]; then
  DOOMXR_NDK_JOBS=4
  export DOOMXR_NDK_JOBS
fi

GRADLE_DIST_DIR="$GRADLE_USER_HOME/wrapper/dists/gradle-8.5-bin"
AGP_DIR="$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.android.tools.build/gradle/8.2.2"
if ! find "$GRADLE_DIST_DIR" -maxdepth 2 -name 'gradle-8.5-bin.zip.ok' -print -quit >/dev/null 2>&1 || \
   ! find "$AGP_DIR" -mindepth 1 -maxdepth 1 -type d -print -quit >/dev/null 2>&1; then
  for SOURCE_HOME in "$HOME/.gradle" "$PROJECT_ROOT/../DoomXR/.gradle-mobile" "$HOME/.gradle-mobile"; do
    if [ -d "$SOURCE_HOME" ] && \
       find "$SOURCE_HOME/wrapper/dists/gradle-8.5-bin" -maxdepth 2 -name 'gradle-8.5-bin.zip.ok' -print -quit >/dev/null 2>&1 && \
       find "$SOURCE_HOME/caches/modules-2/files-2.1/com.android.tools.build/gradle/8.2.2" -mindepth 1 -maxdepth 1 -type d -print -quit >/dev/null 2>&1; then
      mkdir -p "$GRADLE_USER_HOME"
      cp -R "$SOURCE_HOME"/. "$GRADLE_USER_HOME"/
      find "$GRADLE_USER_HOME" -name '*.lck' -delete
      break
    fi
  done
fi

if ! find "$GRADLE_DIST_DIR" -maxdepth 2 -name 'gradle-8.5-bin.zip.ok' -print -quit >/dev/null 2>&1; then
  printf '%s\n' "Gradle 8.5 is not available in $GRADLE_USER_HOME and could not be seeded from $HOME/.gradle."
  exit 1
fi

cd "$ANDROID_PROJECT"

case "$CONFIGURATION" in
  Release|release)
    ./gradlew assembleRelease
    ;;
  *)
    ./gradlew assembleDebug
    ;;
esac
