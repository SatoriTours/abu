/* Run only under dbus-run-session. No real notification service is contacted. */
#include <gio/gio.h>
#include <stdio.h>
#include <string.h>
#define WATCHER "org.kde.StatusNotifierWatcher"
#define NOTE "org.freedesktop.Notifications"
static GVariant *property(GDBusConnection *c,const char *sender,const char *path,const char *iface,
                         const char *prop,GError **e,gpointer data){
    return g_variant_new_boolean(TRUE);
}
static void call(GDBusConnection *c,const char *sender,const char *path,const char *iface,
                 const char *method,GVariant *args,GDBusMethodInvocation *inv,gpointer data){
    if(!strcmp(method,"RegisterStatusNotifierItem")){
        const char *id;
        g_variant_get(args,"(&s)",&id);
        g_assert_cmpstr(id,==,"/StatusNotifierItem");
        printf("registered %s\n",sender);
    }else if(!strcmp(method,"Notify")){
        const char *title,*body;
        g_variant_get_child(args,3,"&s",&title);
        g_variant_get_child(args,4,"&s",&body);
        g_assert_cmpstr(title,==,"布灵");
        if(!strcmp(body,"任务状态已更新，请打开任务中心查看。"))g_print("private notice\n");
        else if(!strcmp(body,"群里有人点名了你"))g_print("private group mention\n");
        else {
            g_assert_cmpstr(body,==,"群聊有新消息");
            g_print("private group notice\n");
        }
        g_dbus_method_invocation_return_value(inv,g_variant_new("(u)",17u));
        return;
    }else if(!strcmp(method,"CloseNotification"))g_print("closed\n");
    else if(!strcmp(method,"FixtureClick")){
        g_assert(g_dbus_connection_emit_signal(c,NULL,path,NOTE,"ActionInvoked",g_variant_new("(us)",17u,"default"),NULL));
    }
    g_dbus_method_invocation_return_value(inv,NULL);
}
int main(void){
    setbuf(stdout,NULL);
    GDBusConnection *bus=g_bus_get_sync(G_BUS_TYPE_SESSION,NULL,NULL);
    GDBusNodeInfo *info=g_dbus_node_info_new_for_xml(
        "<node><interface name='" WATCHER "'>"
        "<method name='RegisterStatusNotifierItem'><arg type='s'/></method>"
        "<property name='IsStatusNotifierHostRegistered' type='b' access='read'/></interface>"
        "<interface name='" NOTE "'><method name='Notify'><arg type='s'/><arg type='u'/><arg type='s'/>"
        "<arg type='s'/><arg type='s'/><arg type='as'/><arg type='a{sv}'/><arg type='i'/><arg type='u' direction='out'/></method>"
        "<method name='CloseNotification'><arg type='u'/></method>"
        "<method name='FixtureClick'/><signal name='ActionInvoked'><arg type='u'/><arg type='s'/></signal></interface></node>",NULL);
    static const GDBusInterfaceVTable table={.method_call=call,.get_property=property};
    const char *paths[]={"/StatusNotifierWatcher","/org/freedesktop/Notifications"};
    for(int i=0;i<2;i++){
        GDBusInterfaceInfo *iface=info->interfaces[i];
        g_assert(g_dbus_connection_register_object(bus,paths[i],iface,&table,NULL,NULL,NULL));
        g_bus_own_name_on_connection(bus,iface->name,0,NULL,NULL,NULL,NULL);
    }
    g_main_loop_run(g_main_loop_new(NULL,FALSE));
}
