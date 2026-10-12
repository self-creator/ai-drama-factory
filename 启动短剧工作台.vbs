Option Explicit
' ============================================================
' Repo-root launcher shim - the file NAME is Chinese on purpose, so
' that double-clicking the familiar Chinese name from ANY folder
' (repo root included) lands here instead of "file not found".
'
' Why this file exists: the real launcher only existed as
' D:\project\code\ai-drama\drama-workbench.vbs (English name) while
' every habit and every desktop icon used the Chinese name, so
' double-clicking the Chinese name inside the repo gave a bare
' "file not found". This shim removes that trap: resolve the folder
' the user actually clicked in FIRST, then the known absolute path,
' and when neither resolves, name every path that was checked
' instead of failing silently.
'
' Content is ASCII-only ON PURPOSE: wscript decodes .vbs as ANSI
' (cp936) unless the file carries a UTF-16 BOM, so a UTF-8 Chinese
' string here becomes mojibake and FileExists silently fails. The
' Chinese name of THIS file is fine - filenames are the OS layer.
' ============================================================

Dim sh, fso, here, target, i
Set sh  = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
here    = fso.GetParentFolderName(WScript.ScriptFullName)

Dim candidates(1)
candidates(0) = here & "\drama-workbench.vbs"
candidates(1) = "D:\project\code\ai-drama\drama-workbench.vbs"

target = ""
For i = 0 To UBound(candidates)
    If fso.FileExists(candidates(i)) Then
        target = candidates(i)
        Exit For
    End If
Next

If target <> "" Then
    sh.Run "wscript.exe " & Chr(34) & target & Chr(34), 0, False
Else
    MsgBox "Launcher not found. Checked these paths:" & vbCrLf & _
           candidates(0) & vbCrLf & _
           candidates(1), 16, "Drama Workbench"
End If
