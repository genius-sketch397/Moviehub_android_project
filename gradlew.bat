@echo off
setlocal
set GRADLE_VERSION=8.7
if not defined GRADLE_USER_HOME set GRADLE_USER_HOME=%USERPROFILE%\.gradle
set GRADLE_HOME_DIR=%GRADLE_USER_HOME%\moviehub\gradle-%GRADLE_VERSION%
if not exist "%GRADLE_HOME_DIR%\bin\gradle.bat" (
  if not exist "%GRADLE_USER_HOME%\moviehub" mkdir "%GRADLE_USER_HOME%\moviehub"
  powershell -NoProfile -ExecutionPolicy Bypass -Command "$u='https://services.gradle.org/distributions/gradle-%GRADLE_VERSION%-bin.zip'; $z=Join-Path $env:GRADLE_USER_HOME 'moviehub\gradle.zip'; Invoke-WebRequest $u -OutFile $z; Expand-Archive -Force $z (Join-Path $env:GRADLE_USER_HOME 'moviehub'); Remove-Item $z"
)
call "%GRADLE_HOME_DIR%\bin\gradle.bat" -p "%~dp0" %*
exit /b %ERRORLEVEL%
