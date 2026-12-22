@echo off
setlocal
set VERSION=8.11.1
set EXPECTED_SHA256=f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6
where gradle >nul 2>nul
if %ERRORLEVEL% EQU 0 (
  for /f "tokens=2" %%V in ('gradle --version ^| findstr /b Gradle') do set CURRENT=%%V
  if "%CURRENT%"=="%VERSION%" gradle %*
  if "%CURRENT%"=="%VERSION%" exit /b %ERRORLEVEL%
)
set GH=%USERPROFILE%\.gradle
if not "%GRADLE_USER_HOME%"=="" set GH=%GRADLE_USER_HOME%
set ROOT=%GH%\wrapper\dists\saeed-bootstrap-%VERSION%
set ZIP=%ROOT%\gradle-%VERSION%-bin.zip
set BIN=%ROOT%\gradle-%VERSION%\bin\gradle.bat
if not exist "%BIN%" (
  if not exist "%ROOT%" mkdir "%ROOT%"
  if not exist "%ZIP%" (
    powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; $u='https://services.gradle.org/distributions/gradle-%VERSION%-bin.zip'; Invoke-WebRequest $u -OutFile '%ZIP%'"
    if errorlevel 1 exit /b 1
  )
  powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; $expected='%EXPECTED_SHA256%'; $actual=(Get-FileHash '%ZIP%' -Algorithm SHA256).Hash.ToLower(); if ($expected -ne $actual) { Remove-Item '%ZIP%'; throw 'Gradle SHA-256 mismatch' }; Expand-Archive -Force '%ZIP%' '%ROOT%'"
  if errorlevel 1 exit /b 1
)
if not exist "%BIN%" exit /b 2
call "%BIN%" %*
exit /b %ERRORLEVEL%
