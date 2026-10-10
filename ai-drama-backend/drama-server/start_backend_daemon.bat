@echo off
rem Backend daemon launcher for scheduled-task host (survives agent session reaping).
rem Mirrors drama-workbench.vbs backend section: cwd=drama-server, key from ..\.silflow-key.
cd /d %~dp0
set /p SILFLOW_KEY=<..\.silflow-key
"D:\soft\jdk-21\bin\java.exe" -Ddrama.model.silflow.api-key=%SILFLOW_KEY% -jar target\drama-server-1.0.0.jar --server.port=8080 >> "%TEMP%\drama-backend-daemon.log" 2>&1
