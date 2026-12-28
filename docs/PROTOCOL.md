# Blood Drop protocol, version 1

Contract between the Windows app and the Android app. The two communicate only through Google Drive. Any change to this file must be applied on both sides.

## 1. Principles

- **1 item sent = 1 Drive file**, called a drop. A file is never modified once sent, except for `appProperties.consumed` and being moved to the trash.
- **The sender writes, the recipient marks.** Only the receiving device sets `consumed` to `"true"`.
- **At-least-once delivery, single effect.** A drop may be seen twice. The recipient ignores it if its `id` is already in the local history.
- One PC and one phone only. Several PCs would steal each other's drops: that case would need a version 2.

## 2. Access

- Single OAuth scope: `https://www.googleapis.com/auth/drive.file`. The app only sees the files it created, not the rest of the Drive.
- Both OAuth clients (Windows and Android) belong to the **same Google Cloud project**.
- As a consequence, a file dropped by hand into `BloodDrop` from the Drive website is invisible to the app.

## 3. Folder

- Named `BloodDrop`, at the root of "My Drive", with `appProperties`: `app="blooddrop"`, `type="folder"`.
- Search before creating:

  ```text
  mimeType='application/vnd.google-apps.folder' and trashed=false
  and appProperties has { key='app' and value='blooddrop' }
  and appProperties has { key='type' and value='folder' }
  ```

- If both devices created a folder at the same time, the oldest one (`createdTime`, then `id`) is used for sending. Receiving does not filter by folder, so no drop is lost.

## 4. Metadata (`appProperties`)

All values are strings. Google limits each property to 124 UTF-8 bytes, key and value combined.

| Key | Values | Purpose |
|---|---|---|
| `app` | `blooddrop` | Identifies our files |
| `v` | `1` | Protocol version |
| `id` | Lowercase UUID v4 | Identity of the drop, used for deduplication |
| `source` | `windows`, `android` | Sending device |
| `type` | `text`, `url`, `file` (`folder` for the folder) | Kind of drop |
| `consumed` | `false`, then `true` | Received by the recipient |

A drop with an unknown `v` is ignored without being marked, and reported to the user once.

## 5. Texts and links

`application/json` file, UTF-8 without BOM, named `<YYYYMMDD>T<HHMMSS>Z_<first 8 characters of id>.json`:

```json
{
  "id": "3f0c9f0e-6d0b-4c57-9a52-0d8a1c1b7e11",
  "type": "url",
  "content": "https://example.com/page",
  "source": "android",
  "created_at": "2026-12-28T10:15:30.000Z"
}
```

- `created_at`: RFC 3339, UTC, milliseconds.
- `id`, `type` and `source` match those in `appProperties`. If they disagree, the drop is rejected.
- Unknown fields are ignored.
- `type="url"` only if the content, once trimmed, is a single `http://` or `https://` URL with no space or line break. Otherwise `type="text"`.
- `content`: at most 1 MiB in UTF-8. Beyond that, the sender sends a `.txt` file with `type="file"`.

## 6. Files

- Original bytes, no compression or conversion. The Drive name is the original name and `mimeType` the actual type, or `application/octet-stream` by default.
- Uploads up to 5 MiB: a single `uploadType=multipart` request. Beyond that: `uploadType=resumable`, in 8 MiB chunks (always a multiple of 256 KiB, except the last one). The file only appears on Drive once complete.
- If the response says `trashed=true`, the folder is in the trash: find or create another one, then send again.
- Receiving: `alt=media` with `Range`, written to a temporary `.<id>.part` file, `size` and `sha256Checksum` verified, then renamed.
- A folder or several shared files produce one drop per file.

### File name on receipt

The name comes from the network and is never used as a path as is:

1. Replace `< > : " / \ | ? *`, control characters and text direction marks (U+202A to U+202E, U+2066 to U+2069) with `_`.
2. Strip trailing dots and spaces. An empty name becomes `fichier`.
3. Prefix Windows reserved names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`…`COM9`, `LPT1`…`LPT9`) with `_`, with or without an extension.
4. Limit to 200 UTF-8 bytes, keeping the extension.
5. Never overwrite: `photo.jpg`, then `photo (2).jpg`.

## 7. Receiving

Request made by the PC (the phone uses `value='windows'`):

```text
GET https://www.googleapis.com/drive/v3/files
q = trashed=false
    and appProperties has { key='app' and value='blooddrop' }
    and appProperties has { key='source' and value='android' }
    and appProperties has { key='consumed' and value='false' }
orderBy  = createdTime
pageSize = 100
fields   = nextPageToken,files(id,name,mimeType,size,createdTime,sha256Checksum,appProperties)
```

Follow `nextPageToken` to the end. For each drop, in this order:

1. If `id` is already in the local history, go to step 5.
2. Download and verify.
3. Write to the local history.
4. Notify the user.
5. `PATCH files/{fileId}` with `{"appProperties":{"consumed":"true"}}`.

Stopping between two steps is harmless: the drop is picked up again on the next pass.

Difference on Android: a `file` drop is marked `consumed` as soon as its entry is in the phone's history. The content is only downloaded if the user taps the item.

### Frequency

| Device | Trigger |
|---|---|
| Windows | Every 5 s by default, configurable |
| Android | Every 10 s on screen, on manual refresh, otherwise every 15 min (minimum imposed by WorkManager) |
| Android, planned but not implemented | `ntfy.sh` ping after the PC sends something |

The `ntfy` ping will have to use a long random topic and contain only `ping`: no text, file name or identifier. `ntfy.sh` topics can be read by anyone who knows their name.

## 8. Errors

| Response | Action |
|---|---|
| 401 | Refresh the token once, then retry |
| `invalid_grant` on refresh | Ask the user to sign in again, keep the send queue |
| 403 `rateLimitExceeded` / `userRateLimitExceeded`, 429, 5xx, network | Retry after 1, 2, 4… up to 64 s, with jitter, honoring `Retry-After` |
| 403 `storageQuotaExceeded` | Tell the user, do not retry in a loop |
| 404 on a drop | Deleted in the meantime: ignore it |
| Wrong checksum | Delete the `.part` file and download again, at most 3 attempts on the PC. On Android, the user retries |

Before resending a drop whose response was lost, look for its `id` in `appProperties`. If it exists, the upload had succeeded.

## 9. Security

- No secret in the repository. The Windows token is encrypted with DPAPI (current user account). On Android, tokens are managed by Google Play services and are not stored by the app.
- Nothing opens or runs without a user action. Before opening a link, the recipient checks again that it starts with `http://` or `https://`.
- Drop contents and tokens are never written to the logs.
- Google can read the data: the protocol adds no end-to-end encryption.

## 10. Cleanup (optional)

Move drops older than 30 days with `consumed="true"` to the trash (`trashed=true`, never a permanent deletion). A drop that has not been received is never cleaned up.
