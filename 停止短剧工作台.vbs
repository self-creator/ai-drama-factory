Option Explicit
' ============================================================
' Repo-root stopper shim - the file NAME is Chinese on purpose, so
' that double-clicking the familiar Chinese name from ANY folder
' (repo root included) works. Same resolution order and the same ASCII-only rule as the launcher
' shim sitting next to it. All real logic stays in stop-workbench.vbs.
' ============================================================

Dim sh, fso, here, target, i
Set sh  = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
here    = fso.GetParentFolderName(WScript.ScriptFullName)

Dim candidates(1)
candidates(0) = here & "\stop-workbench.vbs"
candidates(1) = "D:\project\code\ai-drama\stop-workbench.vbs"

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
    MsgBox "Stopper not found. Checked these paths:" & vbCrLf & _
           candidates(0) & vbCrLf & _
           candidates(1), 16, "Drama Workbench"
End If
