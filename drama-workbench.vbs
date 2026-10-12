Option Explicit
' ============================================================
' Drama Workbench launcher - NO CONSOLE WINDOW version
'
' Starts PostgreSQL + backend(:8080) + frontend(:5173) with hidden
' windows, waits for vite, then opens http://localhost:5173/novel-direct
'
' Why .vbs: "cmd /k" keeps a console open and that console is the
' process parent - closing it kills java/node. WScript.Shell.Run with
' window-style 0 spawns detached processes with no window at all.
'
' Log  : %USERPROFILE%\Desktop\drama-workbench.log
'        %TEMP%\drama-backend.log / drama-frontend.log (service stdout)
' Usage: double click               -> normal start
'        wscript <this>.vbs dryrun  -> detect ports only, start nothing
'
' NOTE: ASCII-only on purpose. cscript/wscript decodes .vbs as ANSI
'       unless a UTF-16 BOM is present, so any non-ASCII byte here
'       turns into mojibake. Keep comments and log text in English.
' ============================================================

Dim sh, fso, q
Set sh  = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
q = Chr(34)

Dim home, tmpDir, repo, logPath, beLog, feLog, notes
notes = ""
home    = sh.ExpandEnvironmentStrings("%USERPROFILE%")
tmpDir  = sh.ExpandEnvironmentStrings("%TEMP%")
repo    = "D:\project\code\ai-drama"
logPath = home & "\Desktop\drama-workbench.log"
beLog   = tmpDir & "\drama-backend.log"
feLog   = tmpDir & "\drama-frontend.log"

Dim dryRun
dryRun = False
If WScript.Arguments.Count > 0 Then
    If LCase(WScript.Arguments(0)) = "dryrun" Then dryRun = True
End If

Function IIf(cond, a, b)
    If cond Then IIf = a Else IIf = b
End Function

Sub Log(msg)
    Dim ts
    Set ts = fso.OpenTextFile(logPath, 8, True)   ' 8 = ForAppending
    ts.WriteLine Now & "  " & msg
    ts.Close
End Sub

' Note(): Log() + collect into `notes`, which is shown in a MsgBox at
' the end. Everything below runs with window-style 0, so any skipped
' step (missing jar / missing vite / missing key) used to be invisible
' and looked exactly like a successful start. Silent degrade is not
' acceptable here - say what was skipped and why.
Sub Note(msg)
    Log "[WARN] " & msg
    notes = notes & "  - " & msg & vbCrLf
End Sub

Function PortListening(port)
    Dim tmpF, cmd
    tmpF = tmpDir & "\drama-port-" & port & ".tmp"
    ' /C: makes findstr treat the string literally - without it a space
    ' would be read as a separator between multiple search terms.
    cmd  = "cmd /c netstat -ano | findstr /C:" & q & "127.0.0.1:" & port & " " & q & _
           " | findstr LISTENING > " & q & tmpF & q
    sh.Run cmd, 0, True
    PortListening = False
    If fso.FileExists(tmpF) Then
        If fso.GetFile(tmpF).Size > 0 Then PortListening = True
    End If
End Function

' ---- reset log ----
Dim ts0
Set ts0 = fso.OpenTextFile(logPath, 2, True)      ' 2 = ForWriting
ts0.WriteLine "=== " & Now & " === (vbs launcher, no-console" & _
              IIf(dryRun, ", DRYRUN", "") & ")"
ts0.Close

' ---- resolve executables (prefer absolute path: a double-clicked
'      script does NOT inherit the agent session PATH) ----
Dim javaExe, nodeExe
javaExe = "D:\soft\jdk-21\bin\java.exe"
If Not fso.FileExists(javaExe) Then
    javaExe = "java"
    Note "java.exe not found at D:\soft\jdk-21\bin\java.exe, falling back to PATH 'java'"
End If
nodeExe = "C:\Users\Administrator\.workbuddy\binaries\node\versions\22.22.2-6\node.exe"
If Not fso.FileExists(nodeExe) Then
    nodeExe = "node"
    Note "node.exe not found at the managed path, falling back to PATH 'node'"
End If
Log "javaExe=" & javaExe
Log "nodeExe=" & nodeExe

' ---- 1) PostgreSQL (Windows service; harmless if already running) ----
If dryRun Then
    Log "[dryrun] skip: net start postgresql-x64-18"
Else
    sh.Run "cmd /c net start postgresql-x64-18 >> " & q & logPath & q & " 2>&1", 0, True
End If

' ---- read siliconflow api key (same source as the .bat) ----
Dim keyPath, key, kts
keyPath = repo & "\ai-drama-backend\.silflow-key"
key = ""
If fso.FileExists(keyPath) Then
    Set kts = fso.OpenTextFile(keyPath, 1, False)  ' 1 = ForReading
    If Not kts.AtEndOfStream Then key = Trim(kts.ReadLine)
    kts.Close
    Log "api-key loaded, len=" & Len(key)
Else
    Note ".silflow-key missing -> real providers will fail auth"
End If

' ---- 2) backend :8080 (skip when already listening) ----
Dim cmdBe, jarPath
jarPath = repo & "\ai-drama-backend\drama-server\target\drama-server-1.0.0.jar"
If PortListening("8080") Then
    Log "backend already running on 8080, skip"
ElseIf Not fso.FileExists(jarPath) Then
    Note "backend jar missing -> backend NOT started (run mvn package): " & jarPath
Else
    cmdBe = "cmd /c cd /d " & q & repo & "\ai-drama-backend\drama-server" & q & _
            " && " & q & javaExe & q & _
            " -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8" & _
            " -Ddrama.model.silflow.api-key=" & key & _
            " -jar target\drama-server-1.0.0.jar --server.port=8080" & _
            " > " & q & beLog & q & " 2>&1"
    If dryRun Then
        Log "[dryrun] would start backend: " & cmdBe
    Else
        Log "starting backend..."
        sh.Run cmdBe, 0, False
    End If
End If

' ---- 3) frontend vite :5173 (skip when already listening) ----
Dim cmdFe, vitePath
vitePath = repo & "\ai-drama-frontend\node_modules\vite\bin\vite.js"
If PortListening("5173") Then
    Log "frontend already running on 5173, skip"
ElseIf Not fso.FileExists(vitePath) Then
    Note "vite not installed -> frontend NOT started (run npm i in ai-drama-frontend): " & vitePath
Else
    cmdFe = "cmd /c cd /d " & q & repo & "\ai-drama-frontend" & q & _
            " && " & q & nodeExe & q & _
            " node_modules\vite\bin\vite.js --port 5173 --strictPort" & _
            " > " & q & feLog & q & " 2>&1"
    If dryRun Then
        Log "[dryrun] would start frontend: " & cmdFe
    Else
        Log "starting frontend..."
        sh.Run cmdFe, 0, False
    End If
End If

' ---- 3.5) H3 WebUI :7860 (video generation; idempotent) ----
'      Why it belongs here: H3 used to be started by a one-shot scheduled
'      task, but when such a task finishes Windows posts a console CLOSE
'      event to whatever it spawned -- h3-workbench dies with
'      "forrtl: error (200): program aborting due to window-CLOSE event".
'      A plain hidden Run (same shape as the backend above) survives.
'      Env vars are copied from start_webui.bat; H3_PERSISTENT_WEIGHTS=0
'      and H3_DEVICE_RESIDENT_HIDDEN=0 are NOT optional (segfault fix).
'      H3 idles at ~0 MB VRAM, so keeping it resident does not fight with
'      Qwen for GPU -- the app switches between them by HTTP port.
Dim h3Home, h3Exe, h3Log, cmdH3
h3Home = "D:\soft\MinimaxH3-ONNX"
h3Exe  = h3Home & "\.venv\Scripts\h3-workbench.exe"
h3Log  = tmpDir & "\h3-webui-silent.log"
If PortListening("7860") Then
    Log "H3 already running on 7860, skip"
ElseIf Not fso.FileExists(h3Exe) Then
    Note "h3-workbench.exe not found -> H3 WebUI NOT started: " & h3Exe
Else
    cmdH3 = "cmd /c cd /d " & q & h3Home & q & _
            " && set " & q & "PYTHONPATH=" & h3Home & "\src" & q & _
            " && set " & q & "H3_VALIDATE_FINITE=1" & q & _
            " && set " & q & "H3_PERSISTENT_WEIGHTS=0" & q & _
            " && set " & q & "H3_DEVICE_RESIDENT_HIDDEN=0" & q & _
            " && set " & q & "PATH=" & h3Home & "\.h3-workbench\bin;%PATH%" & q & _
            " && " & q & h3Exe & q & _
            " --host 127.0.0.1 --port 7860 --workspace " & q & h3Home & q & _
            " > " & q & h3Log & q & " 2>&1"
    If dryRun Then
        Log "[dryrun] would start H3: " & cmdH3
    Else
        Log "starting H3..."
        sh.Run cmdH3, 0, False
    End If
End If

' ---- 3.6) ComfyUI :8188 (image/video gen; GPU service) ----
'      Same hidden-Run shape as H3 so it survives (a console child
'      dies on window-close). Flags mirror start_comfyui.bat:
'      64G RAM leverage (disable-mmap/disable-fast-disk/high-ram) +
'      ffmpeg8 DLLs + OpenMP/llama runtime clash fix.
Dim comfyHome, comfyPy, comfyLog, cmdComfy, comfyPath
comfyHome = "D:\soft\ComfyUI"
comfyPy   = comfyHome & "\venv\Scripts\python.exe"
comfyLog  = tmpDir & "\comfyui-silent.log"

' ---- which ffmpeg does ComfyUI get? (VHS and friends just call "ffmpeg") ----
' This used to hardcode D:\soft\ffmpeg8-shared\bin FIRST. On this box that
' package is completely dead: every exe in it aborts with 0xC0000135 because
' System32 has ZERO api-ms-win-crt-* files, and LoadLibrary on its DLLs
' (avcodec-62 etc.) fails too. Net effect: each launch popped a Windows
' "can't start ffmpeg.exe" dialog while ComfyUI itself still came up fine -
' because ffmpeg is only needed when actually writing a video.
' Order: explicit %FFMPEG_PATH% -> repo bundled (same ffmpeg the backend
' resolves in FfmpegPathBootstrap, so one video never crosses two builds)
' -> H3 bundled 6.1.1 (the only one shipping ffprobe.exe) -> gyan 6.1.1.
' The broken dir is appended LAST below: harmless today, self-heals if the
' CRT is ever installed.
Dim ffmpegBin, ffCand(3), ffItem
ffCand(0) = sh.ExpandEnvironmentStrings("%FFMPEG_PATH%")
ffCand(1) = repo & "\ai-drama-backend\.tools\ffmpeg"
ffCand(2) = "D:\soft\MinimaxH3-ONNX\.h3-workbench\bin"
ffCand(3) = "D:\soft\ffmpeg"
ffmpegBin = ""
For Each ffItem In ffCand
    If ffItem <> "" And InStr(1, ffItem, "%") = 0 Then
        If fso.FileExists(ffItem & "\ffmpeg.exe") Then
            ffmpegBin = ffItem
            Exit For
        End If
    End If
Next
Log "ffmpegBin=" & ffmpegBin
If ffmpegBin <> "" Then
    comfyPath = ffmpegBin & ";D:\soft\ffmpeg8-shared\bin;%PATH%"
Else
    comfyPath = "D:\soft\ffmpeg8-shared\bin;%PATH%"
    Note "no usable ffmpeg found -> ComfyUI video nodes will fail to write video"
End If
If PortListening("8188") Then
    Log "ComfyUI already running on 8188, skip"
ElseIf Not fso.FileExists(comfyPy) Then
    Note "ComfyUI venv python not found -> ComfyUI NOT started: " & comfyPy
Else
    cmdComfy = "cmd /c cd /d " & q & comfyHome & q & _
            " && set " & q & "PATH=" & comfyPath & q & _
            " && set " & q & "KMP_DUPLICATE_LIB_OK=TRUE" & q & _
            " && " & q & comfyPy & q & _
            " main.py --windows-standalone-build --disable-metadata --disable-mmap --disable-fast-disk --high-ram" & _
            " > " & q & comfyLog & q & " 2>&1"
    If dryRun Then
        Log "[dryrun] would start ComfyUI: " & cmdComfy
    Else
        Log "starting ComfyUI..."
        sh.Run cmdComfy, 0, False
    End If
End If

' ---- 3.7) llama-server :8081 (local Qwen 27B, novel writing) ----
'      NOT started here anymore (2026-10-11): llama was resident and
'      pinned ~13 GB RAM even when no novel was being written. It is now
'      pulled up on demand by the backend (ensureLocalLlm) and stopped
'      right after each writing job, so memory is only held during writes.
'      Keep the block below as a reference in case manual startup is needed:
'        cd /d D:\soft\llama.cpp && llama-server.exe -m
'          D:\soft\ComfyUI\models\LLM\QQZ2026\...\Qwen3.8-27B-...-MTP.gguf
'          -ngl 22 -c 8192 -t 12 --host 127.0.0.1 --port 8081 --no-reasoning-preserve


' ---- 4) wait for vite, then open the page ----
Dim waited
waited = 0
Do While waited < 90
    If PortListening("5173") Then Exit Do
    WScript.Sleep 3000
    waited = waited + 3
Loop

If PortListening("5173") Then
    Log "vite is up (waited " & waited & "s)"
Else
    Note "vite did not come up after " & waited & "s -> the page will not load"
End If

If dryRun Then
    Log "[dryrun] skip: open http://localhost:5173/novel-direct"
Else
    sh.Run "http://localhost:5173/novel-direct", 1, False
End If

If notes <> "" Then
    Log "[done] completed WITH warnings"
    If Not dryRun Then
        MsgBox "Started, but something was skipped:" & vbCrLf & vbCrLf & notes & _
               vbCrLf & "Full log: " & logPath, 48, "Drama Workbench"
    End If
Else
    Log "done."
End If
