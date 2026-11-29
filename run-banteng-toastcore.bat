@echo off
setlocal

set "BANTENG_DIR=%~dp0"
set "TOASTCORE_DATABASE=%USERPROFILE%\src\toastcore\toastcore.db"
if not "%~1"=="" set "TOASTCORE_DATABASE=%~1"
for %%D in ("%TOASTCORE_DATABASE%") do (
  set "TOASTCORE_DATABASE=%%~fD"
  set "TOASTCORE_DIRECTORY=%%~dpD"
)
set "BANTENG_PROMOTE_NUMBERS=false"
if not "%~2"=="" set "BANTENG_PROMOTE_NUMBERS=%~2"
set "TOASTCORE_CHECKPOINT=%TOASTCORE_DATABASE%.new"

if not exist "%TOASTCORE_DATABASE%" (
  echo Database not found: "%TOASTCORE_DATABASE%" 1>&2
  exit /b 66
)

pushd "%BANTENG_DIR%" || exit /b 1
call "%BANTENG_DIR%gradlew.bat" --no-daemon installDist
if errorlevel 1 (
  popd
  exit /b %ERRORLEVEL%
)
set /p "JAVA_HOME=" < "build\launcher-java-home.txt"
:choose_run_directory
set "BANTENG_RUN_DIR=%TEMP%\banteng-%RANDOM%-%RANDOM%"
if exist "%BANTENG_RUN_DIR%" goto choose_run_directory
xcopy "%BANTENG_DIR%build\install\banteng\*" "%BANTENG_RUN_DIR%\" /E /I /Q >nul
if errorlevel 1 (
  popd
  exit /b 1
)
rem Run from the database's directory, as ToastStunt does, so its files/ directory resolves.
pushd "%TOASTCORE_DIRECTORY%" || (
  popd
  exit /b 1
)
call "%BANTENG_RUN_DIR%\bin\banteng.bat" --database "%TOASTCORE_DATABASE%" --checkpoint "%TOASTCORE_CHECKPOINT%" --listen-address 127.0.0.1 --port 7777 --promote-numbers=%BANTENG_PROMOTE_NUMBERS%
set "BANTENG_EXIT_CODE=%ERRORLEVEL%"
popd
popd

exit /b %BANTENG_EXIT_CODE%
