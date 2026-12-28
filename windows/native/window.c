// Fenêtre de Blood Drop, dessinée en GDI et GDI+. Elle affiche les lignes préparées par Blood
// et lui rend des événements (bd_win_wait). Aucune logique métier ici.
#include "shim.h"
#include <dwmapi.h>
#include <math.h>
#include <objbase.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>
#include <windowsx.h>

// GDI+ : ses en-têtes sont en C++, mais ses fonctions sont en C.
typedef struct Graphics Graphics;
typedef struct Path Path;
typedef struct Brush Brush;
typedef struct { UINT32 version; void *callback; BOOL no_thread, no_codecs; } GdiplusInput;
int __stdcall GdiplusStartup(ULONG_PTR *token, const GdiplusInput *in, void *out);
int __stdcall GdipCreateFromHDC(HDC dc, Graphics **g);
int __stdcall GdipDeleteGraphics(Graphics *g);
int __stdcall GdipSetSmoothingMode(Graphics *g, int mode);
int __stdcall GdipSetPixelOffsetMode(Graphics *g, int mode);
int __stdcall GdipCreatePath(int fill, Path **p);
int __stdcall GdipDeletePath(Path *p);
int __stdcall GdipAddPathArc(Path *p, float x, float y, float w, float h, float start, float sweep);
int __stdcall GdipClosePathFigure(Path *p);
int __stdcall GdipCreateSolidFill(uint32_t argb, Brush **b);
int __stdcall GdipDeleteBrush(Brush *b);
int __stdcall GdipFillPath(Graphics *g, Brush *b, Path *p);

#define WINDOW_CLASS L"BloodDropWindow"
enum { WIN_NONE, WIN_ACT, WIN_SIDE, WIN_DELETE, WIN_CLEAR, WIN_REFRESH, WIN_SEND, WIN_FILES, WIN_SIGN_IN, WIN_CLOSE };
enum { WM_ROWS = WM_APP + 1, WM_STATUS, WM_SIGN, WM_DRAFT, WM_FRONT };
enum { T_MOVE = 1, T_SETTLE };

// Mêmes couleurs que l'application Android (0xRRGGBB).
enum { BACK = 0x14181D, SURFACE = 0x1F252C, HOVER = 0x2A323B, ACCENT = 0xE5383B, TEXT = 0xECEFF1, SOFT = 0xC4C9CD, MUTED = 0x94A1AE, WHITE = 0xFFFFFF };

typedef enum { Z_NONE, Z_CLEAR, Z_REFRESH, Z_SIGN, Z_ATTACH, Z_SEND, Z_ROW, Z_SIDE, Z_TRASH, Z_LIST, Z_CANCEL, Z_OK } Zone;
typedef struct { Zone zone; int row; } Hit;
typedef struct {
    wchar_t *id, *title, *detail;
    int kind; // 0 texte, 1 lien, 2 fichier
    BOOL sent;
    int y, h, foot;     // dans la liste ; foot : hauteur du détail
    float shift, target; // glissement, en pixels
} Row;

static struct {
    HANDLE ready;
    HWND wnd, edit;
    WNDPROC edit_proc;
    Queue queue;
    int dpi, w, h, line, scroll, total, selected;
    HFONT title, head, fine, icons;
    HBRUSH surface;
    wchar_t *status, *store; // store : texte découpé par rows
    Row *rows;
    int count;
    BOOL sign, asking, ask_ok, dialog, closing, tracking;
    RECT list, box, sign_box, clear, refresh, attach, send, ok, cancel;
    Hit hot, down;
    POINT press;
    int drag; // 0 : pas encore, 1 : glisse une ligne, 2 : fait défiler
    float from;
} win;

static int dp(float v) { return (int)lroundf(v * (float)win.dpi / 96); }
static COLORREF color(uint32_t c) { return RGB(c >> 16 & 255, c >> 8 & 255, c & 255); }
static float trash_width(void) { return (float)dp(64); }
static void redraw(void) { InvalidateRect(win.wnd, NULL, FALSE); }
static int clamp(int v, int low, int high) { return v > high ? (high < low ? low : high) : v < low ? low : v; }

// ------------------------------------------------------------- Dessin

static void round_box(HDC dc, RECT r, float radius, uint32_t rgb, uint32_t alpha) {
    Graphics *g = NULL;
    Path *p = NULL;
    Brush *b = NULL;
    float x = (float)r.left, y = (float)r.top, w = (float)(r.right - r.left), h = (float)(r.bottom - r.top), d = 2 * radius;
    if (w <= 0 || h <= 0) return;
    if (d > h) d = h;
    if (d > w) d = w;
    if (!GdipCreateFromHDC(dc, &g) && !GdipCreatePath(0, &p) && !GdipCreateSolidFill(alpha << 24 | rgb, &b)) {
        GdipSetSmoothingMode(g, 4);
        GdipSetPixelOffsetMode(g, 4);
        GdipAddPathArc(p, x, y, d, d, 180, 90);
        GdipAddPathArc(p, x + w - d, y, d, d, 270, 90);
        GdipAddPathArc(p, x + w - d, y + h - d, d, d, 0, 90);
        GdipAddPathArc(p, x, y + h - d, d, d, 90, 90);
        GdipClosePathFigure(p);
        GdipFillPath(g, b, p);
    }
    if (b) GdipDeleteBrush(b);
    if (p) GdipDeletePath(p);
    if (g) GdipDeleteGraphics(g);
}

static void fill(HDC dc, RECT r, uint32_t rgb) {
    SetDCBrushColor(dc, color(rgb));
    FillRect(dc, &r, GetStockObject(DC_BRUSH));
}

static void write_text(HDC dc, const wchar_t *s, RECT r, HFONT font, uint32_t rgb, UINT format) {
    SelectObject(dc, font);
    SetTextColor(dc, color(rgb));
    DrawTextW(dc, s, -1, &r, format | DT_NOPREFIX);
}

static void icon(HDC dc, wchar_t glyph, RECT r, uint32_t rgb) {
    wchar_t s[] = {glyph, 0};
    write_text(dc, s, r, win.icons, rgb, DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_NOCLIP);
}

static BOOL is_hot(Zone z, int row) { return win.hot.zone == z && win.hot.row == row && (!win.down.zone || (win.down.zone == z && win.down.row == row && !win.drag)); }

static void button(HDC dc, wchar_t glyph, RECT r, Zone z, uint32_t ground, uint32_t ink) {
    BOOL hot = is_hot(z, -1);
    if (ground || hot) round_box(dc, r, (float)(r.bottom - r.top) / 2, ground ? ground : HOVER, hot && ground ? 220 : 255);
    icon(dc, glyph, r, ink);
}

enum { WRAP = DT_WORDBREAK | DT_EDITCONTROL | DT_END_ELLIPSIS };

static RECT side_box(const Row *r, RECT card) {
    int s = dp(40), mid = (card.top + card.bottom) / 2;
    (void)r;
    return (RECT){card.right - s - dp(6), mid - s / 2, card.right - dp(6), mid - s / 2 + s};
}

static RECT card_box(const Row *r) {
    int top = win.list.top + r->y - win.scroll;
    return (RECT){dp(12), top, win.w - dp(12), top + r->h};
}

static void draw_row(HDC dc, int i) {
    static const wchar_t glyphs[] = {0xE8E4, 0xE71B, 0xE8A5};
    Row *r = &win.rows[i];
    RECT c = card_box(r);
    if (c.bottom < win.list.top || c.top > win.list.bottom) return;
    if (r->shift > 0) {
        RECT t = {c.left, c.top, c.left + (int)trash_width() - dp(6), c.bottom};
        round_box(dc, t, (float)dp(14), ACCENT, is_hot(Z_TRASH, i) ? 225 : 255);
        icon(dc, 0xE74D, t, WHITE);
    }
    OffsetRect(&c, (int)r->shift, 0);
    BOOL lit = is_hot(Z_ROW, i) || is_hot(Z_SIDE, i) || (win.selected == i && GetFocus() == win.wnd);
    round_box(dc, c, (float)dp(14), lit ? HOVER : SURFACE, 255);
    icon(dc, glyphs[r->kind], (RECT){c.left + dp(8), c.top, c.left + dp(46), c.bottom}, r->sent ? MUTED : TEXT);
    RECT t = {c.left + dp(52), c.top + dp(11), c.right - dp(52), c.bottom - dp(13) - r->foot};
    write_text(dc, r->title, t, win.title, r->sent ? SOFT : TEXT, WRAP);
    RECT d = {t.left, c.bottom - dp(11) - r->foot, t.right, c.bottom - dp(9)};
    write_text(dc, r->detail, d, win.fine, MUTED, WRAP);
    RECT s = side_box(r, c);
    if (is_hot(Z_SIDE, i)) round_box(dc, s, (float)dp(20), 0x3A444F, 255);
    icon(dc, r->kind == 2 ? 0xE838 : 0xE8C8, s, r->sent ? MUTED : TEXT);
}

static void draw_question(HDC dc) {
    RECT all = {0, 0, win.w, win.h};
    round_box(dc, all, 0.5f, 0, 150);
    RECT c = {dp(24), win.ok.top - dp(138), win.w - dp(24), win.ok.bottom + dp(18)};
    round_box(dc, c, (float)dp(16), HOVER, 255);
    RECT t = {c.left + dp(20), c.top + dp(18), c.right - dp(20), win.ok.top};
    write_text(dc, L"Tout effacer ?", t, win.head, TEXT, DT_SINGLELINE);
    t.top += dp(36);
    write_text(dc, L"L'historique de ce PC sera vidé. Les fichiers reçus restent dans leur dossier, et le téléphone garde son propre historique.", t, win.title, SOFT, DT_WORDBREAK);
    for (int i = 0; i < 2; i++) {
        RECT b = i ? win.ok : win.cancel;
        BOOL lit = is_hot(i ? Z_OK : Z_CANCEL, -1);
        if (win.ask_ok == i) { // choix du clavier
            RECT o = b;
            InflateRect(&o, dp(2), dp(2));
            round_box(dc, o, (float)dp(22), MUTED, 255);
        }
        round_box(dc, b, (float)dp(20), i ? ACCENT : lit ? 0x4A5561 : 0x3A444F, 255);
        if (i && lit) round_box(dc, b, (float)dp(20), WHITE, 30);
        write_text(dc, i ? L"Effacer" : L"Annuler", b, win.title, WHITE, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
    }
}

static void paint(HDC dc) {
    RECT all = {0, 0, win.w, win.h};
    fill(dc, all, BACK);
    SetBkMode(dc, TRANSPARENT);

    IntersectClipRect(dc, 0, win.list.top, win.w, win.list.bottom);
    for (int i = 0; i < win.count; i++) draw_row(dc, i);
    int view = win.list.bottom - win.list.top;
    if (win.total > view) {
        int len = view * view / win.total, at = win.list.top + (view - len) * win.scroll / (win.total - view);
        round_box(dc, (RECT){win.w - dp(7), at, win.w - dp(4), at + len}, (float)dp(2), 0x4A5561, 255);
    }
    SelectClipRgn(dc, NULL);
    if (!win.count) {
        RECT r = {dp(40), 0, win.w - dp(40), 0};
        const wchar_t *s = L"Ce que votre téléphone envoie s'affichera ici.";
        r.top = (win.list.top + win.list.bottom) / 2 - dp(20);
        r.bottom = win.list.bottom;
        write_text(dc, s, r, win.title, MUTED, DT_CENTER | DT_WORDBREAK);
    }

    write_text(dc, L"Blood Drop", (RECT){dp(20), dp(11), win.clear.left, dp(40)}, win.head, TEXT, DT_SINGLELINE);
    write_text(dc, win.status ? win.status : L"", (RECT){dp(20), dp(39), win.clear.left, dp(59)}, win.fine, MUTED, DT_SINGLELINE | DT_END_ELLIPSIS);
    if (win.count) button(dc, 0xE74D, win.clear, Z_CLEAR, 0, TEXT);
    button(dc, 0xE72C, win.refresh, Z_REFRESH, 0, TEXT);
    if (win.sign) {
        round_box(dc, win.sign_box, (float)dp(22), ACCENT, is_hot(Z_SIGN, -1) ? 225 : 255);
        write_text(dc, L"Relier Google Drive", win.sign_box, win.title, WHITE, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
    }
    button(dc, 0xE710, win.attach, Z_ATTACH, 0, TEXT);
    round_box(dc, win.box, (float)dp(16), SURFACE, 255);
    button(dc, 0xE72A, win.send, Z_SEND, ACCENT, WHITE);
    if (win.asking) draw_question(dc);
}

// ------------------------------------------------------- Mise en page

static void close_rows(int except) {
    for (int i = 0; i < win.count; i++) if (i != except) win.rows[i].target = 0;
    SetTimer(win.wnd, T_MOVE, 10, NULL);
}

static void layout(void) {
    if (!win.edit) return;
    RECT c;
    GetClientRect(win.wnd, &c);
    win.w = c.right;
    win.h = c.bottom;
    int s = dp(44), bottom = win.h - dp(12);
    int count = (int)SendMessageW(win.edit, EM_GETLINECOUNT, 0, 0), lines = clamp(count, 1, 5);
    int box = clamp(lines * win.line + dp(20), s, win.h / 2);
    // Un champ trop court d'un seul pixel cache toute sa dernière ligne : hauteur en lignes entières.
    lines = clamp(lines, 1, (box - dp(12)) / win.line);
    win.refresh = (RECT){win.w - dp(8) - s, dp(12), win.w - dp(8), dp(12) + s};
    win.clear = win.refresh;
    OffsetRect(&win.clear, -s, 0);
    win.sign_box = (RECT){dp(16), dp(68), win.w - dp(16), dp(68) + s};
    win.attach = (RECT){dp(8), bottom - s, dp(8) + s, bottom};
    win.send = (RECT){win.w - dp(10) - s, bottom - s, win.w - dp(10), bottom};
    win.box = (RECT){win.attach.right + dp(4), bottom - box, win.send.left - dp(8), bottom};
    win.list = (RECT){0, win.sign ? win.sign_box.bottom + dp(8) : dp(66), win.w, win.box.top - dp(10)};
    int mid = win.h / 2 + dp(30), half = (win.w - dp(48) - dp(40) - dp(10)) / 2;
    win.cancel = (RECT){dp(44), mid, dp(44) + half, mid + dp(40)};
    win.ok = (RECT){win.w - dp(44) - half, mid, win.w - dp(44), mid + dp(40)};
    MoveWindow(win.edit, win.box.left + dp(14), win.box.top + (box - lines * win.line) / 2, win.box.right - win.box.left - dp(28), lines * win.line, TRUE);
    // Le champ a grandi après que le texte a défilé : remontrer la première ligne.
    if (count <= lines) SendMessageW(win.edit, EM_LINESCROLL, 0, -SendMessageW(win.edit, EM_GETFIRSTVISIBLELINE, 0, 0));

    HDC dc = GetDC(win.wnd);
    HGDIOBJ old = SelectObject(dc, win.title);
    int y = 0;
    for (int i = 0; i < win.count; i++) {
        Row *r = &win.rows[i];
        RECT t = {0, 0, win.w - dp(24) - dp(104), 0};
        DrawTextW(dc, r->title, -1, &t, DT_CALCRECT | DT_WORDBREAK | DT_EDITCONTROL | DT_NOPREFIX);
        RECT d = {0, 0, win.w - dp(24) - dp(104), 0};
        SelectObject(dc, win.fine);
        DrawTextW(dc, r->detail, -1, &d, DT_CALCRECT | DT_WORDBREAK | DT_EDITCONTROL | DT_NOPREFIX);
        SelectObject(dc, win.title);
        r->foot = clamp(d.bottom, dp(16), dp(34));
        r->y = y;
        r->h = dp(11) + clamp(t.bottom, win.line, 3 * win.line) + dp(2) + r->foot + dp(11);
        y += r->h + dp(8);
    }
    SelectObject(dc, old);
    ReleaseDC(win.wnd, dc);
    win.total = y;
    win.scroll = clamp(win.scroll, 0, win.total - (win.list.bottom - win.list.top));
    redraw();
}

static void fonts(void) {
    HFONT *all[] = {&win.title, &win.head, &win.fine, &win.icons};
    static const struct { float size; int weight; const wchar_t *face; } want[] = {
        {15, FW_NORMAL, L"Segoe UI"}, {20, FW_SEMIBOLD, L"Segoe UI"}, {12.5f, FW_NORMAL, L"Segoe UI"}, {18, FW_NORMAL, L"Segoe Fluent Icons"}};
    for (int i = 0; i < 4; i++) {
        HFONT old = *all[i];
        *all[i] = CreateFontW(-dp(want[i].size), 0, 0, 0, want[i].weight, 0, 0, 0, DEFAULT_CHARSET, 0, 0, CLEARTYPE_QUALITY, 0, want[i].face);
        if (i == 0 && win.edit) SendMessageW(win.edit, WM_SETFONT, (WPARAM)*all[i], FALSE);
        if (old) DeleteObject(old);
    }
    HDC dc = GetDC(NULL);
    HGDIOBJ old = SelectObject(dc, win.title);
    TEXTMETRICW m;
    GetTextMetricsW(dc, &m);
    win.line = m.tmHeight;
    SelectObject(dc, old);
    ReleaseDC(NULL, dc);
}

// ------------------------------------------------------------- Actions

static void push(int code, const wchar_t *text) { queue_push(&win.queue, code, text ? _wcsdup(text) : NULL); }

static void close_window(void) {
    if (win.closing) return;
    win.closing = TRUE;
    HWND tray = FindWindowW(local_name(TRAY_CLASS), NULL);
    if (tray) PostMessageW(tray, WM_FLYOUT_GONE, 0, 0);
    DestroyWindow(win.wnd);
}

static void ask(BOOL on) {
    if (on && !win.count) return;
    win.asking = on;
    win.ask_ok = FALSE;
    win.hot = (Hit){Z_NONE, -1};
    ShowWindow(win.edit, on ? SW_HIDE : SW_SHOW); // un contrôle passerait par-dessus la question
    SetFocus(on ? win.wnd : win.edit);
    redraw();
}

static void remove_row(int i) {
    push(WIN_DELETE, win.rows[i].id);
    memmove(win.rows + i, win.rows + i + 1, (size_t)(win.count - i - 1) * sizeof *win.rows);
    win.count--;
    win.selected = clamp(win.selected, 0, win.count - 1);
    win.hot = (Hit){Z_NONE, -1};
    layout();
}

static void send_draft(void) {
    int n = GetWindowTextLengthW(win.edit);
    wchar_t *s = calloc((size_t)n + 1, sizeof *s);
    if (!s) return;
    GetWindowTextW(win.edit, s, n + 1);
    if (!s[wcsspn(s, L" \t\r\n")]) { free(s); return; }
    queue_push(&win.queue, WIN_SEND, s);
    win.scroll = 0; // l'élément envoyé apparaît en haut
    SetWindowTextW(win.edit, L"");
    layout();
}

static void click(Hit h) {
    switch (h.zone) {
    case Z_CLEAR: ask(TRUE); break;
    case Z_REFRESH: push(WIN_REFRESH, NULL); break;
    case Z_SIGN: push(WIN_SIGN_IN, NULL); break;
    case Z_SEND: send_draft(); break;
    case Z_CANCEL: ask(FALSE); break;
    case Z_OK:
        ask(FALSE);
        win.count = 0;
        push(WIN_CLEAR, NULL);
        layout();
        break;
    case Z_ATTACH: {
        win.dialog = TRUE;
        wchar_t *files = pick_files(win.wnd);
        win.dialog = FALSE;
        if (files) queue_push(&win.queue, WIN_FILES, files);
        break;
    }
    case Z_ROW:
        if (win.rows[h.row].target > 0) close_rows(-1);
        else push(WIN_ACT, win.rows[h.row].id);
        break;
    case Z_SIDE: push(WIN_SIDE, win.rows[h.row].id); break;
    case Z_TRASH: remove_row(h.row); break;
    default: break;
    }
}

static Hit hit(POINT p) {
    if (win.asking) return (Hit){PtInRect(&win.ok, p) ? Z_OK : PtInRect(&win.cancel, p) ? Z_CANCEL : Z_NONE, -1};
    if (win.count && PtInRect(&win.clear, p)) return (Hit){Z_CLEAR, -1};
    if (PtInRect(&win.refresh, p)) return (Hit){Z_REFRESH, -1};
    if (win.sign && PtInRect(&win.sign_box, p)) return (Hit){Z_SIGN, -1};
    if (PtInRect(&win.attach, p)) return (Hit){Z_ATTACH, -1};
    if (PtInRect(&win.send, p)) return (Hit){Z_SEND, -1};
    if (!PtInRect(&win.list, p)) return (Hit){Z_NONE, -1};
    for (int i = 0; i < win.count; i++) {
        Row *r = &win.rows[i];
        RECT c = card_box(r);
        if (!PtInRect(&c, p)) continue;
        if (p.x < c.left + (int)r->shift) return (Hit){Z_TRASH, i};
        OffsetRect(&c, (int)r->shift, 0);
        RECT s = side_box(r, c);
        return (Hit){PtInRect(&s, p) && r->shift < 1 ? Z_SIDE : Z_ROW, i};
    }
    return (Hit){Z_LIST, -1};
}

static void scroll_to(int y) {
    win.scroll = clamp(y, 0, win.total - (win.list.bottom - win.list.top));
    redraw();
}

static void slide(int i, float shift) {
    Row *r = &win.rows[i];
    r->shift = r->target = shift < 0 ? 0 : shift > trash_width() ? trash_width() : shift;
    redraw();
}

static void settle(int i) {
    win.rows[i].target = win.rows[i].shift > trash_width() / 2 ? trash_width() : 0;
    SetTimer(win.wnd, T_MOVE, 10, NULL);
}

static void mouse_move(POINT p) {
    if (win.down.zone && !win.drag) {
        int dx = p.x - win.press.x, dy = p.y - win.press.y, slop = dp(6);
        BOOL on_row = win.down.zone == Z_ROW || win.down.zone == Z_SIDE || win.down.zone == Z_TRASH;
        if (on_row && abs(dx) > slop && abs(dx) > abs(dy)) {
            win.drag = 1;
            win.from = win.rows[win.down.row].shift;
            close_rows(win.down.row);
        } else if ((on_row || win.down.zone == Z_LIST) && abs(dy) > slop) {
            win.drag = 2;
            win.from = (float)win.scroll;
        }
    }
    if (win.drag == 1) slide(win.down.row, win.from + (float)(p.x - win.press.x));
    else if (win.drag == 2) scroll_to((int)win.from - (p.y - win.press.y));
    else {
        Hit h = hit(p);
        if (h.zone != win.hot.zone || h.row != win.hot.row) { win.hot = h; redraw(); }
        if (!win.tracking) {
            TRACKMOUSEEVENT t = {.cbSize = sizeof t, .dwFlags = TME_LEAVE, .hwndTrack = win.wnd};
            win.tracking = TrackMouseEvent(&t);
        }
    }
}

static void mouse_up(POINT p) {
    Hit was = win.down, now = hit(p);
    int drag = win.drag;
    win.down = (Hit){Z_NONE, -1};
    win.drag = 0;
    ReleaseCapture();
    if (drag == 1) settle(was.row);
    else if (!drag && was.zone && was.zone == now.zone && was.row == now.row) click(was);
    redraw();
}

static void animate(void) {
    BOOL more = FALSE;
    for (int i = 0; i < win.count; i++) {
        Row *r = &win.rows[i];
        if (win.drag == 1 && win.down.row == i) continue;
        float d = r->target - r->shift;
        if (d == 0) continue;
        r->shift = fabsf(d) < 1 ? r->target : r->shift + d * .3f;
        more = TRUE;
    }
    if (more) redraw(); else KillTimer(win.wnd, T_MOVE);
}

// Une ligne par élément : id, genre, envoyé, titre, détail, séparés par 0x1F, terminés par 0x1E.
static void set_rows(wchar_t *text) {
    size_t n = 0;
    for (wchar_t *p = text; *p; p++) n += *p == 0x1E;
    Row *rows = calloc(n + 1, sizeof *rows);
    if (!rows) { free(text); return; }
    int count = 0, held = -1;
    wchar_t *held_id = win.down.row >= 0 && win.down.row < win.count ? win.rows[win.down.row].id : NULL;
    for (wchar_t *p = text, *end; (end = wcschr(p, 0x1E)); p = end + 1) {
        wchar_t *f[5] = {p};
        *end = 0;
        int k = 1;
        for (wchar_t *q = p; *q && k < 5; q++) if (*q == 0x1F) { *q = 0; f[k++] = q + 1; }
        if (k < 5) continue;
        Row *r = &rows[count];
        *r = (Row){.id = f[0], .kind = clamp(*f[1] - L'0', 0, 2), .sent = *f[2] == L'1', .title = f[3], .detail = f[4]};
        for (int i = 0; i < win.count; i++) if (!wcscmp(win.rows[i].id, r->id)) { r->shift = win.rows[i].shift; r->target = win.rows[i].target; }
        if (held_id && !wcscmp(held_id, r->id)) held = count;
        count++;
    }
    // Un nouvel élément ne doit pas se glisser sous le doigt ou le curseur.
    if (win.down.row >= 0) {
        win.down.row = held;
        if (held < 0) { win.down.zone = Z_NONE; win.drag = 0; }
    }
    free(win.rows);
    free(win.store);
    win.rows = rows;
    win.store = text;
    win.count = count;
    win.selected = clamp(win.selected, 0, count - 1);
    win.hot = (Hit){Z_NONE, -1};
    layout();
}

static BOOL list_key(WPARAM key) {
    int i = win.selected;
    switch (key) {
    case VK_UP: case VK_DOWN: case VK_HOME: case VK_END: {
        if (!win.count) return TRUE;
        win.selected = i = clamp(key == VK_HOME ? 0 : key == VK_END ? win.count - 1 : i + (key == VK_UP ? -1 : 1), 0, win.count - 1);
        int view = win.list.bottom - win.list.top;
        if (win.rows[i].y < win.scroll) win.scroll = win.rows[i].y;
        if (win.rows[i].y + win.rows[i].h > win.scroll + view) win.scroll = win.rows[i].y + win.rows[i].h - view;
        redraw();
        return TRUE;
    }
    case VK_RETURN: if (i < win.count) push(WIN_ACT, win.rows[i].id); return TRUE;
    case VK_DELETE: if (i < win.count) remove_row(i); return TRUE;
    case 'C': if (GetKeyState(VK_CONTROL) < 0 && i < win.count) push(WIN_SIDE, win.rows[i].id); return TRUE;
    }
    return FALSE;
}

static void main_key(WPARAM key) {
    if (win.asking) {
        if (key == VK_ESCAPE) ask(FALSE);
        else if (key == VK_RETURN) click((Hit){win.ask_ok ? Z_OK : Z_CANCEL, -1});
        else if (key == VK_TAB || key == VK_LEFT || key == VK_RIGHT) { win.ask_ok = !win.ask_ok; redraw(); }
        return;
    }
    if (key == VK_ESCAPE) close_window();
    else if (key == VK_F5) push(WIN_REFRESH, NULL);
    else if (key == VK_TAB) { SetFocus(win.edit); redraw(); }
    else list_key(key);
}

static LRESULT CALLBACK edit_proc(HWND h, UINT m, WPARAM w, LPARAM l) {
    if (m == WM_KEYDOWN) {
        BOOL ctrl = GetKeyState(VK_CONTROL) < 0;
        if (w == VK_ESCAPE) { close_window(); return 0; }
        if (w == VK_F5) { push(WIN_REFRESH, NULL); return 0; }
        if (w == VK_TAB) { SetFocus(win.wnd); redraw(); return 0; }
        if (w == VK_RETURN && GetKeyState(VK_SHIFT) >= 0 && !ctrl) { send_draft(); return 0; }
        if (w == 'A' && ctrl) { SendMessageW(h, EM_SETSEL, 0, -1); return 0; }
    }
    if (m == WM_CHAR && (w == VK_TAB || w == VK_ESCAPE || w == 1 || (w == VK_RETURN && GetKeyState(VK_SHIFT) >= 0))) return 0;
    if (m == WM_MOUSEWHEEL && SendMessageW(h, EM_GETLINECOUNT, 0, 0) <= 5) return SendMessageW(win.wnd, m, w, l);
    LRESULT r = CallWindowProcW(win.edit_proc, h, m, w, l);
    if (m == WM_PAINT && !GetWindowTextLengthW(h)) {
        HDC dc = GetDC(h);
        RECT c;
        SendMessageW(h, EM_GETRECT, 0, (LPARAM)&c);
        SetBkMode(dc, TRANSPARENT);
        write_text(dc, L"Texte ou lien pour le téléphone", c, win.title, MUTED, DT_SINGLELINE | DT_END_ELLIPSIS);
        ReleaseDC(h, dc);
    }
    return r;
}

static LRESULT CALLBACK window_proc(HWND h, UINT m, WPARAM w, LPARAM l) {
    POINT p = {GET_X_LPARAM(l), GET_Y_LPARAM(l)};
    switch (m) {
    case WM_ERASEBKGND: return 1;
    case WM_PAINT: {
        PAINTSTRUCT ps;
        HDC dc = BeginPaint(h, &ps), mem = CreateCompatibleDC(dc);
        HBITMAP image = CreateCompatibleBitmap(dc, win.w, win.h);
        HGDIOBJ old = SelectObject(mem, image), font = GetCurrentObject(mem, OBJ_FONT);
        paint(mem);
        BitBlt(dc, 0, 0, win.w, win.h, mem, 0, 0, SRCCOPY);
        SelectObject(mem, font);
        SelectObject(mem, old);
        DeleteObject(image);
        DeleteDC(mem);
        EndPaint(h, &ps);
        return 0;
    }
    case WM_CTLCOLOREDIT:
        SetTextColor((HDC)w, color(TEXT));
        SetBkColor((HDC)w, color(SURFACE));
        return (LRESULT)win.surface;
    case WM_COMMAND: if (HIWORD(w) == EN_CHANGE) { layout(); InvalidateRect(win.edit, NULL, TRUE); } return 0;
    case WM_LBUTTONDOWN:
        win.down = win.hot = hit(p);
        win.press = p;
        win.drag = 0;
        if (win.down.zone != Z_TRASH && win.down.zone != Z_ROW) close_rows(-1);
        if (win.down.row >= 0) win.selected = win.down.row;
        SetCapture(h);
        redraw();
        return 0;
    case WM_MOUSEMOVE: mouse_move(p); return 0;
    case WM_LBUTTONUP: mouse_up(p); return 0;
    case WM_CAPTURECHANGED:
        if (win.drag == 1 && win.down.row >= 0) settle(win.down.row);
        win.down = (Hit){Z_NONE, -1};
        win.drag = 0;
        return 0;
    case WM_MOUSELEAVE: win.tracking = FALSE; win.hot = (Hit){Z_NONE, -1}; redraw(); return 0;
    case WM_MOUSEWHEEL: if (!win.asking) scroll_to(win.scroll - GET_WHEEL_DELTA_WPARAM(w) * dp(72) / WHEEL_DELTA); return 0;
    case WM_MOUSEHWHEEL: { // glissement à deux doigts sur un pavé tactile
        ScreenToClient(h, &p);
        Hit at = hit(p);
        if (at.row < 0) return 0;
        close_rows(at.row);
        slide(at.row, win.rows[at.row].shift - (float)GET_WHEEL_DELTA_WPARAM(w) * (float)dp(48) / WHEEL_DELTA);
        SetTimer(h, T_SETTLE, 150, NULL);
        return 0;
    }
    case WM_TIMER:
        if (w == T_MOVE) animate();
        else {
            KillTimer(h, T_SETTLE);
            for (int i = 0; i < win.count; i++) if (win.rows[i].shift > 0) settle(i);
        }
        return 0;
    case WM_KEYDOWN: main_key(w); return 0;
    case WM_SETFOCUS: redraw(); return 0;
    case WM_ACTIVATE:
        if (LOWORD(w) != WA_INACTIVE) { if (!win.asking) SetFocus(win.edit); }
        // Un clic ailleurs ferme la fenêtre, sauf si un texte est en cours d'écriture.
        else if (!win.dialog && !GetWindowTextLengthW(win.edit)) close_window();
        return 0;
    case WM_DPICHANGED: {
        RECT *r = (RECT *)l;
        win.dpi = LOWORD(w);
        fonts();
        SetWindowPos(h, NULL, r->left, r->top, r->right - r->left, r->bottom - r->top, SWP_NOZORDER | SWP_NOACTIVATE);
        layout();
        return 0;
    }
    case WM_ROWS: set_rows((wchar_t *)l); return 0;
    case WM_STATUS: free(win.status); win.status = (wchar_t *)l; redraw(); return 0;
    case WM_SIGN: if (win.sign != (BOOL)w) { win.sign = (BOOL)w; layout(); } return 0;
    case WM_DRAFT:
        if (!GetWindowTextLengthW(win.edit)) SetWindowTextW(win.edit, (wchar_t *)l);
        free((wchar_t *)l);
        return 0;
    case WM_FRONT: SetForegroundWindow(h); return 0;
    case WM_CLOSE: close_window(); return 0;
    case WM_DESTROY: push(WIN_CLOSE, NULL); PostQuitMessage(0); return 0;
    }
    return DefWindowProcW(h, m, w, l);
}

static DWORD WINAPI window_main(LPVOID unused) {
    (void)unused;
    CoInitializeEx(NULL, COINIT_APARTMENTTHREADED);
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    ULONG_PTR token;
    GdiplusStartup(&token, &(GdiplusInput){.version = 1}, NULL);
    HINSTANCE self = GetModuleHandleW(NULL);
    WNDCLASSEXW k = {.cbSize = sizeof k, .lpfnWndProc = window_proc, .hInstance = self, .hCursor = LoadCursorW(NULL, IDC_ARROW),
                     .hIcon = LoadIconW(self, MAKEINTRESOURCEW(1)), .lpszClassName = local_name(WINDOW_CLASS)};
    RegisterClassExW(&k);

    // Près de l'horloge, sur l'écran où l'utilisateur vient de cliquer.
    POINT mouse;
    GetCursorPos(&mouse);
    MONITORINFO mon = {.cbSize = sizeof mon};
    GetMonitorInfoW(MonitorFromPoint(mouse, MONITOR_DEFAULTTOPRIMARY), &mon);
    RECT area = mon.rcWork;
    win.hot = win.down = (Hit){Z_NONE, -1};
    win.surface = CreateSolidBrush(color(SURFACE));
    win.wnd = CreateWindowExW(WS_EX_TOOLWINDOW, k.lpszClassName, L"Blood Drop", WS_POPUP | WS_CLIPCHILDREN, area.right - 1, area.bottom - 1, 1, 1, NULL, NULL, self, NULL);
    if (win.wnd) {
        win.dpi = (int)GetDpiForWindow(win.wnd);
        fonts();
        win.edit = CreateWindowExW(0, L"EDIT", L"", WS_CHILD | WS_VISIBLE | ES_MULTILINE | ES_AUTOVSCROLL, 0, 0, 100, 20, win.wnd, NULL, self, NULL);
        win.edit_proc = (WNDPROC)SetWindowLongPtrW(win.edit, GWLP_WNDPROC, (LONG_PTR)edit_proc);
        SendMessageW(win.edit, WM_SETFONT, (WPARAM)win.title, FALSE);
        SendMessageW(win.edit, EM_SETLIMITTEXT, 1000000, 0);
        DWORD round = 2; // DWMWCP_ROUND
        DwmSetWindowAttribute(win.wnd, 33, &round, sizeof round); // DWMWA_WINDOW_CORNER_PREFERENCE
        int cx = clamp(dp(380), 0, area.right - area.left), cy = clamp(dp(580), 0, area.bottom - area.top - dp(24));
        SetWindowPos(win.wnd, HWND_TOP, area.right - cx - dp(12), area.bottom - cy - dp(12), cx, cy, 0);
        layout();
    }
    SetEvent(win.ready);
    MSG msg;
    while (win.wnd && GetMessageW(&msg, NULL, 0, 0) > 0) { TranslateMessage(&msg); DispatchMessageW(&msg); }
    return 0;
}

// ----------------------------------------------------------- Vers Blood

// 1 : fenêtre prête, encore cachée. 0 : une autre est déjà ouverte, elle passe au premier plan.
int32_t bd_win_open(void) {
    HWND other = FindWindowW(local_name(WINDOW_CLASS), NULL);
    if (other) {
        DWORD owner = 0;
        GetWindowThreadProcessId(other, &owner);
        AllowSetForegroundWindow(owner);
        PostMessageW(other, WM_FRONT, 0, 0);
        return 0;
    }
    if (!queue_open(&win.queue) || !(win.ready = CreateEventW(NULL, TRUE, FALSE, NULL))) return last_error();
    HANDLE t = CreateThread(NULL, 0, window_main, NULL, 0, NULL);
    if (!t) return last_error();
    CloseHandle(t);
    WaitForSingleObject(win.ready, INFINITE);
    return win.wnd ? 1 : -1;
}

int32_t bd_win_is_open(void) { return FindWindowW(local_name(WINDOW_CLASS), NULL) != NULL; }

// À appeler après les premières lignes : la fenêtre apparaît déjà remplie.
int32_t bd_win_show(void) {
    ShowWindowAsync(win.wnd, SW_SHOW);
    return PostMessageW(win.wnd, WM_FRONT, 0, 0) ? 0 : last_error();
}

int32_t bd_win_wait(uint32_t timeout_ms, uint8_t *out, size_t cap, uint32_t *len) { return queue_wait(&win.queue, timeout_ms, out, cap, len); }

static int32_t post_text(UINT message, In text, size_t n) {
    wchar_t *w = widen(text, n);
    if (!w) return -ERROR_INVALID_DATA;
    if (PostMessageW(win.wnd, message, 0, (LPARAM)w)) return 0;
    free(w);
    return last_error();
}

int32_t bd_win_rows(In text, size_t n) { return post_text(WM_ROWS, text, n); }
int32_t bd_win_status(In text, size_t n) { return post_text(WM_STATUS, text, n); }
int32_t bd_win_draft(In text, size_t n) { return post_text(WM_DRAFT, text, n); }
int32_t bd_win_sign(uint32_t on) { return PostMessageW(win.wnd, WM_SIGN, on != 0, 0) ? 0 : last_error(); }

// État du daemon : -1 s'il ne tourne pas, sinon bit 0 : en pause, bits 1 et 2 : santé + 1 (0 : inconnue), puis compteur de relèves.
int32_t bd_daemon_state(void) {
    HWND tray = FindWindowW(local_name(TRAY_CLASS), NULL);
    if (!tray) return -1;
    return (int32_t)((UINT_PTR)GetPropW(tray, L"state") << 1 | (GetPropW(tray, L"paused") ? 1 : 0));
}

int32_t bd_daemon_check(void) {
    HWND tray = FindWindowW(local_name(TRAY_CLASS), NULL);
    return tray && PostMessageW(tray, WM_CHECK, 0, 0) ? 0 : -1;
}
