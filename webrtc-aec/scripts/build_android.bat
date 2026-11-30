@echo off
setlocal enabledelayedexpansion

rem ====== 可配置项 ======
set "NDK=C:\Android\Sdk\ndk\27.2.12479018"
set "ABI=arm64-v8a"
set "BACKEND=stub"
set "ANDROID_PLATFORM=android-24"

if not "%~1"=="" set "ABI=%~1"
if not "%~2"=="" set "BACKEND=%~2"

set "BUILD_DIR=build-%ABI%-%BACKEND%"

echo ==== configure [ABI=%ABI% BACKEND=%BACKEND%] ====
cmake -B "%BUILD_DIR%" ^
  -DCMAKE_TOOLCHAIN_FILE="%NDK%\build\cmake\android.toolchain.cmake" ^
  -DANDROID_ABI=%ABI% ^
  -DANDROID_PLATFORM=%ANDROID_PLATFORM% ^
  -DANDROID_NDK="%NDK%" ^
  -DCMAKE_BUILD_TYPE=Release ^
  -DJK_AEC_BACKEND=%BACKEND% ^
  -G "Ninja"
if errorlevel 1 exit /b 1

echo ==== build ====
cmake --build "%BUILD_DIR%" --target jk_aec -j
if errorlevel 1 exit /b 1

echo ==== 16KB alignment check ====
set "READELF=%NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe"
if exist "%READELF%" (
    "%READELF%" -l "%BUILD_DIR%\libjk_aec.so" | findstr /C:"LOAD"
) else (
    echo [warn] llvm-readelf not found, skip check
)

echo ==== done: %BUILD_DIR%\libjk_aec.so ====
endlocal
