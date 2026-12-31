@echo off
cd /d "%~dp0"
call gradlew.bat build > build-log.txt 2>&1
if errorlevel 1 (
  echo ERROR. Send file build-log.txt to Claude.
) else (
  echo DONE. Your mod: build\libs\tsunami-1.0.0.jar
)
pause
