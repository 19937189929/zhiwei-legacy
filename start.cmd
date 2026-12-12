@echo off
rem 知微一键启动（Windows）：双击运行，或在命令行执行 start.cmd [参数]。参数与 start.ps1 相同。
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start.ps1" %*
if errorlevel 1 pause
