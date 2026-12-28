# Set up Google Drive for Blood Drop

You only do this once. It takes a single Google Cloud project with two OAuth clients: one for Windows, one for Android. Console labels may vary slightly.

## 1. Create the project in Personal mode

1. Open <https://console.cloud.google.com/auth/overview/personal> with the Google account whose Drive you want to use.
2. Fill in the form: app type **Desktop app**, name `Blood Drop Windows`. Accept Google's policy, then create.

If no project is selected, Google creates one for you, named `personal-mode-app`. Keep it selected at the top of the page for all the following steps.

Personal mode restricts the app to the Google account that creates it. Google asks for no verification, home page or publishing, and the authorization does not expire after 7 days.

**This choice is made only once.** A project already set to "External" cannot be switched to Personal: create another one.

## 2. Save the Windows client

**Download the JSON as soon as the client is created**: the secret may not be shown again. Put it here, under this exact name:

```text
blood-drop/windows/secrets/oauth_client.json
```

Git ignores this folder. Never paste this file into a conversation or a ticket. There is no redirect URL to enter: the app listens on `http://127.0.0.1:<free port>` while signing in.

If you need to create this client again: <https://console.cloud.google.com/auth/clients>, **Create client**, type **Desktop app**.

## 3. Enable the Drive API

Open <https://console.cloud.google.com/apis/library/drive.googleapis.com>, then **Enable**.

## 4. Create the Android client

In **the same project**, open <https://console.cloud.google.com/auth/clients>.

1. **Create client**, type **Android**, name `Blood Drop Android`.
2. Package name: `com.blooddrop.android`
3. SHA-1 fingerprint: the one of the key that signs your APK (see [signing](INSTALL.md#signing-the-apk)). From the `blood-drop` folder:

   ```powershell
   keytool -list -v -keystore android\blood-drop.jks -alias blooddrop
   ```

There is nothing to download: Google recognizes the app by its package and signature. If you change the key, declare the new fingerprint.

## Scope

The apps request a single scope when signing in:

```text
https://www.googleapis.com/auth/drive.file
```

Google classifies it as non-sensitive: the app can only access the files it creates. In Personal mode, it works without being declared in the console.

## If Personal mode is not offered

1. Create a project: <https://console.cloud.google.com/projectcreate>.
2. Choose the **External** audience, leave the app in **Testing** and add your address under **Test users** on <https://console.cloud.google.com/auth/audience>.
3. Add the `drive.file` scope on <https://console.cloud.google.com/auth/scopes>.
4. Create the desktop client, then follow steps 2 to 4.

Everything works, but you have to sign in again **every 7 days**. Publishing an external app removes this limit, but Google then requires a public home page and privacy policy on a domain you own, which is out of proportion for personal use.

## Checklist

- [ ] Google Drive API enabled
- [ ] Audience: Personal (or External with your address as a test user)
- [ ] `windows/secrets/oauth_client.json` present and starting with `{"installed":`
- [ ] Windows and Android clients in the same project

## Troubleshooting

| Message | Likely cause |
|---|---|
| `access_denied` / 403 when signing in | App in Testing and address missing from the test users |
| `invalid_grant` after a week | External audience in Testing: use Personal mode |
| `client_user_mismatch` | Personal mode: use the Google account that created the project |
| Package name and fingerprint already in use | Another project uses them. Google also keeps them reserved after the client is deleted: sign the APK with a new key |
| `redirect_uri_mismatch` | Client created as "Web application" instead of "Desktop app" |
| `accessNotConfigured` | Drive API not enabled in this project |

## Sources

- [Token expiration](https://developers.google.com/identity/protocols/oauth2)
- [Drive scopes](https://developers.google.com/workspace/drive/api/guides/api-specific-auth)
- [OAuth for desktop apps](https://developers.google.com/identity/protocols/oauth2/native-app)
- [Audience](https://support.google.com/cloud/answer/15549945) and [verification exemptions](https://support.google.com/cloud/answer/13464323)
- [Authorization on Android](https://developer.android.com/identity/authorization)
