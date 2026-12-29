@echo off
chcp 65001 >nul
rem Thin wrapper. Real logic is in build_pc.py (javac -> jlink -> pyinstaller -> zip).
rem   python build_pc.py --jdk D:\Apps\jdk-17 --name kanju-pc-1.0.0-win64 --out ..
python "%~dp0build_pc.py" %*
if errorlevel 1 exit /b 1
exit /b 0
