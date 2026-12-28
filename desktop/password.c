/* Leaf's input has no password flag. Mask the native editor as it is
 * created, identified by its cue, without reading any keystrokes. */
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif
#include <windows.h>
#include <commctrl.h>
#include <wchar.h>

static HHOOK hook;
static LRESULT CALLBACK mask(int code, WPARAM wp, LPARAM lp) {
    if (code == HC_ACTION) {
        const CWPSTRUCT *msg = (const CWPSTRUCT *)lp;
        extern void abuWindow(const CWPSTRUCT *);
        abuWindow(msg);
        if (msg->message == EM_SETCUEBANNER && msg->lParam &&
            (!wcscmp((LPCWSTR)msg->lParam, L"\u5bb6\u5ead\u8d26\u53f7\u5bc6\u7801") ||
             !wcscmp((LPCWSTR)msg->lParam, L"\u5bb6\u5ead\u9080\u8bf7\u7801") ||
             !wcscmp((LPCWSTR)msg->lParam, L"\u6a21\u578b API Key") ||
             !wcscmp((LPCWSTR)msg->lParam, L"\u516b\u4f4d\u786e\u8ba4\u7801") ||
             !wcscmp((LPCWSTR)msg->lParam, L"\u53d7\u63a7\u9875\u9762\u8f93\u5165")))
            SendMessageW(msg->hwnd, EM_SETPASSWORDCHAR, 0x25cf, 0);
    }
    return CallNextHookEx(hook, code, wp, lp);
}
int installMask(void) {
    hook = SetWindowsHookExW(WH_CALLWNDPROC, mask, NULL, GetCurrentThreadId());
    return hook != NULL;
}
void removeMask(void) { UnhookWindowsHookEx(hook); }
#else
#include <gtk/gtk.h>

static guint signal_id;
static gulong hook;
static gboolean focusSearch(gpointer widget) {
    if (gtk_widget_get_mapped(widget)) gtk_widget_grab_focus(widget);
    return G_SOURCE_REMOVE;
}
static void mask(GtkEntry *entry, GParamSpec *unused, gpointer data) {
    if (!g_strcmp0(gtk_entry_get_placeholder_text(entry), "输入关键词并按回车"))
        g_idle_add_full(G_PRIORITY_DEFAULT_IDLE,focusSearch,g_object_ref(entry),g_object_unref);
    if (!g_strcmp0(gtk_entry_get_placeholder_text(entry), "家庭账号密码") ||
        !g_strcmp0(gtk_entry_get_placeholder_text(entry), "家庭邀请码") ||
        !g_strcmp0(gtk_entry_get_placeholder_text(entry), "模型 API Key") ||
        !g_strcmp0(gtk_entry_get_placeholder_text(entry), "八位确认码") ||
        !g_strcmp0(gtk_entry_get_placeholder_text(entry), "受控页面输入")) {
        gtk_entry_set_visibility(entry, FALSE);
        gtk_entry_set_input_purpose(entry, GTK_INPUT_PURPOSE_PASSWORD);
    }
}
static gboolean mapped(GSignalInvocationHint *hint, guint n, const GValue *values, gpointer data) {
    GtkWidget *widget = g_value_get_object(values);
    extern void abuMap(GtkWidget *);
    abuMap(widget);
    if (GTK_IS_ENTRY(widget)) {
        mask(GTK_ENTRY(widget), NULL, NULL);
        if (!g_object_get_data(G_OBJECT(widget), "abu-mask")) {
            g_signal_connect(widget, "notify::placeholder-text", G_CALLBACK(mask), NULL);
            g_object_set_data(G_OBJECT(widget), "abu-mask", GINT_TO_POINTER(1));
        }
    }
    return TRUE;
}
int installMask(void) {
    /* GTK4 uses the program name as the Wayland app-id without GtkApplication.
       Match the legacy per-user launcher only for its own installed binary. */
    char *installed=g_build_filename(g_get_home_dir(),".local","share","abu-desktop","current","abu",NULL);
    char *exe=g_file_read_link("/proc/self/exe",NULL);
    g_set_prgname(g_strcmp0(exe,installed)==0 ? "local.abu.Desktop" : "abu-desktop");
    g_free(exe);
    g_free(installed);
    g_set_application_name("Abu Desktop");
    if (!gtk_init_check()) return 0;
    gpointer widget_class = g_type_class_ref(GTK_TYPE_WIDGET);
    signal_id = g_signal_lookup("map", GTK_TYPE_WIDGET);
    g_type_class_unref(widget_class);
    if (!signal_id) return 0;
    hook = g_signal_add_emission_hook(signal_id, 0, mapped, NULL, NULL);
    return hook != 0;
}
void removeMask(void) { g_signal_remove_emission_hook(signal_id, hook); }
#endif
