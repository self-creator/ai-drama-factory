@echo off
REM ============================================================
REM start_llama_server.bat - Local Qwen3.8-27B llama-server :8081
REM Used by drama-server "generateNovel" (provider=local, default).
REM ngl auto-picked by free VRAM (measured table, see local-qwen-novel skill):
REM   free >=10.5GB -> 28 | >=8.5GB -> 22 | >=6.5GB -> 16 | >=4.5GB -> 8 | else CPU
REM ============================================================
setlocal
set MODEL=D:\soft\ComfyUI\models\LLM\QQZ2026\Qwen3.8-27B-ZeroRefusal-UD-IQ4_XS-MTP-GGUF\Qwen3.8-27B-ZeroRefusal-UD-IQ4_XS-V3-Final-MTP.gguf
set LLAMA=D:\soft\llama.cpp\llama-server.exe
set PORT=8081
set CTX=8192
set THREADS=12

REM skip if already running on this port
netstat -ano | findstr "127.0.0.1:%PORT% " >nul 2>&1
if %errorlevel%==0 (
    echo llama-server already listening on port %PORT%, nothing to do.
    exit /b 0
)

for /f "delims=" %%a in ('powershell -NoProfile -Command "$f=[int](nvidia-smi --query-gpu=memory.free --format=csv,noheader,nounits); if($f -ge 10752){28}elseif($f -ge 8704){22}elseif($f -ge 6656){16}elseif($f -ge 4608){8}else{0}"') do set NGL=%%a
echo Free VRAM check done. Offloading %NGL% layers to GPU.

"%LLAMA%" -m "%MODEL%" -ngl %NGL% -c %CTX% -t %THREADS% --host 127.0.0.1 --port %PORT% --no-reasoning-preserve
endlocal
