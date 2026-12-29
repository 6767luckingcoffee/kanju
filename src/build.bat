@echo off
chcp 65001 >nul
rem Thin wrapper. The real build logic lives in build.py (UTF-8 safe, no cmd quoting hell).
rem   python build.py --jdk ... --bt ... --jar ... --ks ... --kspass ... --out ...
python "%~dp0build.py" %*
if errorlevel 1 exit /b 1
exit /b 0
