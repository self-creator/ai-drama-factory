@echo off
rem ============================================================
rem Drama Workbench launcher (one-click: PG + backend + frontend)
rem Desktop copy of D:\project\code\ai-drama\启动短剧工作台.bat
rem Log: %USERPROFILE%\Desktop\drama-workbench.log
rem ============================================================
title Drama Workbench
setlocal EnableDelayedExpansion
cd /d D:\project\code\ai-drama

set "LOG=%USERPROFILE%\Desktop\drama-workbench.log"
echo === %DATE% %TIME% === > "%LOG%"

rem Full paths: user PATH has NO node (agent session only) -> must not rely on npm in PATH
set "NODE=C:\Users\Administrator\.workbuddy\binaries\node\versions\22.22.2-6\node.exe"
if not exist "%NODE%" set "NODE=C:\Users\Administrator\.workbuddy\binaries\node\versions\22.22.2-6\node.exe"

rem 1) PostgreSQL (Windows service; harmless if already running)
net start postgresql-x64-18 >> "%LOG%" 2>&1

rem 2) Backend drama-server :8080 (skip if already listening)
netstat -ano | findstr "127.0.0.1:8080 " | findstr "LISTENING" >nul 2>&1
if %errorlevel% NEQ 0 (
    set "SILFLOW_KEY="
    if exist "D:\project\code\ai-drama\ai-drama-backend\.silflow-key" (
        set /p SILFLOW_KEY=<D:\project\code\ai-drama\ai-drama-backend\.silflow-key
    ) else (
        echo [WARN] .silflow-key missing >> "%LOG%"
    )
    echo starting backend... >> "%LOG%"
    start "drama-server" cmd /k "cd /d D:\project\code\ai-drama\ai-drama-backend\drama-server && java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Ddrama.model.silflow.api-key=!SILFLOW_KEY! -jar target\drama-server-1.0.0.jar --server.port=8080"
) else (
    echo backend already running, skip >> "%LOG%"
)

rem 3) Frontend vite :5173 (skip if already listening); run vite directly via node, no npm
netstat -ano | findstr "127.0.0.1:5173 " | findstr "LISTENING" >nul 2>&1
if %errorlevel% NEQ 0 (
    if not exist "%NODE%" (
        echo [ERROR] node.exe not found at %NODE% >> "%LOG%"
    ) else (
        echo starting frontend... >> "%LOG%"
        start "frontend" cmd /k "cd /d D:\project\code\ai-drama\ai-drama-frontend && %NODE% node_modules\vite\bin\vite.js --port 5173 --strictPort"
    )
) else (
    echo frontend already running, skip >> "%LOG%"
)

rem 4) Wait for vite then open page (max ~90s)
echo waiting for vite... >> "%LOG%"
set /a waited=0
:waitvite
netstat -ano | findstr "127.0.0.1:5173 " | findstr "LISTENING" >nul 2>&1
if %errorlevel% EQU 0 goto openpage
timeout /t 3 /nobreak >nul 2>&1
set /a waited+=3
if %waited% LSS 90 goto waitvite
echo [WARN] vite not up after 90s, open page anyway >> "%LOG%"

:openpage
start http://localhost:5173/novel-direct
echo done. >> "%LOG%"
exit
