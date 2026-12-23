@echo off
cd /d "%~dp0"
set "ADB=D:\AndroidBuildTools\android-sdk\platform-tools\adb.exe"
if not exist "%ADB%" set "ADB=%ANDROID_HOME%\platform-tools\adb.exe"
"%ADB%" get-state || goto failed
"%ADB%" reverse tcp:8075 tcp:8075 || goto failed
"%ADB%" install -r "android\app\build\outputs\apk\debug\app-debug.apk" || goto failed
"%ADB%" shell am start -n cn.songyu.mall/.MainActivity || goto failed
echo App installed. Keep the USB connection and the mall server running.
pause
exit /b 0
:failed
echo Check the Android SDK, APK and USB debugging connection. Connect one authorized device.
pause
exit /b 1
