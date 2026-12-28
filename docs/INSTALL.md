# Install Blood Drop

First, [set up Google](GOOGLE_DRIVE_SETUP.md).

The apps' interface is in French: labels are quoted as displayed, with a translation.

## PC

Open PowerShell in the `blood-drop` folder.

1. Build, if `windows\dist` does not exist:

   ```powershell
   powershell -ExecutionPolicy Bypass -File windows\build.ps1
   ```

2. Install, without administrator rights:

   ```powershell
   powershell -ExecutionPolicy Bypass -File windows\install.ps1
   ```

   Options: `-NoAutostart` (do not start with Windows), `-NoStart`, `-NoPath`.

3. Close **all** terminal windows, open a new one (without administrator rights), then link Google Drive:

   ```powershell
   blooddrop auth
   ```

   Tick the Google Drive access in the browser. If Google says the app is not verified, it is your own: open the advanced settings, then continue.

The installer adds the icon near the clock, the "Envoyer via Blood Drop" (Send via Blood Drop) right-click entry and automatic startup. In Windows 11, that entry is under **Show more options** (or Shift + right-click). To keep the icon visible: Settings > Personalization > Taskbar > Other system tray icons.

### Usage

| Action | How |
|---|---|
| Send a file | Right-click, or the icon's menu, or `blooddrop send photo.jpg` |
| Send a text or a link | `blooddrop send "Hello"` |
| Send the clipboard | The icon's menu, or `blooddrop send --clipboard` |
| See the latest items | `blooddrop history` (•: unread) |
| Check notifications | `blooddrop test-toast` |

The blue badge on the icon counts received items you have not read. Opening the menu resets it; acting on a notification removes the matching item.

Files arrive in `Downloads\Blood Drop`. Received programs never open from the notification: it only shows where they are.

### Settings

File `%LOCALAPPDATA%\BloodDrop\config.json`, reread continuously:

| Key | Default | Purpose |
|---|---|---|
| `inbox` | `""` | Destination folder. Double the backslashes: `"D:\\Received"` |
| `poll_seconds` | `5` | Interval between two checks (2 to 3600) |
| `auto_copy` | `false` | Automatically copy received texts |
| `clean_days` | `0` | Move received items older than N days to the Drive trash, for example `30`. `0`: never |

One-off cleanup: `blooddrop clean 30`. An item the other device has not received yet is never touched.

### Uninstall

```powershell
powershell -ExecutionPolicy Bypass -File windows\uninstall.ps1
```

Add `-RemoveData` to also erase the connection, settings and history.

## Phone

Android 10 or later, with Google Play services.

### Signing the APK

The release build signs with `android/blood-drop.jks`, using the password in `android/keystore.properties` (a single line: `password=...`). Without these two files, it falls back to the local Android debug key.

To create the key, from the `blood-drop` folder (`keytool` asks for the password):

```powershell
keytool -genkeypair -keystore android\blood-drop.jks -storetype PKCS12 -alias blooddrop -keyalg RSA -keysize 3072 -validity 18250 -dname "CN=Blood Drop"
```

Git ignores both files. **Back them up outside the repository**: without them, a new version cannot replace the installed one, and a new fingerprint has to be declared in Google Cloud.

Then build, and find the APK in `android/app/build/outputs/apk/release`:

```powershell
cd android; .\gradlew.bat assembleRelease
```

### Installing

1. Copy the APK to the phone (over USB, for example) and open it.
2. Allow installation from this source. Play Protect may warn that the app is unknown.
3. Open Blood Drop, tap **Relier Google Drive** (Link Google Drive) and choose **the same account** as on the PC.
4. Allow notifications.

To send: **Share**, then **Blood Drop**, from any app. Sending continues with the app closed and resumes after a connection loss.

To receive: the app checks every 10 seconds while open, otherwise about every 15 minutes, the minimum Android allows. Tapping a text copies it, tapping a link opens it, tapping a file downloads it and then opens it.

### Known limitations

- Android may strip the GPS location from shared photos before Blood Drop even receives them.
- Some manufacturers delay background tasks. If needed, set the battery usage to "Unrestricted" for Blood Drop.
- Instant delivery through `ntfy.sh` is not included. The intended entry point is `Work.checkNow()`.

## Troubleshooting

| Symptom | Solution |
|---|---|
| "Connexion Google expirée" (Google connection expired) every week | Google project with an external audience in **Testing**: use Personal mode (step 1 of the Google guide) |
| The phone refuses to connect (code 10) | Wrong package name or SHA-1 on the Android client |
| No notification | `blooddrop test-toast`, then Settings > System > Notifications, and Do not disturb |
| One device does not see what the other sends | Same Google account on both sides, and both clients in the **same** Google Cloud project |
| Anything else | `%LOCALAPPDATA%\BloodDrop\log.txt` (no content or tokens) |
