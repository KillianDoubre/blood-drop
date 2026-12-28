# window.ps1 PID action [a b c] : pilote la fenêtre d'un processus de test. Coordonnées en 96 ppp.
#   click x y [brouillon écrit aussitôt] | drag x y x2 | type texte | paste texte | key code | shot fichier.png | wait
param([int]$Id, [string]$Action, [string]$A, [string]$B, [string]$C)
Add-Type -ReferencedAssemblies System.Drawing -TypeDefinition '
using System; using System.Drawing; using System.Runtime.InteropServices; using System.Text;
public static class BD {
  public delegate bool Each(IntPtr h, IntPtr l);
  [StructLayout(LayoutKind.Sequential)] public struct Box { public int L, T, R, B; }
  [DllImport("user32.dll")] public static extern bool EnumWindows(Each f, IntPtr l);
  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint p);
  [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetClassName(IntPtr h, StringBuilder s, int n);
  [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
  [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern IntPtr SendMessage(IntPtr h, uint m, IntPtr w, string l);
  [DllImport("user32.dll")] public static extern IntPtr SendMessage(IntPtr h, uint m, IntPtr w, IntPtr l);
  [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern IntPtr FindWindowEx(IntPtr p, IntPtr a, string c, string t);
  [DllImport("user32.dll")] public static extern uint GetDpiForWindow(IntPtr h);
  [DllImport("user32.dll")] public static extern bool GetClientRect(IntPtr h, out Box r);
  [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr h, IntPtr dc, uint f);
  [DllImport("user32.dll")] public static extern bool SetProcessDpiAwarenessContext(IntPtr v);
  public static IntPtr Find(uint id) {
    IntPtr found = IntPtr.Zero;
    EnumWindows((h, l) => { uint p; GetWindowThreadProcessId(h, out p); var s = new StringBuilder(99); GetClassName(h, s, 99);
      if (p == id && s.ToString().StartsWith("BloodDropWindow") && IsWindowVisible(h)) found = h; return true; }, IntPtr.Zero);
    return found;
  }
  public static void Shot(IntPtr h, string file) {
    Box r; GetClientRect(h, out r);
    using (var b = new Bitmap(r.R, r.B)) { using (var g = Graphics.FromImage(b)) { var dc = g.GetHdc(); PrintWindow(h, dc, 3); g.ReleaseHdc(dc); } b.Save(file); }
  }
}'
[void][BD]::SetProcessDpiAwarenessContext([IntPtr]-4)
function Get-Edit { [BD]::FindWindowEx($h, [IntPtr]::Zero, 'Edit', [NullString]::Value) }
$h = [IntPtr]::Zero
for ($i = 0; $i -lt 50 -and $h -eq [IntPtr]::Zero; $i++) { $h = [BD]::Find($Id); if ($h -eq [IntPtr]::Zero) { Start-Sleep -Milliseconds 100 } }
if ($h -eq [IntPtr]::Zero) { exit 1 }
$k = [BD]::GetDpiForWindow($h) / 96
function Send-Mouse([int]$m, [int]$w, [double]$x, [double]$y) { [void][BD]::SendMessage($h, $m, [IntPtr]$w, [IntPtr](([int]($y * $k) -shl 16) -bor [int]($x * $k))) }
switch ($Action) {
    'click' { Send-Mouse 0x201 1 $A $B; Send-Mouse 0x202 0 $A $B; if ($C) { [void][BD]::SendMessage((Get-Edit), 0xC, [IntPtr]::Zero, $C) } }
    'drag' { Send-Mouse 0x201 1 $A $B; for ($i = 1; $i -le 10; $i++) { Send-Mouse 0x200 1 ([double]$A + ([double]$C - [double]$A) * $i / 10) $B; Start-Sleep -Milliseconds 15 }; Send-Mouse 0x202 0 $C $B; Start-Sleep -Milliseconds 300 }
    'type' { [void][BD]::SendMessage((Get-Edit), 0xC, [IntPtr]::Zero, $A) }
    'paste' { [void][BD]::SendMessage((Get-Edit), 0xB1, [IntPtr]::Zero, [IntPtr]-1); [void][BD]::SendMessage((Get-Edit), 0xC2, [IntPtr]::Zero, $A) }
    'key' { [void][BD]::SendMessage($h, 0x100, [IntPtr][int]$A, [IntPtr]::Zero) }
    'shot' { [BD]::Shot($h, $A) }
}
exit 0
