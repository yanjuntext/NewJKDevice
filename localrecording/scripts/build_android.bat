@echo off
setlocal

rem ====== config ======
set "NDK=D:\Android_System\AndroidSDK\ndk\27.0.12077973"
set "CMAKE=D:\Android_System\AndroidSDK\cmake\3.22.1\bin\cmake.exe"
set "NINJA_DIR=D:\Android_System\AndroidSDK\cmake\3.22.1\bin"
set "ABI=arm64-v8a"
set "ANDROID_PLATFORM=android-24"

if not "%~1"=="" set "ABI=%~1"

set "BUILD_DIR=build-%ABI%"

echo ==== configure [ABI=%ABI%] ====
set "PATH=%NINJA_DIR%;%PATH%"
"%CMAKE%" -B "%BUILD_DIR%" ^
  -DCMAKE_TOOLCHAIN_FILE="%NDK%\build\cmake\android.toolchain.cmake" ^
  -DANDROID_ABI=%ABI% ^
  -DANDROID_PLATFORM=%ANDROID_PLATFORM% ^
  -DANDROID_NDK="%NDK%" ^
  -DCMAKE_BUILD_TYPE=Release ^
  -G "Ninja"
if errorlevel 1 exit /b 1

echo ==== build ====
"%CMAKE%" --build "%BUILD_DIR%" --target jk_local_recording -j
if errorlevel 1 exit /b 1

echo ==== 16KB alignment check ====
set "READELF=%NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe"
if exist "%READELF%" (
    "%READELF%" -l "%BUILD_DIR%\libjk_local_recording.so" | findstr /C:"LOAD"
) else (
    echo [warn] llvm-readelf not found, skip check
)

echo ==== done: %BUILD_DIR%\libjk_local_recording.so ====
endlocal
