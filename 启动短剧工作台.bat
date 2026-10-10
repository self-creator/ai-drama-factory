@echo off
rem ============================================================
rem Drama Workbench launcher (one-click: PG + backend + frontend)
rem Creates a shortcut to this file on Desktop: 启动短剧工作台
rem ============================================================
title Drama Workbench
cd /d D:\project\code\ai-drama

rem 1) PostgreSQL (Windows service; harmless if already running)
net start postgresql-x64-18 >nul 2>&1

rem 2) Backend drama-server :8080 (skip if already listening)
netstat -ano | findstr "127.0.0.1:8080 " >nul 2>&1
if %errorlevel% NEQ 0 (
    set /p SILFLOW_KEY=<D:\project\code\ai-drama\ai-drama-backend\.silflow-key
    start "drama-server" cmd /k "cd /d D:\project\code\ai-drama\ai-drama-backend\drama-server && java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Ddrama.model.silflow.api-key=%SILFLOW_KEY% -jar target\drama-server-1.0.0.jar --server.port=8080"
)

rem 3) Frontend vite :5173 (skip if already listening)
netstat -ano | findstr "127.0.0.1:5173 " >nul 2>&1
if %errorlevel% NEQ 0 (
    start "frontend" cmd /k "cd /d D:\project\code\ai-drama\ai-drama-frontend && npm run dev"
)

rem 4) Open workbench page (wait a moment for vite to come up)
timeout /t 6 /nobreak >nul
start http://localhost:5173/novel-direct
exit
