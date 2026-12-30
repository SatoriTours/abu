/* Included once by native.c. No account or task content enters the desktop shell. */
#ifndef ABU_CHECK_SECONDS
#define ABU_CHECK_SECONDS 15
#endif
#ifndef _WIN32
#include <unistd.h>
#define WATCHER "org.kde.StatusNotifierWatcher"
#define SNI "org.kde.StatusNotifierItem"
#define NOTIFY "org.freedesktop.Notifications"
static GDBusConnection *bus;
static guint menuObject, trayObject, watcherGone, hostGone, watchTimer, noteId, noteAction;
static gboolean hidden,registered;
static void showWindow(void){
    hidden=FALSE;
    if(root)gtk_window_present(GTK_WINDOW(root));
}
void abuExit(void){if(root)gtk_window_close(GTK_WINDOW(root));}
int abuNewWindow(void){
    char *exe=g_file_read_link("/proc/self/exe",NULL);
    if(!exe)return 0;
    char *args[]={exe,"--private-window",NULL};
    int ok=g_spawn_async(NULL,args,NULL,G_SPAWN_DEFAULT,NULL,NULL,NULL,NULL);
    g_free(exe);return ok;
}
static void lostBus(GDBusConnection *c,gboolean closed,GError *e,gpointer p){
    if(hidden)showWindow();
}
static int connectBus(void){
    if(!bus){
        bus=g_bus_get_sync(G_BUS_TYPE_SESSION,NULL,NULL);
        if(!bus)return 0;
        g_dbus_connection_set_exit_on_close(bus,FALSE);
        g_signal_connect(bus,"closed",G_CALLBACK(lostBus),NULL);
    }
    return !g_dbus_connection_is_closed(bus);
}
static void watcherSignal(GDBusConnection *c,const char *sender,const char *path,
    const char *iface,const char *signal,GVariant *args,gpointer unused){
    if(!strcmp(signal,"NameOwnerChanged"))registered=FALSE;
    if(hidden)showWindow();
}
static GVariant *trayProperty(GDBusConnection *c,const char *sender,const char *path,
    const char *iface,const char *prop,GError **error,gpointer unused){
    if(!strcmp(prop,"WindowId"))return g_variant_new_uint32(0);
    if(!strcmp(prop,"ItemIsMenu"))return g_variant_new_boolean(FALSE);
    if(!strcmp(prop,"Menu"))return g_variant_new_object_path("/Menu");
    if(!strcmp(prop,"Category"))return g_variant_new_string("ApplicationStatus");
    if(!strcmp(prop,"Status"))return g_variant_new_string("Active");
    if(!strcmp(prop,"IconName"))return g_variant_new_string("mail-message-new");
    return g_variant_new_string("Abu Desktop");
}
static void trayClick(GDBusConnection *c,const char *sender,const char *path,
    const char *iface,const char *method,GVariant *args,GDBusMethodInvocation *call,gpointer unused){
    /* A right click restores the window, where Exit is always explicit. */
    g_dbus_method_invocation_return_value(call,NULL);
    showWindow();
}
int abuHide(void);
static void menuCall(GDBusConnection *c,const char *sender,const char *path,
    const char *iface,const char *method,GVariant *args,GDBusMethodInvocation *call,gpointer unused){
    if(!strcmp(method,"GetLayout")){
        GVariantBuilder items;
        const char *label[]={"","显示","隐藏","退出"};
        g_variant_builder_init(&items,G_VARIANT_TYPE("av"));
        for(int i=1;i<=3;i++){
            GVariantBuilder props;
            g_variant_builder_init(&props,G_VARIANT_TYPE("a{sv}"));
            g_variant_builder_add(&props,"{sv}","label",g_variant_new_string(label[i]));
            g_variant_builder_add(&items,"v",g_variant_new("(ia{sv}av)",i,&props,NULL));
        }
        g_dbus_method_invocation_return_value(call,g_variant_new("(u(ia{sv}av))",1u,0,NULL,&items));
    }else if(!strcmp(method,"AboutToShow")){
        g_dbus_method_invocation_return_value(call,g_variant_new("(b)",FALSE));
    }else{
        gint id;const char *action;
        g_variant_get_child(args,0,"i",&id);
        g_variant_get_child(args,1,"&s",&action);
        g_dbus_method_invocation_return_value(call,NULL);
        if(!strcmp(action,"clicked")){
            if(id==1)showWindow();
            if(id==2)abuHide();
            if(id==3)abuExit();
        }
    }
}
int abuHide(void){
    if(!root || !connectBus())return 0;
    if(!menuObject){
        static const GDBusInterfaceVTable menuTable={.method_call=menuCall};
        GDBusNodeInfo *node=g_dbus_node_info_new_for_xml(
            "<node><interface name='com.canonical.dbusmenu'>"
            "<method name='GetLayout'><arg type='i'/><arg type='i'/><arg type='as'/>"
            "<arg type='u' direction='out'/><arg type='(ia{sv}av)' direction='out'/></method>"
            "<method name='Event'><arg type='i'/><arg type='s'/><arg type='v'/><arg type='u'/></method>"
            "<method name='AboutToShow'><arg type='i'/><arg type='b' direction='out'/></method>"
            "</interface></node>",NULL);
        if(!node)return 0;
        menuObject=g_dbus_connection_register_object(bus,"/Menu",node->interfaces[0],&menuTable,NULL,NULL,NULL);
        g_dbus_node_info_unref(node);
        if(!menuObject)return 0;
    }
    if(!trayObject){
        static const GDBusInterfaceVTable table={.method_call=trayClick,.get_property=trayProperty};
        GDBusNodeInfo *node=g_dbus_node_info_new_for_xml(
            "<node><interface name='" SNI "'>"
            "<method name='Activate'><arg type='i'/><arg type='i'/></method>"
            "<method name='SecondaryActivate'><arg type='i'/><arg type='i'/></method>"
            "<method name='ContextMenu'><arg type='i'/><arg type='i'/></method>"
            "<property name='Category' type='s' access='read'/>"
            "<property name='Id' type='s' access='read'/>"
            "<property name='Title' type='s' access='read'/>"
            "<property name='IconName' type='s' access='read'/>"
            "<property name='Status' type='s' access='read'/>"
            "<property name='WindowId' type='u' access='read'/>"
            "<property name='Menu' type='o' access='read'/>"
            "<property name='ItemIsMenu' type='b' access='read'/></interface></node>",NULL);
        if(!node)return 0;
        trayObject=g_dbus_connection_register_object(bus,"/StatusNotifierItem",node->interfaces[0],&table,NULL,NULL,NULL);
        g_dbus_node_info_unref(node);
        if(!trayObject)return 0;
        watcherGone=g_dbus_connection_signal_subscribe(bus,"org.freedesktop.DBus","org.freedesktop.DBus",
            "NameOwnerChanged","/org/freedesktop/DBus",WATCHER,0,watcherSignal,NULL,NULL);
        hostGone=g_dbus_connection_signal_subscribe(bus,WATCHER,WATCHER,
            "StatusNotifierHostUnregistered",NULL,NULL,0,watcherSignal,NULL,NULL);
    }
    GVariant *reply=g_dbus_connection_call_sync(bus,WATCHER,"/StatusNotifierWatcher",
        "org.freedesktop.DBus.Properties","Get",g_variant_new("(ss)",WATCHER,"IsStatusNotifierHostRegistered"),
        G_VARIANT_TYPE("(v)"),G_DBUS_CALL_FLAGS_NO_AUTO_START,1200,NULL,NULL);
    if(!reply)return 0;
    GVariant *value=NULL;
    g_variant_get(reply,"(v)",&value);
    int ok=g_variant_is_of_type(value,G_VARIANT_TYPE_BOOLEAN)&&g_variant_get_boolean(value);
    g_variant_unref(value);g_variant_unref(reply);
    if(!ok)return 0;
    if(!registered){
        reply=g_dbus_connection_call_sync(bus,WATCHER,"/StatusNotifierWatcher",WATCHER,
            "RegisterStatusNotifierItem",g_variant_new("(s)","/StatusNotifierItem"),
            G_VARIANT_TYPE_UNIT,G_DBUS_CALL_FLAGS_NO_AUTO_START,1200,NULL,NULL);
        if(!reply)return 0;
        g_variant_unref(reply);registered=TRUE;
    }
    hidden=TRUE;gtk_widget_set_visible(root,FALSE);return 1;
}
static gboolean watchTick(gpointer unused){
    /* A focus click can be discarded while Leaf replaces a disabled menu. */
    if(root && (!command || (!idle && command==FOCUSED)))post(WATCH);
    return G_SOURCE_CONTINUE;
}
static void notifyAction(GDBusConnection *c,const char *sender,const char *path,
    const char *iface,const char *signal,GVariant *args,gpointer unused){
    guint id;const char *action;
    if(!g_variant_is_of_type(args,G_VARIANT_TYPE("(us)")))return;
    g_variant_get(args,"(u&s)",&id,&action);
    if(noteId && id==noteId && !strcmp(action,"default")){
        showWindow();
        if(groupNotice)post(GROUP_NOTICE);
    }
}
void abuClearGroupNotify(void){
    if(!groupNotice)return;
    groupNotice=0;
    if(noteId && bus){
        GVariant *r=g_dbus_connection_call_sync(bus,NOTIFY,"/org/freedesktop/Notifications",NOTIFY,
            "CloseNotification",g_variant_new("(u)",noteId),NULL,G_DBUS_CALL_FLAGS_NO_AUTO_START,600,NULL,NULL);
        if(r)g_variant_unref(r);
        noteId=0;
    }
}
void abuWatch(int enabled){
    if(!enabled)groupNotice=0;
    if(enabled && !watchTimer)watchTimer=g_timeout_add_seconds(ABU_CHECK_SECONDS,watchTick,NULL);
    if(!enabled && watchTimer){g_source_remove(watchTimer);watchTimer=0;}
    if(!enabled && noteId && bus){
        GVariant *r=g_dbus_connection_call_sync(bus,NOTIFY,"/org/freedesktop/Notifications",NOTIFY,
            "CloseNotification",g_variant_new("(u)",noteId),NULL,G_DBUS_CALL_FLAGS_NO_AUTO_START,600,NULL,NULL);
        if(r)g_variant_unref(r);
        noteId=0;
    }
}
int abuNotify(int group){
    groupNotice=group;
    if(!connectBus())return 0;
    if(!noteAction)noteAction=g_dbus_connection_signal_subscribe(bus,NOTIFY,NOTIFY,"ActionInvoked",
        "/org/freedesktop/Notifications",NULL,0,notifyAction,NULL,NULL);
    const char *actions[]={"default","打开",NULL};
    GVariant *r=g_dbus_connection_call_sync(bus,NOTIFY,"/org/freedesktop/Notifications",NOTIFY,
        "Notify",g_variant_new("(susss^asa{sv}i)","Abu Desktop",noteId,"mail-message-new",
        "布灵",group==2?"群里有人点名了你":group?"群聊有新消息":"任务状态已更新，请打开任务中心查看。",actions,NULL,8000),
        G_VARIANT_TYPE("(u)"),0,1200,NULL,NULL);
    if(!r)return 0;
    g_variant_get(r,"(u)",&noteId);g_variant_unref(r);
    return 1;
}
void abuCleanup(void){
    abuWatch(0);
    if(!bus)return;
    if(noteAction)g_dbus_connection_signal_unsubscribe(bus,noteAction);
    if(watcherGone)g_dbus_connection_signal_unsubscribe(bus,watcherGone);
    if(hostGone)g_dbus_connection_signal_unsubscribe(bus,hostGone);
    if(menuObject)g_dbus_connection_unregister_object(bus,menuObject);
    if(trayObject)g_dbus_connection_unregister_object(bus,trayObject);
    g_signal_handlers_disconnect_by_func(bus,lostBus,NULL);
    g_clear_object(&bus);
}
#else
#define TRAY_MESSAGE (WM_APP+451)
#define CHECK_TASKS 0xa83e
static NOTIFYICONDATAW icon;
static UINT restored;
static int watching;
void abuExit(void){if(root)PostMessageW(root,WM_CLOSE,0,0);}
int abuNewWindow(void){
    wchar_t path[32768],cmd[]=L"abu.exe --private-window";
    DWORD n=GetModuleFileNameW(NULL,path,32768);
    STARTUPINFOW start={0};PROCESS_INFORMATION proc={0};
    start.cb=sizeof start;
    if(!n||n>=32768||!CreateProcessW(path,cmd,NULL,NULL,FALSE,0,NULL,NULL,&start,&proc))return 0;
    CloseHandle(proc.hThread);CloseHandle(proc.hProcess);return 1;
}
static void showWindow(void){
    if(!root)return;
    ShowWindow(root,SW_RESTORE);SetForegroundWindow(root);
}
static int tray(void){
    if(!root)return 0;
    if(icon.hWnd)return 1;
    restored=RegisterWindowMessageW(L"TaskbarCreated");
    if(!restored)return 0;
    icon.cbSize=sizeof icon;icon.hWnd=root;icon.uID=1;
    icon.uFlags=NIF_MESSAGE|NIF_ICON|NIF_TIP;icon.uCallbackMessage=TRAY_MESSAGE;
    icon.hIcon=LoadIconW(GetModuleHandleW(NULL),MAKEINTRESOURCEW(101));
    if(!icon.hIcon)icon.hIcon=LoadIconW(NULL,MAKEINTRESOURCEW(32512));
    wcscpy(icon.szTip,L"Abu Desktop");
    if(Shell_NotifyIconW(NIM_ADD,&icon))return 1;
    icon.hWnd=NULL;return 0;
}
int abuHide(void){
    if(!tray())return 0;
    ShowWindow(root,SW_HIDE);return 1;
}
void abuClearGroupNotify(void){
    if(!groupNotice)return;
    groupNotice=0;
    if(icon.hWnd){
        icon.uFlags=NIF_INFO;icon.szInfo[0]=0;
        Shell_NotifyIconW(NIM_MODIFY,&icon);
    }
}
void abuWatch(int enabled){
    if(!enabled)groupNotice=0;
    if(!root)return;
    if(enabled && !watching)watching=SetTimer(root,CHECK_TASKS,ABU_CHECK_SECONDS*1000,NULL)!=0;
    if(!enabled && watching){
        KillTimer(root,CHECK_TASKS);watching=0;
        if(icon.hWnd){
            icon.uFlags=NIF_INFO;icon.szInfo[0]=0;
            Shell_NotifyIconW(NIM_MODIFY,&icon);
        }
    }
}
int abuNotify(int group){
    groupNotice=group;
    if(!tray())return 0;
    icon.uFlags=NIF_INFO;
    icon.dwInfoFlags=NIIF_INFO|NIIF_RESPECT_QUIET_TIME;
    wcscpy(icon.szInfoTitle,L"Abu Desktop");
    wcscpy(icon.szInfo,group==2?L"\u7fa4\u91cc\u6709\u4eba\u70b9\u540d\u4e86\u4f60":group?L"\u7fa4\u804a\u6709\u65b0\u6d88\u606f":L"\u4efb\u52a1\u72b6\u6001\u5df2\u66f4\u65b0\uff0c\u8bf7\u6253\u5f00\u4efb\u52a1\u4e2d\u5fc3\u67e5\u770b\u3002");
    return Shell_NotifyIconW(NIM_MODIFY,&icon);
}
void abuCleanup(void){
    abuWatch(0);
    if(icon.hWnd){Shell_NotifyIconW(NIM_DELETE,&icon);icon.hWnd=NULL;}
}
static int shellEvent(HWND w,UINT msg,WPARAM wp,LPARAM lp){
    if(msg==WM_NCDESTROY)abuCleanup();
    if(restored && msg==restored){
        icon.hWnd=NULL;
        if(!tray())showWindow();
    }
    if(msg==WM_TIMER && wp==CHECK_TASKS && watching){
        if(command==FOCUSED)command=0;
        if(!command)post(WATCH);
        return 1;
    }
    if(msg!=TRAY_MESSAGE || wp!=1)return 0;
    if(lp==WM_LBUTTONUP||lp==NIN_BALLOONUSERCLICK)showWindow();
    if(lp==NIN_BALLOONUSERCLICK && groupNotice)post(GROUP_NOTICE);
    if(lp==WM_RBUTTONUP){
        POINT p;GetCursorPos(&p);SetForegroundWindow(w);
        HMENU h=CreatePopupMenu();
        AppendMenuW(h,MF_STRING,1,L"\u663e\u793a");
        AppendMenuW(h,MF_STRING,2,L"\u9690\u85cf");
        AppendMenuW(h,MF_STRING,3,L"\u9000\u51fa");
        int n=TrackPopupMenu(h,TPM_RETURNCMD|TPM_RIGHTBUTTON,p.x,p.y,0,w,NULL);
        DestroyMenu(h);
        if(n==1)showWindow();
        if(n==2)abuHide();
        if(n==3)abuExit();
    }
    return 1;
}
#endif
