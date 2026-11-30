@echo off
setlocal enabledelayedexpansion

rem ====== 可配置项 ======
set "NDK=C:\Android\Sdk\ndk\27.2.12479018"
set "ABI=arm64-v8a"
set "AP_VERSION=v1.3"
set "AP_URL=https://gitlab.freedesktop.org/pulseaudio/webrtc-audio-processing.git"

if not "%~1"=="" set "ABI=%~1"

set "ROOT=%~dp0.."
set "AP_SRC=%ROOT%\third_party\webrtc-audio-processing"
set "PREFIX=%ROOT%\third_party\install-%ABI%"

set "HOST_TAG=windows-x86_64"
set "NDK_BIN=%NDK%\toolchains\llvm\prebuilt\%HOST_TAG%\bin"
set "PATH=%NDK_BIN%;%PATH%"

if "%ABI%"=="arm64-v8a"   set "CROSS=%ROOT%\third_party\cross\android-arm64.ini"
if "%ABI%"=="armeabi-v7a" set "CROSS=%ROOT%\third_party\cross\android-armv7.ini"
if not defined CROSS (
    echo unsupported ABI: %ABI% ^(arm64-v8a^|armeabi-v7a^)
    exit /b 1
)

rem ====== 拉取源码 ======
if not exist "%AP_SRC%\.git" (
    echo ==== clone webrtc-audio-processing (%AP_VERSION%) ====
    git clone --depth 1 --branch %AP_VERSION% %AP_URL% "%AP_SRC%"
    if errorlevel 1 exit /b 1
) else (
    echo ==== reuse existing source at %AP_SRC% ====
)

rem ====== meson 配置 & 编译 ======
set "BUILD_DIR=%ROOT%\third_party\build-ap-%ABI%"
echo ==== meson setup (%ABI% -^> %BUILD_DIR%) ====
meson setup "%BUILD_DIR%" "%AP_SRC%" ^
  --cross-file "%CROSS%" ^
  --buildtype release ^
  --default-library static ^
  --prefix "%PREFIX%" ^
  -Dbuild_tests=false ^
  -Dcpp_std=c++17
if errorlevel 1 exit /b 1

echo ==== meson compile ====
meson compile -C "%BUILD_DIR%"
if errorlevel 1 exit /b 1

echo ==== meson install -^> %PREFIX% ====
meson install -C "%BUILD_DIR%"
if errorlevel 1 exit /b 1

echo ==== done ====
echo include: %PREFIX%\include
echo lib:     %PREFIX%\lib
echo.
echo next build libjk_aec.so:
echo   cmake -B build-%ABI%-webrtc ^
echo     -DCMAKE_TOOLCHAIN_FILE=%NDK%\build\cmake\android.toolchain.cmake ^
echo     -DANDROID_ABI=%ABI% -DANDROID_PLATFORM=android-24 ^
echo     -DJK_AEC_BACKEND=webrtc ^
echo     -DJK_AEC_WEBRTC_AP_INCLUDE_DIR=%PREFIX%\include ^
echo     -DJK_AEC_WEBRTC_AP_LIBRARY_DIR=%PREFIX%\lib
endlocal
