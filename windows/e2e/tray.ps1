# tray.ps1 PID quit : arrête le daemon, comme Windows à la fermeture de session.
# tray.ps1 PID menu : ouvre puis ferme le menu de l'icône.
$t = Add-Type -Name W -Namespace BD -PassThru -MemberDefinition '
[DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern IntPtr FindWindow(string c, string t);
[DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint p);
[DllImport("user32.dll")] public static extern IntPtr SendMessage(IntPtr h, uint m, IntPtr w, IntPtr l);
[DllImport("user32.dll")] public static extern bool PostMessage(IntPtr h, uint m, IntPtr w, IntPtr l);'
$h = $t::FindWindow('BloodDropTray', 'Blood Drop')
$owner = 0
[void]$t::GetWindowThreadProcessId($h, [ref]$owner)
if ($owner -ne $args[0]) { exit 1 } # jamais le daemon personnel
if ($args[1] -eq 'quit') { [void]$t::SendMessage($h, 0x11, [IntPtr]::Zero, [IntPtr]::Zero); exit 0 }
[void]$t::PostMessage($h, 0x8001, [IntPtr]::Zero, [IntPtr]0x205) # clic droit
Start-Sleep -Milliseconds 400
[void]$t::SendMessage($h, 0x1F, [IntPtr]::Zero, [IntPtr]::Zero) # WM_CANCELMODE
