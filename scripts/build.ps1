param(
    [ValidateSet('Build', 'Install')]
    [string]$Action = 'Build',
    [string]$DoomXRLocalPath = $env:DOOMXR_LOCAL_PATH,
    [string]$Configuration = 'Debug'
)

$ErrorActionPreference = 'Stop'

$projectRoot = Split-Path -Parent $PSScriptRoot
$androidProject = Join-Path $projectRoot 'Projects\Android'
$androidBuildDir = Join-Path $androidProject 'build-mobile'
$defaultGradleUserHome = Join-Path $projectRoot '.gradle-mobile'
$repoLocalSdk = Join-Path $projectRoot '.android-sdk'
$repoLocalNdk = Join-Path $repoLocalSdk 'ndk\27.2.12479018'

if (-not $DoomXRLocalPath) {
    $candidate = Join-Path $androidProject 'jni\doomxr'
    if (Test-Path $candidate) {
        $DoomXRLocalPath = (Resolve-Path $candidate).Path
    }
}

$env:ANDROID_HOME = if (Test-Path $repoLocalSdk) {
    $repoLocalSdk
} elseif ($env:ANDROID_HOME) {
    $env:ANDROID_HOME
} else {
    Join-Path $env:LOCALAPPDATA 'Android\Sdk'
}
$env:ANDROID_SDK_ROOT = if (Test-Path $repoLocalSdk) {
    $repoLocalSdk
} elseif ($env:ANDROID_SDK_ROOT) {
    $env:ANDROID_SDK_ROOT
} else {
    $env:ANDROID_HOME
}
$env:GRADLE_USER_HOME = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { $defaultGradleUserHome }
$env:DOOMXR_NDK_JOBS = if ($env:DOOMXR_NDK_JOBS) { $env:DOOMXR_NDK_JOBS } else { '4' }
if ($DoomXRLocalPath) {
    $env:DOOMXR_LOCAL_PATH = $DoomXRLocalPath
}

if (Test-Path $repoLocalNdk) {
    $env:ANDROID_NDK_HOME = $repoLocalNdk
} elseif (-not $env:ANDROID_NDK_HOME -and (Test-Path (Join-Path $env:ANDROID_HOME 'ndk\27.2.12479018'))) {
    $env:ANDROID_NDK_HOME = Join-Path $env:ANDROID_HOME 'ndk\27.2.12479018'
}
if (-not $env:NDK_HOME -and $env:ANDROID_NDK_HOME) {
    $env:NDK_HOME = $env:ANDROID_NDK_HOME
}

function Ensure-GradleCache {
    param(
        [Parameter(Mandatory = $true)]
        [string]$GradleHome
    )

    $wrapperRoot = Join-Path $GradleHome 'wrapper\dists\gradle-8.5-bin'
    $localWrapperOk = Get-ChildItem -LiteralPath $wrapperRoot -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path (Join-Path $_.FullName 'gradle-8.5-bin.zip.ok') } |
        Select-Object -First 1

    $agpRoot = Join-Path $GradleHome 'caches\modules-2\files-2.1\com.android.tools.build\gradle\8.2.2'
    $localAgp = Get-ChildItem -LiteralPath $agpRoot -Directory -ErrorAction SilentlyContinue |
        Select-Object -First 1

    if ($localWrapperOk -and $localAgp) {
        return
    }

    $seedHomes = @(
        (Join-Path $env:USERPROFILE '.gradle'),
        (Join-Path $env:USERPROFILE '.gradle-mobile')
    )

    foreach ($seedHome in $seedHomes) {
        if (-not (Test-Path $seedHome)) {
            continue
        }

        $seedWrapperRoot = Join-Path $seedHome 'wrapper\dists\gradle-8.5-bin'
        $seedAgpRoot = Join-Path $seedHome 'caches\modules-2\files-2.1\com.android.tools.build\gradle\8.2.2'
        $seedWrapper = Get-ChildItem -LiteralPath $seedWrapperRoot -Directory -ErrorAction SilentlyContinue |
            Where-Object { Test-Path (Join-Path $_.FullName 'gradle-8.5-bin.zip.ok') } |
            Select-Object -First 1
        $seedAgp = Get-ChildItem -LiteralPath $seedAgpRoot -Directory -ErrorAction SilentlyContinue |
            Select-Object -First 1

        if ($seedWrapper -and $seedAgp) {
            New-Item -ItemType Directory -Force -Path $GradleHome | Out-Null
            Get-ChildItem -LiteralPath $seedHome -Force -ErrorAction SilentlyContinue | ForEach-Object {
                Copy-Item -LiteralPath $_.FullName -Destination $GradleHome -Recurse -Force
            }
            Get-ChildItem -LiteralPath $GradleHome -Recurse -Filter *.lck -ErrorAction SilentlyContinue |
                Remove-Item -Force -ErrorAction SilentlyContinue
            return
        }
    }

    throw "Gradle 8.5 and AGP 8.2.2 are not available in '$GradleHome' and could not be seeded from the local caches on this machine. Install the wrapper once with network access or copy a populated Gradle cache into the repo-local cache."
}

function Resolve-AdbPath {
    param(
        [string]$PreferredSdkRoot
    )

    $candidateRoots = @()
    if ($PreferredSdkRoot) {
        $candidateRoots += $PreferredSdkRoot
    }
    if ($env:ANDROID_HOME) {
        $candidateRoots += $env:ANDROID_HOME
    }
    if ($env:ANDROID_SDK_ROOT) {
        $candidateRoots += $env:ANDROID_SDK_ROOT
    }
    if ($env:LOCALAPPDATA) {
        $candidateRoots += (Join-Path $env:LOCALAPPDATA 'Android\Sdk')
    }

    foreach ($root in ($candidateRoots | Select-Object -Unique)) {
        $candidate = Join-Path $root 'platform-tools\adb.exe'
        if (Test-Path $candidate) {
            return (Resolve-Path $candidate).Path
        }
    }

    throw 'adb.exe was not found. Install Android platform-tools or set ANDROID_HOME / ANDROID_SDK_ROOT.'
}

function Get-BuiltApkPath {
    param(
        [Parameter(Mandatory = $true)]
        [string]$VariantDir
    )

    $apk = Get-ChildItem -LiteralPath $VariantDir -Filter *.apk -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -notlike '*-aligned.apk' } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1

    if (-not $apk) {
        throw "No APK was found in '$VariantDir'."
    }

    return $apk.FullName
}

function Copy-BuiltApk {
    param(
        [Parameter(Mandatory = $true)]
        [string]$ApkPath,
        [Parameter(Mandatory = $true)]
        [string]$Configuration
    )

    $artifactDir = Join-Path $projectRoot 'artifacts\android'
    $artifactDir = Join-Path $artifactDir $Configuration
    New-Item -ItemType Directory -Force -Path $artifactDir | Out-Null

    $destination = Join-Path $artifactDir (Split-Path $ApkPath -Leaf)
    Copy-Item -LiteralPath $ApkPath -Destination $destination -Force

    return (Resolve-Path $destination).Path
}

function Install-QuestApk {
    param(
        [Parameter(Mandatory = $true)]
        [string]$ApkPath
    )

    $adb = Resolve-AdbPath -PreferredSdkRoot $env:ANDROID_HOME
    & $adb shell am force-stop com.ermac.doomxr
    & $adb install -r $ApkPath
    if ($LASTEXITCODE -ne 0) {
        throw "adb install failed with exit code $LASTEXITCODE."
    }

    # Quest can leave legacy external-storage access disabled even when the
    # all-files app-op is enabled, which prevents legacy WAD discovery.
    & $adb shell pm grant com.ermac.doomxr android.permission.READ_EXTERNAL_STORAGE
    & $adb shell pm grant com.ermac.doomxr android.permission.WRITE_EXTERNAL_STORAGE
    & $adb shell appops set com.ermac.doomxr READ_EXTERNAL_STORAGE allow
    & $adb shell appops set com.ermac.doomxr WRITE_EXTERNAL_STORAGE allow
    & $adb shell appops set com.ermac.doomxr MANAGE_EXTERNAL_STORAGE allow

    & $adb shell am force-stop com.ermac.doomxr
    & $adb shell am start -a android.intent.action.MAIN -c org.khronos.openxr.intent.category.IMMERSIVE_HMD -n 'com.ermac.doomxr/com.ermac.doomxr.GLES3JNIActivity'
    if ($LASTEXITCODE -ne 0) {
        throw "adb launch failed with exit code $LASTEXITCODE."
    }
}

function New-ContentPack {
    param(
        [Parameter(Mandatory = $true)]
        [string]$SourceDir,
        [Parameter(Mandatory = $true)]
        [string]$DestinationPath
    )

    if (-not (Test-Path $SourceDir)) {
        throw "Content pack source directory '$SourceDir' was not found."
    }

    $destinationDir = Split-Path -Parent $DestinationPath
    New-Item -ItemType Directory -Force -Path $destinationDir | Out-Null

    $tempZipPath = [System.IO.Path]::ChangeExtension($DestinationPath, '.zip')
    if (Test-Path $tempZipPath) {
        Remove-Item -LiteralPath $tempZipPath -Force
    }

    $staleBackupPath = "$DestinationPath.old"
    if (Test-Path $staleBackupPath) {
        Remove-Item -LiteralPath $staleBackupPath -Force -ErrorAction SilentlyContinue
    }
    if (Test-Path $DestinationPath) {
        Remove-Item -LiteralPath $DestinationPath -Force -ErrorAction SilentlyContinue
    }

    Compress-Archive -Path (Join-Path $SourceDir '*') -DestinationPath $tempZipPath -CompressionLevel Optimal
    Copy-Item -LiteralPath $tempZipPath -Destination $DestinationPath -Force
    Remove-Item -LiteralPath $tempZipPath -Force -ErrorAction SilentlyContinue
    if (Test-Path $staleBackupPath) {
        Remove-Item -LiteralPath $staleBackupPath -Force -ErrorAction SilentlyContinue
    }
}

function Test-ContentPackNeedsUpdate {
    param(
        [Parameter(Mandatory = $true)]
        [string]$SourceDir,
        [Parameter(Mandatory = $true)]
        [string]$DestinationPath
    )

    if (-not (Test-Path $DestinationPath)) {
        return $true
    }

    $destinationItem = Get-Item -LiteralPath $DestinationPath
    $newestSource = Get-ChildItem -LiteralPath $SourceDir -Recurse -File |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1

    if (-not $newestSource) {
        return $false
    }

    return $newestSource.LastWriteTimeUtc -gt $destinationItem.LastWriteTimeUtc
}

function Update-AndroidContentPacks {
    $assetResDir = Join-Path $projectRoot 'assets\res'
    $contentPacks = @(
        @{ Source = (Join-Path $projectRoot 'Projects\Android\jni\doomxr\wadsrc\static'); Destination = (Join-Path $assetResDir 'doomxr.pk3') },
        @{ Source = (Join-Path $projectRoot 'Projects\Android\jni\doomxr\wadsrc_extra\static'); Destination = (Join-Path $assetResDir 'game_support.pk3') },
        @{ Source = (Join-Path $projectRoot 'Projects\Android\jni\doomxr\wadsrc_lights\static'); Destination = (Join-Path $assetResDir 'lights.pk3') },
        @{ Source = (Join-Path $projectRoot 'Projects\Android\jni\doomxr\wadsrc_bm\static'); Destination = (Join-Path $assetResDir 'brightmaps.pk3') }
    )

    foreach ($pack in $contentPacks) {
        if (Test-ContentPackNeedsUpdate -SourceDir $pack.Source -DestinationPath $pack.Destination) {
            New-ContentPack -SourceDir $pack.Source -DestinationPath $pack.Destination
        }
    }
}

New-Item -ItemType Directory -Force -Path $env:GRADLE_USER_HOME | Out-Null
Ensure-GradleCache -GradleHome $env:GRADLE_USER_HOME
Update-AndroidContentPacks

Push-Location $androidProject
try {
    $task = if ($Configuration -ieq 'Release') { 'assembleRelease' } else { 'assembleDebug' }
    & .\gradlew.bat $task
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle task '$task' failed with exit code $LASTEXITCODE."
    }

    $variantDir = if ($Configuration -ieq 'Release') {
        Join-Path $androidBuildDir 'outputs\apk\release'
    } else {
        Join-Path $androidBuildDir 'outputs\apk\debug'
    }

    $apkPath = Get-BuiltApkPath -VariantDir $variantDir
    $artifactPath = Copy-BuiltApk -ApkPath $apkPath -Configuration $Configuration
    Write-Host "Copied APK to $artifactPath"

    if ($Action -ieq 'Install') {
        Install-QuestApk -ApkPath $apkPath
    }
}
finally {
    Pop-Location
}
