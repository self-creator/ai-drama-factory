Option Explicit
' ============================================================
' Drama Workbench STOPPER - stops ALL workbench-related services:
'   backend(:8080) + frontend(:5173) + ComfyUI(:8188)
'   + H3 WebUI(:7860) + llama-server(:8081).
'   PostgreSQL is left alone (database service, not GPU).
'
' Kills by PID resolved from the listening port, so it can never
' hit another project's java/node.
'
' Log  : %USERPROFILE%\Desktop\drama-workbench.log
' Usage: double click               -> stop both, show result
'        wscript <this>.vbs dryrun  -> report only, kill nothing
'
' NOTE: ASCII-only on purpose. wscript decodes .vbs as ANSI (cp936)
'       unless a UTF-16 BOM is present - any non-ASCII byte here
'       becomes mojibake. Keep comments and messages in English.
' ============================================================

Dim sh, fso, q
Set sh  = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
q = Chr(34)

Dim tmpDir, logPath
tmpDir  = sh.ExpandEnvironmentStrings("%TEMP%")
logPath = sh.ExpandEnvironmentStrings("%USERPROFILE%") & "\Desktop\drama-workbench.log"

Dim dryRun
dryRun = False
If WScript.Arguments.Count > 0 Then
    If LCase(WScript.Arguments(0)) = "dryrun" Then dryRun = True
End If

Sub Log(msg)
    Dim ts
    Set ts = fso.OpenTextFile(logPath, 8, True)   ' 8 = ForAppending
    ts.WriteLine Now & "  " & msg
    ts.Close
End Sub

' Returns the PID listening on 127.0.0.1:<port>, or "" when nobody is.
Function PidOnPort(port)
    Dim tmpF, cmd, ts, line, parts
    tmpF = tmpDir & "\drama-stop-" & port & ".tmp"
    ' /C: keeps findstr from treating the trailing space as a separator
    cmd  = "cmd /c netstat -ano | findstr /C:" & q & "127.0.0.1:" & port & " " & q & _
           " | findstr LISTENING > " & q & tmpF & q
    sh.Run cmd, 0, True
    PidOnPort = ""
    If fso.FileExists(tmpF) Then
        If fso.GetFile(tmpF).Size > 0 Then
            Set ts = fso.OpenTextFile(tmpF, 1, False)   ' 1 = ForReading
            line = Trim(ts.ReadLine)
            ts.Close
            parts = Split(line, " ")
            If UBound(parts) >= 0 Then PidOnPort = Trim(parts(UBound(parts)))
        End If
    End If
End Function

Log "=== stop-workbench (dryrun=" & dryRun & ") ==="

Dim ports, i, port, pid, report
ports = Array("8080", "5173", "8188", "7860", "8081")
report = ""

For i = 0 To UBound(ports)
    port = ports(i)
    pid  = PidOnPort(port)
    If IsNumeric(pid) And pid <> "" Then
        If CLng(pid) > 0 Then
            If dryRun Then
                report = report & "port " & port & " -> pid " & pid & " (dryrun, not killed)" & vbCrLf
                Log "[dryrun] would kill port " & port & " pid " & pid
            Else
                sh.Run "cmd /c taskkill /F /PID " & pid & " >> " & q & logPath & q & " 2>&1", 0, True
                report = report & "port " & port & " -> pid " & pid & " STOPPED" & vbCrLf
                Log "killed port " & port & " pid " & pid
            End If
        Else
            report = report & "port " & port & " -> pid " & pid & " rejected (not a usable pid)" & vbCrLf
            Log "rejected suspicious pid on port " & port & ": " & pid
        End If
    Else
        report = report & "port " & port & " -> not running" & vbCrLf
        Log "port " & port & " not listening, nothing to stop"
    End If
Next

report = report & vbCrLf & "PostgreSQL left untouched (database service)."

If dryRun Then
    Log "[dryrun] done."
Else
    Log "done."
End If

MsgBox report, 64, "Drama Workbench - stop"
