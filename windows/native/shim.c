// Pont C entre Blood et Win32. ABI plate : entrées en UTF-8 (pointeur, longueur),
// sorties dans des tampons fournis par l'appelant. Aucune logique métier ici.
// Convention : résultat négatif = -(code d'erreur Win32).
#define COBJMACROS
#include <windows.h>
#include <commdlg.h>
#include <math.h>
#include <roapi.h>
#include <shellapi.h>
#include <shlobj.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>
#include <wincrypt.h>
#include <windows.data.xml.dom.h>
#include <windows.ui.notifications.h>
#include <winhttp.h>
#include <winstring.h>

typedef const uint8_t *In;

static int32_t last_error(void) {
    DWORD e = GetLastError();
    return e ? -(int32_t)e : -1;
}

// À libérer avec free().
static wchar_t *widen(In s, size_t n) {
    if (n > INT_MAX / 4) return NULL;
    int w = n ? MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, (LPCCH)s, (int)n, NULL, 0) : 0;
    if (n && !w) return NULL;
    wchar_t *out = malloc(((size_t)w + 1) * sizeof *out);
    if (!out) return NULL;
    if (w) MultiByteToWideChar(CP_UTF8, 0, (LPCCH)s, (int)n, out, w);
    out[w] = 0;
    return out;
}

static int32_t narrow(const wchar_t *s, uint8_t *out, size_t cap, uint32_t *len) {
    int n = WideCharToMultiByte(CP_UTF8, 0, s, -1, NULL, 0, NULL, NULL);
    if (n <= 0) return last_error();
    *len = (uint32_t)n - 1;
    if ((size_t)n > cap) return -ERROR_INSUFFICIENT_BUFFER;
    WideCharToMultiByte(CP_UTF8, 0, s, -1, (LPSTR)out, n, NULL, NULL);
    return 0;
}

// ---------------------------------------------------------------- HTTP

static HINTERNET http_session(void) {
    static HINTERNET s;
    if (!s) {
        s = WinHttpOpen(L"BloodDrop/0.1", WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY, NULL, NULL, 0);
        DWORD h2 = WINHTTP_PROTOCOL_FLAG_HTTP2;
        if (s) WinHttpSetOption(s, WINHTTP_OPTION_ENABLE_HTTP_PROTOCOL, &h2, sizeof h2);
    }
    return s;
}

// Rend le statut HTTP. HTTPS obligatoire, sauf vers 127.0.0.1 (tests locaux).
int32_t bd_http(In method, size_t method_n, In url, size_t url_n, In headers, size_t headers_n, In body, size_t body_n,
                uint8_t *head, size_t head_cap, uint32_t *head_len, uint8_t *out, size_t out_cap, uint32_t *out_len) {
    int32_t rc = -ERROR_NOT_ENOUGH_MEMORY;
    HINTERNET c = NULL, r = NULL;
    wchar_t *raw = NULL, *m = widen(method, method_n), *u = widen(url, url_n), *h = widen(headers, headers_n);
    *head_len = 0;
    *out_len = 0;
    if (!m || !u || !h || body_n > UINT32_MAX) goto done;

    wchar_t host[256], path[8192], extra[8192];
    URL_COMPONENTS p = {.dwStructSize = sizeof p, .lpszHostName = host, .dwHostNameLength = 256, .lpszUrlPath = path,
                        .dwUrlPathLength = 4096, .lpszExtraInfo = extra, .dwExtraInfoLength = 4096};
    if (!WinHttpCrackUrl(u, 0, 0, &p)) { rc = last_error(); goto done; }
    BOOL tls = p.nScheme == INTERNET_SCHEME_HTTPS;
    if (!tls && wcscmp(host, L"127.0.0.1")) { rc = -ERROR_ACCESS_DENIED; goto done; }
    wcscat_s(path, 8192, extra);

    HINTERNET s = http_session();
    if (!s || !(c = WinHttpConnect(s, host, p.nPort, 0)) ||
        !(r = WinHttpOpenRequest(c, m, path, NULL, NULL, NULL, tls ? WINHTTP_FLAG_SECURE : 0))) {
        rc = last_error();
        goto done;
    }
    // Pas de redirection : 308 signifie « envoi à poursuivre » pour Drive, et le jeton ne doit pas suivre.
    DWORD off = WINHTTP_DISABLE_REDIRECTS | WINHTTP_DISABLE_COOKIES;
    WinHttpSetOption(r, WINHTTP_OPTION_DISABLE_FEATURE, &off, sizeof off);
    WinHttpSetTimeouts(r, 10000, 10000, 60000, 60000);
    if (!WinHttpSendRequest(r, *h ? h : NULL, *h ? (DWORD)-1 : 0, body_n ? (LPVOID)body : NULL, (DWORD)body_n, (DWORD)body_n, 0) ||
        !WinHttpReceiveResponse(r, NULL)) {
        rc = last_error();
        goto done;
    }
    DWORD status = 0, n = sizeof status;
    if (!WinHttpQueryHeaders(r, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER, NULL, &status, &n, NULL)) {
        rc = last_error();
        goto done;
    }
    n = 0;
    WinHttpQueryHeaders(r, WINHTTP_QUERY_RAW_HEADERS_CRLF, NULL, NULL, &n, NULL);
    if (n && (raw = malloc(n)) && WinHttpQueryHeaders(r, WINHTTP_QUERY_RAW_HEADERS_CRLF, NULL, raw, &n, NULL)) {
        rc = narrow(raw, head, head_cap, head_len);
        if (rc) goto done;
    }
    size_t at = 0;
    for (;;) {
        uint8_t probe;
        size_t room = out_cap - at;
        DWORD got = 0, want = room > 1u << 20 ? 1u << 20 : (DWORD)room;
        if (!WinHttpReadData(r, room ? out + at : &probe, room ? want : 1, &got)) { rc = last_error(); goto done; }
        if (!got) break;
        if (!room) { rc = -ERROR_INSUFFICIENT_BUFFER; goto done; }
        at += got;
    }
    *out_len = (uint32_t)at;
    rc = (int32_t)status;
done:
    if (r) WinHttpCloseHandle(r);
    if (c) WinHttpCloseHandle(c);
    if (h) SecureZeroMemory(h, wcslen(h) * sizeof *h); // contient le jeton
    free(raw); free(m); free(u); free(h);
    return rc;
}

// --------------------------------------------------------------- DPAPI

static int32_t take_blob(DATA_BLOB *b, uint8_t *out, size_t cap, uint32_t *len) {
    int32_t rc = 0;
    *len = b->cbData;
    if (b->cbData > cap) rc = -ERROR_INSUFFICIENT_BUFFER;
    else memcpy(out, b->pbData, b->cbData);
    SecureZeroMemory(b->pbData, b->cbData);
    LocalFree(b->pbData);
    return rc;
}

int32_t bd_protect(In in, size_t n, uint8_t *out, size_t cap, uint32_t *len) {
    DATA_BLOB i = {(DWORD)n, (BYTE *)in}, o = {0};
    if (!CryptProtectData(&i, L"Blood Drop", NULL, NULL, NULL, CRYPTPROTECT_UI_FORBIDDEN, &o)) return last_error();
    return take_blob(&o, out, cap, len);
}

int32_t bd_unprotect(In in, size_t n, uint8_t *out, size_t cap, uint32_t *len) {
    DATA_BLOB i = {(DWORD)n, (BYTE *)in}, o = {0};
    if (!CryptUnprotectData(&i, NULL, NULL, NULL, NULL, CRYPTPROTECT_UI_FORBIDDEN, &o)) return last_error();
    return take_blob(&o, out, cap, len);
}

// ------------------------------------------------------ Presse-papiers

static BOOL clip_open(void) {
    for (int i = 0; i < 20; i++) {
        if (OpenClipboard(NULL)) return TRUE;
        Sleep(25); // une autre application le tient souvent quelques millisecondes
    }
    return FALSE;
}

static wchar_t *drop_paths(HDROP d) {
    UINT count = DragQueryFileW(d, 0xFFFFFFFF, NULL, 0);
    size_t total = 1;
    for (UINT i = 0; i < count; i++) total += DragQueryFileW(d, i, NULL, 0) + 1;
    wchar_t *all = calloc(total, sizeof *all), *p = all;
    for (UINT i = 0; all && i < count; i++) {
        p += DragQueryFileW(d, i, p, (UINT)(total - (size_t)(p - all)));
        *p++ = L'\n';
    }
    return all;
}

// 0 : rien d'utilisable, 1 : texte, 2 : chemins séparés par \n.
int32_t bd_clip_get(uint8_t *out, size_t cap, uint32_t *len) {
    *len = 0;
    if (!clip_open()) return last_error();
    int32_t rc = 0;
    HANDLE h;
    if ((h = GetClipboardData(CF_HDROP))) {
        wchar_t *all = drop_paths(h);
        rc = all ? narrow(all, out, cap, len) : -ERROR_NOT_ENOUGH_MEMORY;
        free(all);
        if (!rc) rc = 2;
    } else if ((h = GetClipboardData(CF_UNICODETEXT))) {
        const wchar_t *t = GlobalLock(h);
        if (t) {
            rc = narrow(t, out, cap, len);
            GlobalUnlock(h);
            if (!rc) rc = 1;
        }
    }
    CloseClipboard();
    return rc;
}

int32_t bd_clip_set(In text, size_t n) {
    wchar_t *w = widen(text, n);
    if (!w) return -ERROR_INVALID_DATA;
    size_t bytes = (wcslen(w) + 1) * sizeof *w;
    HGLOBAL g = GlobalAlloc(GMEM_MOVEABLE, bytes);
    int32_t rc = -ERROR_NOT_ENOUGH_MEMORY;
    if (g) {
        memcpy(GlobalLock(g), w, bytes);
        GlobalUnlock(g);
        rc = 0;
        if (!clip_open()) rc = last_error();
        else {
            EmptyClipboard();
            if (!SetClipboardData(CF_UNICODETEXT, g)) rc = last_error();
            CloseClipboard();
        }
        if (rc) GlobalFree(g);
    }
    free(w);
    return rc;
}

// --------------------------------------------------------------- Shell

int32_t bd_open(In target, size_t n) {
    wchar_t *w = widen(target, n);
    if (!w) return -ERROR_INVALID_DATA;
    CoInitializeEx(NULL, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE);
    INT_PTR r = (INT_PTR)ShellExecuteW(NULL, NULL, w, NULL, NULL, SW_SHOWNORMAL);
    free(w);
    return r > 32 ? 0 : -(int32_t)(r ? r : ERROR_NOT_ENOUGH_MEMORY);
}

int32_t bd_reveal(In path, size_t n) {
    wchar_t *w = widen(path, n);
    if (!w) return -ERROR_INVALID_DATA;
    CoInitializeEx(NULL, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE);
    PIDLIST_ABSOLUTE id = ILCreateFromPathW(w);
    HRESULT hr = id ? SHOpenFolderAndSelectItems(id, 0, NULL, 0) : HRESULT_FROM_WIN32(ERROR_FILE_NOT_FOUND);
    if (id) ILFree(id);
    free(w);
    return SUCCEEDED(hr) ? 0 : -(int32_t)HRESULT_CODE(hr);
}

int32_t bd_downloads(uint8_t *out, size_t cap, uint32_t *len) {
    PWSTR p = NULL;
    *len = 0;
    if (FAILED(SHGetKnownFolderPath(&FOLDERID_Downloads, 0, NULL, &p))) return -ERROR_PATH_NOT_FOUND;
    int32_t rc = narrow(p, out, cap, len);
    CoTaskMemFree(p);
    return rc;
}

// Marque le fichier comme venant d'Internet : SmartScreen et Office le traitent avec prudence.
int32_t bd_mark_web(In path, size_t n) {
    static const char zone[] = "[ZoneTransfer]\r\nZoneId=3\r\n";
    wchar_t *w = widen(path, n);
    if (!w) return -ERROR_INVALID_DATA;
    size_t len = wcslen(w) + 32;
    wchar_t *ads = malloc(len * sizeof *ads);
    int32_t rc = -ERROR_NOT_ENOUGH_MEMORY;
    if (ads) {
        wcscpy_s(ads, len, w);
        wcscat_s(ads, len, L":Zone.Identifier");
        HANDLE f = CreateFileW(ads, GENERIC_WRITE, 0, NULL, CREATE_ALWAYS, 0, NULL);
        DWORD wrote;
        rc = f != INVALID_HANDLE_VALUE && WriteFile(f, zone, sizeof zone - 1, &wrote, NULL) ? 0 : last_error();
        if (f != INVALID_HANDLE_VALUE) CloseHandle(f);
    }
    free(ads);
    free(w);
    return rc;
}

// 1 : ce processus détient le verrou jusqu'à sa fin. 0 : un autre le détient.
int32_t bd_single_instance(void) {
    HANDLE m = CreateMutexW(NULL, FALSE, L"Local\\BloodDrop.Daemon");
    if (!m) return last_error();
    if (GetLastError() != ERROR_ALREADY_EXISTS) return 1;
    CloseHandle(m);
    return 0;
}

// --------------------------------------------------------------- Toast

static const IID IID_Statics = {0x50ac103f, 0xd235, 0x4598, {0xbb, 0xef, 0x98, 0xfe, 0x4d, 0x1a, 0x3a, 0xd4}};
static const IID IID_Factory = {0x04124b20, 0x82c6, 0x4229, {0xb1, 0x09, 0xfd, 0x9e, 0xd4, 0x66, 0x2b, 0x53}};
static const IID IID_Xml = {0xf7f3a506, 0x1e87, 0x42d6, {0xbc, 0xfb, 0xb8, 0xc8, 0x09, 0xfa, 0x54, 0x94}};
static const IID IID_XmlIO = {0x6cd0e74e, 0xee65, 0x4489, {0x9e, 0xbf, 0xca, 0x43, 0xe8, 0x7b, 0xa6, 0x37}};

static HRESULT make_hstring(const wchar_t *s, HSTRING *h) { return WindowsCreateString(s, (UINT32)wcslen(s), h); }

// Rend 0 ou le HRESULT (négatif).
int32_t bd_toast(In app_id, size_t app_n, In xml, size_t xml_n) {
    __x_ABI_CWindows_CUI_CNotifications_CIToastNotificationManagerStatics *manager = NULL;
    __x_ABI_CWindows_CUI_CNotifications_CIToastNotificationFactory *factory = NULL;
    __x_ABI_CWindows_CUI_CNotifications_CIToastNotifier *notifier = NULL;
    __x_ABI_CWindows_CUI_CNotifications_CIToastNotification *toast = NULL;
    __x_ABI_CWindows_CData_CXml_CDom_CIXmlDocument *doc = NULL;
    __x_ABI_CWindows_CData_CXml_CDom_CIXmlDocumentIO *io = NULL;
    IInspectable *obj = NULL;
    HSTRING hid = NULL, hxml = NULL, c_doc = NULL, c_man = NULL, c_toast = NULL;
    wchar_t *wid = widen(app_id, app_n), *wxml = widen(xml, xml_n);
    HRESULT hr = RoInitialize(RO_INIT_MULTITHREADED);
    if (hr == RPC_E_CHANGED_MODE) hr = S_OK;
    if (!wid || !wxml) hr = E_INVALIDARG;
#define STEP(e) if (SUCCEEDED(hr)) hr = (e)
    STEP(make_hstring(wid, &hid));
    STEP(make_hstring(wxml, &hxml));
    STEP(make_hstring(L"Windows.Data.Xml.Dom.XmlDocument", &c_doc));
    STEP(make_hstring(L"Windows.UI.Notifications.ToastNotificationManager", &c_man));
    STEP(make_hstring(L"Windows.UI.Notifications.ToastNotification", &c_toast));
    STEP(RoActivateInstance(c_doc, &obj));
    STEP(IInspectable_QueryInterface(obj, &IID_XmlIO, (void **)&io));
    STEP(__x_ABI_CWindows_CData_CXml_CDom_CIXmlDocumentIO_LoadXml(io, hxml));
    STEP(IInspectable_QueryInterface(obj, &IID_Xml, (void **)&doc));
    STEP(RoGetActivationFactory(c_man, &IID_Statics, (void **)&manager));
    STEP(__x_ABI_CWindows_CUI_CNotifications_CIToastNotificationManagerStatics_CreateToastNotifierWithId(manager, hid, &notifier));
    STEP(RoGetActivationFactory(c_toast, &IID_Factory, (void **)&factory));
    STEP(__x_ABI_CWindows_CUI_CNotifications_CIToastNotificationFactory_CreateToastNotification(factory, doc, &toast));
    STEP(__x_ABI_CWindows_CUI_CNotifications_CIToastNotifier_Show(notifier, toast));
#undef STEP
#define DROP(p) if (p) IUnknown_Release((IUnknown *)(p))
    DROP(toast); DROP(notifier); DROP(factory); DROP(manager); DROP(doc); DROP(io); DROP(obj);
#undef DROP
    WindowsDeleteString(hid); WindowsDeleteString(hxml); WindowsDeleteString(c_doc);
    WindowsDeleteString(c_man); WindowsDeleteString(c_toast);
    free(wid); free(wxml);
    return SUCCEEDED(hr) ? 0 : (int32_t)hr;
}

// ---------------------------------------------------------------- Tray
// La fenêtre vit sur son propre fil : le menu répond même pendant un gros transfert.
// Blood lit les commandes avec bd_tray_wait.

enum { CMD_NONE, CMD_CLIPBOARD, CMD_FILES, CMD_FOLDER, CMD_PAUSE, CMD_QUIT, CMD_SEEN };
enum { WM_TRAY = WM_APP + 1, WM_TIP, WM_STOP, WM_BADGE };

typedef struct Event { struct Event *next; int32_t code; wchar_t *text; } Event;

static struct {
    HANDLE thread, ready, wake;
    HWND wnd;
    CRITICAL_SECTION lock;
    Event *first, *last;
    volatile LONG paused, quit;
    NOTIFYICONDATAW icon;
    HICON plain; // icône sans pastille
    UINT taskbar_created;
} tray;

static void tray_push(int32_t code, wchar_t *text) {
    Event *e = calloc(1, sizeof *e);
    if (!e) { free(text); return; }
    e->code = code;
    e->text = text;
    EnterCriticalSection(&tray.lock);
    if (tray.last) tray.last->next = e; else tray.first = e;
    tray.last = e;
    LeaveCriticalSection(&tray.lock);
    SetEvent(tray.wake);
}

static void tray_pick_files(HWND h) {
    enum { CAP = 32768 };
    wchar_t *buf = calloc(CAP, sizeof *buf);
    if (!buf) return;
    OPENFILENAMEW o = {.lStructSize = sizeof o, .hwndOwner = h, .lpstrFile = buf, .nMaxFile = CAP, .lpstrTitle = L"Envoyer avec Blood Drop",
                       .Flags = OFN_EXPLORER | OFN_FILEMUSTEXIST | OFN_ALLOWMULTISELECT | OFN_NOCHANGEDIR | OFN_HIDEREADONLY};
    if (GetOpenFileNameW(&o)) {
        // Un fichier : « chemin ». Plusieurs : « dossier\0nom\0nom\0\0 ».
        const wchar_t *dir = buf, *name = buf + wcslen(buf) + 1;
        if (!*name) tray_push(CMD_FILES, _wcsdup(buf));
        for (; *name; name += wcslen(name) + 1) {
            size_t n = wcslen(dir) + wcslen(name) + 2;
            wchar_t *full = malloc(n * sizeof *full);
            if (!full) break;
            swprintf_s(full, n, dir[wcslen(dir) - 1] == L'\\' ? L"%s%s" : L"%s\\%s", dir, name);
            tray_push(CMD_FILES, full);
        }
    }
    free(buf);
}

// Copie de l'icône avec le nombre de non-lus dans une pastille, en bas à droite. NULL en cas d'échec.
static HICON badge_icon(HICON base, int count, int s) {
    BITMAPINFO bi = {.bmiHeader = {.biSize = sizeof bi.bmiHeader, .biWidth = s, .biHeight = -s, .biPlanes = 1, .biBitCount = 32}};
    uint8_t *px = NULL, *ink = NULL;
    HDC dc = CreateCompatibleDC(NULL);
    HBITMAP image = CreateDIBSection(dc, &bi, DIB_RGB_COLORS, (void **)&px, NULL, 0);
    HBITMAP text = CreateDIBSection(dc, &bi, DIB_RGB_COLORS, (void **)&ink, NULL, 0);
    void *zeros = calloc((size_t)s, (size_t)s);
    HICON out = NULL;
    if (dc && image && text && zeros) {
        int d = s * 11 / 16;
        HGDIOBJ old = SelectObject(dc, image);
        DrawIconEx(dc, 0, 0, base, s, s, 0, NULL, DI_NORMAL);
        SelectObject(dc, text);
        HFONT font = CreateFontW(-(count > 9 ? d * 7 / 10 : d * 9 / 10), 0, 0, 0, FW_BOLD, 0, 0, 0, DEFAULT_CHARSET, 0, 0, ANTIALIASED_QUALITY, 0, L"Segoe UI");
        HGDIOBJ old_font = SelectObject(dc, font);
        SetBkMode(dc, TRANSPARENT);
        SetTextColor(dc, RGB(255, 255, 255));
        wchar_t label[] = {(wchar_t)(L'0' + (count > 9 ? 9 : count)), count > 9 ? L'+' : 0, 0};
        RECT r = {s - d, s - d, s, s};
        DrawTextW(dc, label, -1, &r, DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_NOCLIP);
        GdiFlush();
        SelectObject(dc, old_font);
        DeleteObject(font);
        SelectObject(dc, old);
        static const float blue[3] = {212, 103, 0}; // BVR
        for (int y = 0; y < s; y++) for (int x = 0; x < s; x++) {
            uint8_t *p = px + 4 * (y * s + x);
            float dx = (float)x + .5f - ((float)s - (float)d / 2), dy = (float)y + .5f - ((float)s - (float)d / 2);
            float edge = (float)d / 2 - sqrtf(dx * dx + dy * dy) + .5f, disc = edge < 0 ? 0 : edge > 1 ? 1 : edge;
            float t = ink[4 * (y * s + x)] / 255.f, a = p[3] / 255.f * (1 - disc) + disc;
            // GDI a multiplié les couleurs par l'opacité, une icône les veut brutes.
            for (int c = 0; c < 3; c++) {
                float v = p[c] * (1 - disc) + (blue[c] * (1 - t) + 255 * t) * disc;
                v = a > 0 ? v / a : 0;
                p[c] = (uint8_t)(v > 255 ? 255 : v + .5f);
            }
            p[3] = (uint8_t)(a * 255 + .5f);
        }
        ICONINFO info = {.fIcon = TRUE, .hbmColor = image, .hbmMask = CreateBitmap(s, s, 1, 1, zeros)};
        out = CreateIconIndirect(&info);
        DeleteObject(info.hbmMask);
    }
    free(zeros);
    if (image) DeleteObject(image);
    if (text) DeleteObject(text);
    if (dc) DeleteDC(dc);
    return out;
}

static void tray_show_badge(int count) {
    HICON old = tray.icon.hIcon, fresh = count > 0 ? badge_icon(tray.plain, count, GetSystemMetrics(SM_CXSMICON)) : NULL;
    tray.icon.hIcon = fresh ? fresh : tray.plain;
    Shell_NotifyIconW(NIM_MODIFY, &tray.icon);
    if (old != tray.plain) DestroyIcon(old);
}

static void tray_menu(HWND h) {
    // Ouvrir le menu vaut lecture.
    tray_show_badge(0);
    tray_push(CMD_SEEN, NULL);
    HMENU m = CreatePopupMenu();
    AppendMenuW(m, MF_STRING, CMD_CLIPBOARD, L"Envoyer le presse-papiers");
    AppendMenuW(m, MF_STRING, CMD_FILES, L"Envoyer un fichier…");
    AppendMenuW(m, MF_STRING, CMD_FOLDER, L"Ouvrir le dossier de réception");
    AppendMenuW(m, MF_SEPARATOR, 0, NULL);
    AppendMenuW(m, MF_STRING | (tray.paused ? MF_CHECKED : 0), CMD_PAUSE, L"Pause");
    AppendMenuW(m, MF_STRING, CMD_QUIT, L"Quitter");
    POINT p;
    GetCursorPos(&p);
    SetForegroundWindow(h); // sinon le menu ne se ferme pas au clic extérieur
    int cmd = TrackPopupMenu(m, TPM_RETURNCMD | TPM_NONOTIFY | TPM_RIGHTBUTTON, p.x, p.y, 0, h, NULL);
    PostMessageW(h, WM_NULL, 0, 0);
    DestroyMenu(m);
    if (cmd == CMD_FILES) tray_pick_files(h);
    else if (cmd) {
        if (cmd == CMD_PAUSE) InterlockedXor(&tray.paused, 1);
        if (cmd == CMD_QUIT) InterlockedExchange(&tray.quit, 1);
        tray_push(cmd, NULL);
    }
}

static LRESULT CALLBACK tray_proc(HWND h, UINT m, WPARAM w, LPARAM l) {
    if (m == tray.taskbar_created && m) { Shell_NotifyIconW(NIM_ADD, &tray.icon); return 0; } // Explorateur relancé
    switch (m) {
    case WM_TRAY:
        if (LOWORD(l) == WM_RBUTTONUP || LOWORD(l) == WM_LBUTTONUP) tray_menu(h);
        return 0;
    case WM_TIP: {
        wchar_t *tip = (wchar_t *)l;
        wcsncpy_s(tray.icon.szTip, ARRAYSIZE(tray.icon.szTip), tip, _TRUNCATE);
        free(tip);
        Shell_NotifyIconW(NIM_MODIFY, &tray.icon);
        return 0;
    }
    case WM_BADGE: tray_show_badge((int)w); return 0;
    case WM_STOP: DestroyWindow(h); return 0;
    case WM_QUERYENDSESSION: InterlockedExchange(&tray.quit, 1); tray_push(CMD_QUIT, NULL); return TRUE;
    case WM_DESTROY: Shell_NotifyIconW(NIM_DELETE, &tray.icon); PostQuitMessage(0); return 0;
    }
    return DefWindowProcW(h, m, w, l);
}

static HICON tray_icon(void) {
    wchar_t path[MAX_PATH + 16];
    DWORD n = GetModuleFileNameW(NULL, path, MAX_PATH);
    int cx = GetSystemMetrics(SM_CXSMICON), cy = GetSystemMetrics(SM_CYSMICON);
    HICON icon = NULL;
    while (n && path[n - 1] != L'\\') n--;
    if (n) {
        wcscpy_s(path + n, 16, L"tray.ico");
        icon = LoadImageW(NULL, path, IMAGE_ICON, cx, cy, LR_LOADFROMFILE);
    }
    if (!icon) icon = LoadImageW(GetModuleHandleW(NULL), MAKEINTRESOURCEW(1), IMAGE_ICON, cx, cy, 0);
    return icon ? icon : LoadIconW(NULL, IDI_APPLICATION);
}

static DWORD WINAPI tray_main(LPVOID unused) {
    (void)unused;
    CoInitializeEx(NULL, COINIT_APARTMENTTHREADED);
    WNDCLASSEXW k = {.cbSize = sizeof k, .lpfnWndProc = tray_proc, .hInstance = GetModuleHandleW(NULL), .lpszClassName = L"BloodDropTray"};
    RegisterClassExW(&k);
    tray.taskbar_created = RegisterWindowMessageW(L"TaskbarCreated");
    tray.wnd = CreateWindowExW(0, k.lpszClassName, L"Blood Drop", 0, 0, 0, 0, 0, NULL, NULL, k.hInstance, NULL);
    if (tray.wnd) {
        tray.plain = tray_icon();
        tray.icon = (NOTIFYICONDATAW){.cbSize = sizeof tray.icon, .hWnd = tray.wnd, .uID = 1, .uFlags = NIF_ICON | NIF_MESSAGE | NIF_TIP | NIF_SHOWTIP,
                                      .uCallbackMessage = WM_TRAY, .hIcon = tray.plain, .szTip = L"Blood Drop"};
        Shell_NotifyIconW(NIM_ADD, &tray.icon);
    }
    SetEvent(tray.ready);
    MSG msg;
    while (tray.wnd && GetMessageW(&msg, NULL, 0, 0) > 0) { TranslateMessage(&msg); DispatchMessageW(&msg); }
    return 0;
}

int32_t bd_tray_start(void) {
    InitializeCriticalSection(&tray.lock);
    tray.wake = CreateEventW(NULL, FALSE, FALSE, NULL);
    tray.ready = CreateEventW(NULL, TRUE, FALSE, NULL);
    if (!tray.wake || !tray.ready || !(tray.thread = CreateThread(NULL, 0, tray_main, NULL, 0, NULL))) return last_error();
    WaitForSingleObject(tray.ready, INFINITE);
    return tray.wnd ? 0 : -1;
}

// Attend une commande au plus timeout_ms. Rend son code, ou 0. Le texte est un chemin pour CMD_FILES.
int32_t bd_tray_wait(uint32_t timeout_ms, uint8_t *out, size_t cap, uint32_t *len) {
    *len = 0;
    ULONGLONG end = GetTickCount64() + timeout_ms;
    for (;;) {
        EnterCriticalSection(&tray.lock);
        Event *e = tray.first;
        if (e && !(tray.first = e->next)) tray.last = NULL;
        LeaveCriticalSection(&tray.lock);
        if (e) {
            int32_t code = e->code;
            if (e->text && narrow(e->text, out, cap, len)) code = CMD_NONE;
            free(e->text);
            free(e);
            return code;
        }
        ULONGLONG now = GetTickCount64();
        if (now >= end || WaitForSingleObject(tray.wake, (DWORD)(end - now)) != WAIT_OBJECT_0) return CMD_NONE;
    }
}

int32_t bd_tray_paused(void) { return tray.paused; }
int32_t bd_tray_quitting(void) { return tray.quit; }

int32_t bd_tray_tip(In text, size_t n) {
    wchar_t *w = widen(text, n);
    if (!w) return -ERROR_INVALID_DATA;
    if (!tray.wnd || !PostMessageW(tray.wnd, WM_TIP, 0, (LPARAM)w)) { free(w); return -1; }
    return 0;
}

// Nombre de non-lus à afficher sur l'icône. 0 l'efface.
int32_t bd_tray_badge(uint32_t count) { return tray.wnd && PostMessageW(tray.wnd, WM_BADGE, count > 99 ? 99 : count, 0) ? 0 : -1; }

int32_t bd_tray_stop(void) {
    if (tray.wnd) PostMessageW(tray.wnd, WM_STOP, 0, 0);
    if (tray.thread) WaitForSingleObject(tray.thread, 2000);
    return 0;
}
