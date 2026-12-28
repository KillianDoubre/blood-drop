# tray.ps1 PID quit : arrête le daemon, comme Windows à la fermeture de session.
# tray.ps1 PID menu : ouvre puis ferme le menu de l'icône.
# tray.ps1 PID open : clic gauche sur l'icône.
$t = Add-Type -Name W -Namespace BD -PassThru -MemberDefinition '
[DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern IntPtr FindWindowEx(IntPtr p, IntPtr a, string c, string t);
[DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetClassName(IntPtr h, System.Text.StringBuilder s, int n);
[DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint p);
[DllImport("user32.dll")] public static extern IntPtr SendMessage(IntPtr h, uint m, IntPtr w, IntPtr l);
[DllImport("user32.dll")] public static extern bool PostMessage(IntPtr h, uint m, IntPtr w, IntPtr l);'
# Uniquement la fenêtre de ce processus : jamais le daemon personnel.
$h = [IntPtr]::Zero
do {
    $h = $t::FindWindowEx([IntPtr]::Zero, $h, [NullString]::Value, 'Blood Drop')
    $owner = 0
    [void]$t::GetWindowThreadProcessId($h, [ref]$owner)
    $name = New-Object Text.StringBuilder 99
    [void]$t::GetClassName($h, $name, 99)
} until ($h -eq [IntPtr]::Zero -or ($owner -eq $args[0] -and "$name" -like 'BloodDropTray*'))
if ($h -eq [IntPtr]::Zero) { exit 1 }
if ($args[1] -eq 'quit') { [void]$t::SendMessage($h, 0x11, [IntPtr]::Zero, [IntPtr]::Zero); exit 0 }
if ($args[1] -eq 'open') { [void]$t::SendMessage($h, 0x8001, [IntPtr]::Zero, [IntPtr]0x202); exit 0 }
[void]$t::PostMessage($h, 0x8001, [IntPtr]::Zero, [IntPtr]0x205) # clic droit
Start-Sleep -Milliseconds 400
[void]$t::SendMessage($h, 0x1F, [IntPtr]::Zero, [IntPtr]::Zero) # WM_CANCELMODE
