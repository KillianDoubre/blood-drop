// Partagé entre shim.c et window.c.
#pragma once
#include <windows.h>
#include <stdint.h>

typedef const uint8_t *In;

int32_t last_error(void);
wchar_t *widen(In s, size_t n); // à libérer avec free()
int32_t narrow(const wchar_t *s, uint8_t *out, size_t cap, uint32_t *len);

// File d'événements entre un fil d'interface et Blood.
typedef struct Event { struct Event *next; int32_t code; wchar_t *text; } Event;
typedef struct { CRITICAL_SECTION lock; HANDLE wake; Event *first, *last; } Queue;

BOOL queue_open(Queue *q);
void queue_push(Queue *q, int32_t code, wchar_t *text); // prend possession de text
int32_t queue_wait(Queue *q, uint32_t timeout_ms, uint8_t *out, size_t cap, uint32_t *len);

// Chemins choisis, séparés par \n, ou NULL. À libérer avec free().
wchar_t *pick_files(HWND owner);
// Nom propre au dossier de données : un BLOODDROP_HOME de test n'interfère pas avec l'installation.
const wchar_t *local_name(const wchar_t *base);

#define TRAY_CLASS L"BloodDropTray"
enum { WM_TRAY = WM_APP + 1, WM_TIP, WM_STOP, WM_BADGE, WM_CHECK, WM_FLYOUT_GONE };
