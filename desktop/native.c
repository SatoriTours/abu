/* Bridge only to the current Leaf top-level and its own menu button.
   Native callbacks notify the regular Leaf event pump; no idle polling. */
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

enum { RESIZE=1, NEW_CHAT, FIND_CHAT, FIND_TEXT, BACK, SUBMIT, FILE_READY, BAD_FILE, FOCUSED, TAP, WATCH, NEW_WINDOW, SETTINGS, EDIT_ESCAPE, CHAT_SYNC, DOCUMENT_FILE };
static int command, width, height, composer;
static char *selected;
static size_t size;
static unsigned generation;
static uint64_t documentSerial;
static char *documentPath;
uint64_t abuDocumentSerial(void){return documentSerial;}
const char *abuDocumentPath(void){return documentPath;}
void abuReleaseDocument(void){free(documentPath);documentPath=NULL;documentSerial=0;}
static void documentChoice(uint64_t serial,const char *path){
    abuReleaseDocument();
    documentSerial=serial;
    size_t n=path?strlen(path):0;
    if(n && n<32768){
        documentPath=malloc(n+1);
        if(documentPath)memcpy(documentPath,path,n+1);
    }
}
static int screenEnabled,tapX,tapY;
void abuScreen(int enabled){screenEnabled=enabled;}
int abuTapX(void){return tapX;}
int abuTapY(void){return tapY;}
void abuComposer(int enabled, unsigned epoch) {composer=enabled; generation=epoch;}
int abuWidth(void){return width;}
int abuHeight(void){return height;}
int abuCommand(void){int c=command;command=0;return c;}
size_t abuSize(void){return size;}
const char *abuValue(void){return selected;}
void abuRelease(void){free(selected);selected=NULL;size=0;}
static int take(const void *p,size_t n,int image){
    abuRelease();
    if(!p || !n || n>(image?524288:32768))return BAD_FILE;
    selected=malloc(n+1);
    if(!selected)return BAD_FILE;
    memcpy(selected,p,n); selected[n]=0;
    size=image?n:0;return FILE_READY;
}
#ifndef _WIN32
#include <gtk/gtk.h>
static GtkWidget *root;
static guint idle;
static GtkWidget *modalReturn;
int abuChatForeground(void){
    if(!root || !gtk_widget_get_mapped(root))return 0;
    GdkSurface *surface=gtk_native_get_surface(GTK_NATIVE(root));
    if(!surface || !gdk_surface_get_mapped(surface) ||
       (gdk_toplevel_get_state(GDK_TOPLEVEL(surface)) & GDK_TOPLEVEL_STATE_MINIMIZED))return 0;
    if(gtk_window_is_active(GTK_WINDOW(root)))return 1;
    if(!modalReturn)return 0;
    GtkRoot *dialog=gtk_widget_get_root(modalReturn);
    return GTK_IS_WINDOW(dialog) && gtk_window_is_active(GTK_WINDOW(dialog));
}
/* The quote action lives inside the timeline, not its nested rich-text
   scrollers. Use the actual mapped viewport, including after a reply grows. */
static GtkWidget *chatScroll(GtkWidget *w){
    if(GTK_IS_BUTTON(w) && gtk_widget_get_mapped(w)){
        GtkWidget *box=gtk_button_get_child(GTK_BUTTON(w));
        GtkWidget *label=box?gtk_widget_get_last_child(box):NULL;
        if(GTK_IS_LABEL(label) && !strcmp(gtk_label_get_text(GTK_LABEL(label)),"引用"))
            return gtk_widget_get_ancestor(w,GTK_TYPE_SCROLLED_WINDOW);
    }
    for(GtkWidget *c=gtk_widget_get_first_child(w);c;c=gtk_widget_get_next_sibling(c)){
        GtkWidget *s=chatScroll(c);
        if(s)return s;
    }
    return NULL;
}
int abuChatTail(void){
    if(!root || !gtk_window_is_active(GTK_WINDOW(root)) ||
       g_object_get_data(G_OBJECT(root),"leaf-active-modal"))return 0;
    GtkWidget *s=chatScroll(root);
    if(!s)return 0;
    GtkAdjustment *a=gtk_scrolled_window_get_vadjustment(GTK_SCROLLED_WINDOW(s));
    double page=gtk_adjustment_get_page_size(a);
    return page>0 && gtk_adjustment_get_value(a)+page+1>=gtk_adjustment_get_upper(a);
}
void abuLeaveConfirmation(void){
    /* Unparenting a focused confirmation button makes GTK move focus into
       the new history viewport. Leaf then protects it as a reading anchor. */
    if(root && GTK_IS_BUTTON(gtk_window_get_focus(GTK_WINDOW(root))))
        gtk_window_set_focus(GTK_WINDOW(root),NULL);
}
static GtkWidget *menu(GtkWidget *w){
    if(GTK_IS_BUTTON(w)){
        GtkWidget *box=gtk_button_get_child(GTK_BUTTON(w));
        GtkWidget *label=box?gtk_widget_get_last_child(box):NULL;
        if(GTK_IS_LABEL(label) && !gtk_widget_get_visible(label) &&
           !strcmp(gtk_label_get_text(GTK_LABEL(label)),"Abu · 菜单"))return w;
    }
    for(GtkWidget *c=gtk_widget_get_first_child(w);c;c=gtk_widget_get_next_sibling(c)){
        GtkWidget *b=menu(c); if(b)return b;
    }
    return NULL;
}
static gboolean sendEvent(gpointer data){
    idle=0;
    GtkWidget *b=root?menu(root):NULL;
    if(root && g_object_get_data(G_OBJECT(root),"leaf-active-modal")){
        /* Only the active overlay can receive Leaf events. Never dispatch a
           background action or a focus refresh in the middle of a dialog. */
        b=(command==RESIZE || command==CHAT_SYNC)?modalReturn:NULL;
    }
    if(b && gtk_widget_is_sensitive(b))g_signal_emit_by_name(b,"clicked");
    else {command=0;abuRelease();abuReleaseDocument();}
    return G_SOURCE_REMOVE;
}
static void post(int c){
    if(command==DOCUMENT_FILE || (command && command!=RESIZE && c==RESIZE))return;
    command=c;
    if(!idle)idle=g_idle_add(sendEvent,NULL);
}
static guint chatTimer;
extern int abuChatDue(void);
static gboolean chatTick(gpointer unused){
    if(root && !command && abuChatDue())post(CHAT_SYNC);
    return G_SOURCE_CONTINUE;
}
void abuChatWatch(int enabled){
    if(enabled && !chatTimer)chatTimer=g_timeout_add(300,chatTick,NULL);
    if(!enabled && chatTimer){g_source_remove(chatTimer);chatTimer=0;}
}
static void focusChanged(GtkWindow *win,GParamSpec *unused,gpointer context){
    if(gtk_window_is_active(win) && !command)post(FOCUSED);
}
static void tap(GtkGestureClick *gesture,int count,double x,double y,gpointer unused){
    if(!screenEnabled || !root || count!=1 || command)return;
    GtkWidget *w=gtk_widget_pick(root,x,y,GTK_PICK_DEFAULT);
    if(!w || !GTK_IS_PICTURE(w))return;
    int a=gtk_widget_get_width(w),b=gtk_widget_get_height(w);
    if(a<200 || b<350 || abs(a*16-b*9)>20)return;
    graphene_point_t point={(float)x,(float)y},local;
    if(!gtk_widget_compute_point(root,w,&point,&local))return;
    tapX=(int)(720*local.x/a);tapY=(int)(1280*local.y/b);post(TAP);
}
static void layout(GdkSurface *s,int w,int h,gpointer unused){
    if(width==w && height==h)return;
    width=w;height=h;post(RESIZE);
}
static void preedit(GtkWidget *v,const char *text,gpointer unused){
    g_object_set_data(G_OBJECT(v),"abu-composing",GINT_TO_POINTER(text && *text));
}
static void clipboardImage(GObject *obj,GAsyncResult *result,gpointer token){
    GdkTexture *tex=gdk_clipboard_read_texture_finish(GDK_CLIPBOARD(obj),result,NULL);
    if(GPOINTER_TO_UINT(token)==generation && composer){
        int c=BAD_FILE;
        if(tex){
            int w=gdk_texture_get_width(tex),h=gdk_texture_get_height(tex);
            if(w>0 && h>0 && w<=4096 && h<=4096 && w*h<=4000000){
                GBytes *b=gdk_texture_save_to_png_bytes(tex);
                if(b){c=take(g_bytes_get_data(b,NULL),g_bytes_get_size(b),1);g_bytes_unref(b);}
            }
        }
        post(c);
    }
    if(tex)g_object_unref(tex);
}
static gboolean key(GtkEventControllerKey *ctl,guint k,guint code,GdkModifierType state,gpointer unused){
    /* An in-window Wayland sheet owns Escape, traversal and dismissal. */
    if(!root || g_object_get_data(G_OBJECT(root),"leaf-active-modal") ||
       (state & (GDK_ALT_MASK|GDK_SUPER_MASK)))return FALSE;
    GtkWidget *focus=gtk_window_get_focus(GTK_WINDOW(root));
    if(focus && g_object_get_data(G_OBJECT(focus),"abu-composing"))return FALSE;
    gboolean writing=composer && GTK_IS_TEXT_VIEW(focus) && gtk_text_view_get_editable(GTK_TEXT_VIEW(focus));
    if(state & GDK_CONTROL_MASK){
        switch(gdk_keyval_to_lower(k)){
        case GDK_KEY_n:post((state&GDK_SHIFT_MASK)?NEW_WINDOW:NEW_CHAT);return TRUE;
        case GDK_KEY_comma:post(SETTINGS);return TRUE;
        case GDK_KEY_k:post(FIND_CHAT);return TRUE;
        case GDK_KEY_f:post(FIND_TEXT);return TRUE;
        case GDK_KEY_v:if(writing){
            GdkClipboard *cb=gtk_widget_get_clipboard(root);
            GdkContentFormats *f=gdk_clipboard_get_formats(cb);
            if(gdk_content_formats_contain_gtype(f,GDK_TYPE_TEXTURE) ||
               gdk_content_formats_contain_mime_type(f,"image/png") ||
               gdk_content_formats_contain_mime_type(f,"image/jpeg")){
                gdk_clipboard_read_texture_async(cb,NULL,clipboardImage,GUINT_TO_POINTER(generation));return TRUE;
            }
        }
        }
    }else if(k==GDK_KEY_Escape){post(writing?EDIT_ESCAPE:BACK);return TRUE;}
    else if(writing && !(state&GDK_SHIFT_MASK) && (k==GDK_KEY_Return || k==GDK_KEY_KP_Enter)){
        post(SUBMIT);return TRUE;
    }
    return FALSE;
}
static void file(GFile *f){
    char *path=f && g_file_is_native(f)?g_file_get_path(f):NULL;
    post(take(path,path?strlen(path):0,0));g_free(path);
}
static gboolean drop(GtkDropTarget *t,const GValue *v,double x,double y,gpointer unused){
    if(!composer)return FALSE;
    GSList *files=gdk_file_list_get_files(g_value_get_boxed(v));
    if(!files || files->next){post(BAD_FILE);return TRUE;}
    file(files->data);return TRUE;
}
static void response(GtkNativeDialog *d,int answer,gpointer serial){
    if(answer==GTK_RESPONSE_ACCEPT && GPOINTER_TO_UINT(serial)==generation){
        GFile *f=gtk_file_chooser_get_file(GTK_FILE_CHOOSER(d));file(f);if(f)g_object_unref(f);
    }
    g_object_unref(d);
}
void abuChoose(void){
    if(!root)return;
    GtkFileChooserNative *d=gtk_file_chooser_native_new("选择一份本地材料",GTK_WINDOW(root),
        GTK_FILE_CHOOSER_ACTION_OPEN,"预览","取消");
    GFile *folder=g_file_new_for_path(g_get_home_dir());
    gtk_file_chooser_set_current_folder(GTK_FILE_CHOOSER(d),folder,NULL);
    g_object_unref(folder);
    gtk_native_dialog_set_modal(GTK_NATIVE_DIALOG(d),TRUE);
    g_signal_connect(d,"response",G_CALLBACK(response),GUINT_TO_POINTER(generation));
    gtk_native_dialog_show(GTK_NATIVE_DIALOG(d));
}
static void documentResponse(GtkNativeDialog *dialog,int answer,gpointer unused){
    uint64_t *serial=g_object_get_data(G_OBJECT(dialog),"abu-document-serial");
    GFile *f=answer==GTK_RESPONSE_ACCEPT?gtk_file_chooser_get_file(GTK_FILE_CHOOSER(dialog)):NULL;
    char *path=f && g_file_is_native(f)?g_file_get_path(f):NULL;
    documentChoice(*serial,path?path:(answer==GTK_RESPONSE_ACCEPT?" ":""));
    if(f)g_object_unref(f);
    g_free(path);
    g_object_unref(dialog);
    post(DOCUMENT_FILE);
}
int abuChooseDocument(uint64_t serial){
    if(!root)return 0;
    GtkFileChooserNative *d=gtk_file_chooser_native_new("选择要导入的本地文档",GTK_WINDOW(root),
        GTK_FILE_CHOOSER_ACTION_OPEN,"核对文件","取消");
    uint64_t *saved=g_new(uint64_t,1);
    *saved=serial;
    g_object_set_data_full(G_OBJECT(d),"abu-document-serial",saved,g_free);
    gtk_native_dialog_set_modal(GTK_NATIVE_DIALOG(d),TRUE);
    g_signal_connect(d,"response",G_CALLBACK(documentResponse),NULL);
    gtk_native_dialog_show(GTK_NATIVE_DIALOG(d));
    return 1;
}
int abuCopy(const char *s){
    if(!root)return 0;
    gdk_clipboard_set_text(gtk_widget_get_clipboard(root),s);return 1;
}
int abuOpen(const char *url){return g_app_info_launch_default_for_uri(url,NULL,NULL);}
static int dark;
void abuAppearance(int night){
    dark=night;
    if(!root)return;
    if(night)gtk_widget_add_css_class(root,"night");
    else gtk_widget_remove_css_class(root,"night");
}

/* Leaf's document is a scrolled window: its intrinsic height is not
   the text height. Measure the visible styles with the same Pango context,
   wrap policy and logical spacing before laying out the message. */
enum { paragraphGap=5, wrapGap=3 };
static int styled;
int abuTextHeight(const char *text,int available,const int *spans,int count){
    if(!root)return 0;
    PangoLayout *layout=gtk_widget_create_pango_layout(root,text);
    PangoAttrList *attrs=pango_attr_list_new();
    if(styled){
        /* Match the TextView itself, not the paint-only text CSS node. */
        PangoFontDescription *font=pango_font_description_copy(
            pango_context_get_font_description(gtk_widget_get_pango_context(root)));
        pango_font_description_set_absolute_size(font,14*PANGO_SCALE);
        pango_layout_set_font_description(layout,font);
        pango_font_description_free(font);
    }
    for(int i=0;i<count;i++,spans+=3){
        PangoAttribute *a;
        switch(spans[2]){
        case 0:a=pango_attr_weight_new(PANGO_WEIGHT_BOLD);break;
        case 1:case 4:a=pango_attr_style_new(PANGO_STYLE_ITALIC);break;
        case 2:a=pango_attr_family_new("monospace");break;
        case 3:
            a=pango_attr_weight_new(PANGO_WEIGHT_BOLD);
            a->start_index=spans[0];a->end_index=spans[1];
            pango_attr_list_insert(attrs,a);
            a=pango_attr_scale_new(1.18);break;
        default:continue;
        }
        a->start_index=spans[0];a->end_index=spans[1];
        pango_attr_list_insert(attrs,a);
    }
    pango_layout_set_attributes(layout,attrs);
    pango_attr_list_unref(attrs);
    pango_layout_set_wrap(layout,PANGO_WRAP_WORD_CHAR);
    pango_layout_set_width(layout,available*PANGO_SCALE);
    int h;
    pango_layout_get_pixel_size(layout,NULL,&h);
    int lines=pango_layout_get_line_count(layout);
    int paragraphs=1;
    for(const char *p=text;*p;p++)if(*p=='\n')paragraphs++;
    g_object_unref(layout);
    return h+paragraphs*paragraphGap+(lines-paragraphs)*wrapGap;
}

static void palette(GtkWidget *w){
    GtkSettings *settings=gtk_widget_get_settings(w);
    char *theme=NULL;
    g_object_get(settings,"gtk-theme-name",&theme,NULL);
    int contrast=theme && strstr(theme,"HighContrast");
    g_free(theme);
    if(contrast)return;
    styled=1;
    GtkCssProvider *skin=gtk_css_provider_new();
    gtk_css_provider_load_from_data(skin,
      "window.abu{background:#f5f2ec;color:#292622;}"
      ".abu .leaf-panel{background:#f0ede7;}"
      ".abu .leaf-surface{background:#fbfaf7;}"
      ".abu label,.abu entry,.abu textview,.abu textview text,.abu button{color:#292622;font-size:14px;}"
      ".abu label.title-3{font-size:15px;font-weight:600;}"
      ".abu .dim-label,.abu entry placeholder{font-size:12px;color:#77716b;}"
      ".abu button{border-radius:8px;background-image:none;border:1px solid #ddd8cf;box-shadow:none;background:#fbfaf7;color:#5d5751;}"
      ".abu button label{font-size:13px;color:inherit;}"
      ".abu button.flat{border-color:transparent;background:transparent;}"
      ".abu button.leaf-secondary,.abu .leaf-selected{background:#ece8f2;border-radius:10px;color:#5a3fb1;}"
      ".abu .leaf-selected button.flat{color:#5a3fb1;font-weight:600;}"
      ".abu .leaf-surface label:not(.dim-label),.abu .leaf-surface textview text{font-size:15px;}"
      ".abu .leaf-surface button.flat label{font-size:12px;}"
      ".abu .leaf-surface button.flat{color:#636274;}"
      ".abu button:hover:not(:disabled){background:#eee9e3;border-color:transparent;color:#5a3fb1;}"
      ".abu button:disabled{background:transparent;border-color:transparent;color:#888296;opacity:1;}"
      ".abu button.suggested-action:disabled{background:#eeebf8;color:#746790;}"
      ".abu button.suggested-action:not(:disabled){background:#654acb;border-color:#654acb;color:white;}"
      ".abu button.suggested-action:hover:not(:disabled){background:#5b41c4;}"
      ".abu button.destructive-action:not(:disabled){background:#ce394e;border-color:#ce394e;color:white;}"
      ".abu .leaf-bubble{background:#eeeae4;border-radius:14px;border:0;box-shadow:none;}"
      ".abu .leaf-surface .leaf-panel{border-radius:14px;background:#fbfaf7;box-shadow:inset 0 0 0 1px #ddd8cf,0 2px 6px alpha(#5d5144,.05);}"
      ".abu .leaf-surface .leaf-panel:focus-within{box-shadow:inset 0 0 0 1px #654acb,0 0 0 3px alpha(#654acb,.13);}"
      ".abu entry{background:#fbfaf7;border:1px solid #ddd8cf;border-radius:8px;}"
      ".abu entry:focus-within,.abu button:focus-visible{outline:2px solid #826ce6;outline-offset:-2px;}"
      ".abu .leaf-avatar{background:transparent;}"
      ".abu textview,.abu textview text{background:transparent;border:0;}"
      ".abu .leaf-panel textview{border-top:1px solid #e7e1d8;padding-top:5px;}"
      ".abu .leaf-panel textview:focus-within{outline:none;}"
      ".abu separator{background:#e2ddd5;}"
      "window.abu.night{background:#1b1918;color:#f3eee8;}"
      ".abu.night .leaf-panel{background:#211f1e;}"
      ".abu.night .leaf-surface{background:#252321;}"
      ".abu.night label,.abu.night entry,.abu.night textview,.abu.night textview text{color:#f3eee8;}"
      ".abu tooltip label,.abu.night tooltip label{color:inherit;}"
      ".abu.night .dim-label,.abu.night entry placeholder{color:#b7ada4;}"
      ".abu.night entry,.abu.night button{background:#2b2927;border-color:#48423d;color:#e0d8d0;}"
      ".abu.night button.flat{background:transparent;border-color:transparent;}"
      ".abu.night button label{color:inherit;}"
      ".abu.night button.leaf-secondary,.abu.night .leaf-selected{background:#322d3f;color:#d1c3fa;}"
      ".abu.night .leaf-selected button.flat{color:#d1c3fa;}"
      ".abu.night .leaf-surface button.flat{color:#b9afa7;}"
      ".abu.night button:hover:not(:disabled){background:#3a3531;color:#f7f1eb;}"
      ".abu.night button:disabled{color:#938ca8;}"
      ".abu.night button.suggested-action:disabled{background:#39364b;color:#b7b5c6;}"
      ".abu.night button.suggested-action:not(:disabled){background:#7155d5;color:white;}"
      ".abu.night .leaf-bubble{background:#35312e;}"
      ".abu.night .leaf-surface .leaf-panel{background:#2b2927;box-shadow:inset 0 0 0 1px #48423d;}"
      ".abu.night .leaf-surface .leaf-panel:focus-within{box-shadow:inset 0 0 0 1px #907cf0,0 0 0 3px alpha(#826ce6,.26);}"
      ".abu.night separator{background:#3b3734;}"
      ".abu.night .leaf-panel textview{border-top-color:#48423d;}"
      ".abu .leaf-scrim{background:rgba(25,24,34,.10);}"
      ".abu.night .leaf-scrim{background:rgba(0,0,0,.38);}"
      "window.abu.leaf-modal-window{background:#fff;}"
      "window.abu.night.leaf-modal-window{background:#202024;}"
      ".abu .abu-contact{border-radius:11px;}"
      ".abu .abu-contact:hover{background:#eee9e3;}"
      ".abu.night .abu-contact:hover{background:#342f2c;}"
      ".abu .abu-contact.leaf-selected{background:#ece8f1;box-shadow:none;}"
      ".abu.night .abu-contact.leaf-selected{background:#322e39;box-shadow:none;}"
      ".abu .abu-contact button.flat{padding:0;border:0;background:transparent;color:#332e2a;}"
      ".abu.night .abu-contact button.flat{color:#f1e9e2;}"
      ".abu .abu-contact button.flat label{font-size:14px;font-weight:500;}"
      ".abu .abu-contact.leaf-selected button.flat{color:#5139ac;}"
      ".abu.night .abu-contact.leaf-selected button.flat{color:#d2c8ff;}"
      ".abu .abu-contact.leaf-selected button.flat label{font-weight:600;}"
      ".abu .leaf-surface .leaf-panel button.suggested-action{border-radius:50%;}"
      ".abu .leaf-surface .leaf-panel button.flat label{font-size:13px;}"
      ".abu .abu-contact .dim-label{color:#7b746e;}"
      ".abu.night .abu-contact .dim-label{color:#b8aca4;}",-1);
    gtk_style_context_add_provider_for_display(gtk_widget_get_display(w),GTK_STYLE_PROVIDER(skin),
        GTK_STYLE_PROVIDER_PRIORITY_APPLICATION+1);
    g_object_unref(skin);
}
/* Keep one tab stop and make the full row activate its title button. */
static void selectContact(GtkGestureClick *g,int n,double x,double y,GtkWidget *button){
    GtkWidget *row=gtk_event_controller_get_widget(GTK_EVENT_CONTROLLER(g));
    GtkWidget *hit=gtk_widget_pick(row,x,y,GTK_PICK_DEFAULT);
    if(n==1 && hit && hit!=button && !gtk_widget_is_ancestor(hit,button) &&
       gtk_widget_is_ancestor(button,row) && gtk_widget_is_sensitive(button))
        g_signal_emit_by_name(button,"clicked");
}
/* Match roleRow only after Leaf has attached both pairs of siblings.
   The heading has the leading text button and clock; the row below it is
   a single dim preview label. Never forward clicks from unrelated actions. */
static GtkWidget *contactContainer(GtkWidget *part){
    GtkWidget *cells=gtk_widget_get_parent(part);
    if(!GTK_IS_FIXED(cells))return NULL;
    GtkWidget *first=gtk_widget_get_first_child(cells),*last=gtk_widget_get_last_child(cells);
    if(first==last || gtk_widget_get_next_sibling(first)!=last)return NULL;
    GtkWidget *other=first==part?last:first,*container=gtk_widget_get_parent(cells);
    if(!GTK_IS_LABEL(other) || !gtk_widget_has_css_class(other,"dim-label"))return NULL;
    return GTK_IS_OVERLAY(container)?container:NULL;
}
static gboolean contactReady(gpointer data){
    GtkWidget *button=data;
    if(!gtk_widget_get_mapped(button))return G_SOURCE_REMOVE;
    GtkWidget *heading=contactContainer(button);
    GtkWidget *row=heading?contactContainer(heading):NULL;
    if(!row || gtk_widget_has_css_class(row,"abu-contact"))return G_SOURCE_REMOVE;
    gtk_widget_add_css_class(row,"abu-contact");
    GtkGesture *g=gtk_gesture_click_new();
    gtk_gesture_single_set_button(GTK_GESTURE_SINGLE(g),GDK_BUTTON_PRIMARY);
    g_signal_connect_object(g,"released",G_CALLBACK(selectContact),button,0);
    gtk_widget_add_controller(row,GTK_EVENT_CONTROLLER(g));
    return G_SOURCE_REMOVE;
}
/* Leaf reuses a button and only rewrites its hidden label, so the tooltip text
   has to follow the label instead of being copied once when the button maps.
   Bind once per button: the handler is dropped with the button, the label is
   never kept as a raw pointer, and a label that becomes visible loses the
   tooltip so plain text never grows one. */
static void followLabel(GtkLabel *label,GParamSpec *spec,GtkWidget *button){
    (void)spec;
    gtk_widget_set_tooltip_text(button,gtk_widget_get_visible(GTK_WIDGET(label))?NULL:
        gtk_label_get_text(label));
}
static void bindTooltip(GtkWidget *button,GtkWidget *label){
    if(g_object_get_data(G_OBJECT(button),"abu-tip-bound"))return;
    g_object_set_data(G_OBJECT(button),"abu-tip-bound",GINT_TO_POINTER(1));
    followLabel(GTK_LABEL(label),NULL,button);
    g_signal_connect_object(label,"notify::label",G_CALLBACK(followLabel),button,0);
    g_signal_connect_object(label,"notify::visible",G_CALLBACK(followLabel),button,0);
}
/* Leaf builds a composite button as a box whose first child is the icon
   drawing area and whose last child is the label. A resize can turn the same
   button between a text chip and an icon-only button, so those bind while the
   label is still visible and keep following its visibility. Other buttons
   keep the previous hidden-label-only behaviour. */
static int leafButton(GtkWidget *button,GtkWidget *box,GtkWidget *label){
    (void)button;
    return box && label && gtk_widget_get_first_child(box)!=label &&
        GTK_IS_DRAWING_AREA(gtk_widget_get_first_child(box));
}
void abuMap(GtkWidget *w){
    if(root && GTK_IS_WINDOW(w) && gtk_window_get_transient_for(GTK_WINDOW(w))==GTK_WINDOW(root)
       && gtk_widget_has_css_class(w,"leaf-modal-window")){
        gtk_widget_add_css_class(w,"abu");
        if(dark)gtk_widget_add_css_class(w,"night");
    }
    if(root && GTK_IS_TEXT_VIEW(w) && !gtk_text_view_get_editable(GTK_TEXT_VIEW(w)) &&
       gtk_widget_is_ancestor(w,root)){
        gtk_text_view_set_pixels_below_lines(GTK_TEXT_VIEW(w),paragraphGap);
        gtk_text_view_set_pixels_inside_wrap(GTK_TEXT_VIEW(w),wrapGap);
    }
    if(GTK_IS_BUTTON(w)){
        GtkWidget *box=gtk_button_get_child(GTK_BUTTON(w));
        GtkWidget *label=box?gtk_widget_get_last_child(box):NULL;
        if(GTK_IS_LABEL(label) && gtk_widget_get_visible(gtk_widget_get_first_child(box)) &&
           !strcmp(gtk_label_get_text(GTK_LABEL(label)),"返回聊天")){
            for(GtkWidget *parent=w;parent;parent=gtk_widget_get_parent(parent))
                if(gtk_widget_has_css_class(parent,"leaf-modal-window")){
                    g_set_weak_pointer(&modalReturn,w);
                    break;
                }
        }
        if(leafButton(w,box,label) && gtk_widget_get_halign(box)==GTK_ALIGN_START &&
           !gtk_widget_get_visible(gtk_widget_get_first_child(box)) && gtk_widget_has_css_class(w,"flat"))
            g_idle_add_full(G_PRIORITY_DEFAULT_IDLE,contactReady,g_object_ref(w),g_object_unref);
        if(GTK_IS_LABEL(label) && (leafButton(w,box,label)||!gtk_widget_get_visible(label)))
            bindTooltip(w,label);
    }
    if((GTK_IS_TEXT_VIEW(w)||GTK_IS_TEXT(w)) && !g_object_get_data(G_OBJECT(w),"abu-ime")){
        g_object_set_data(G_OBJECT(w),"abu-ime",GINT_TO_POINTER(1));
        g_signal_connect(w,"preedit-changed",G_CALLBACK(preedit),NULL);
    }
    if(root || !GTK_IS_WINDOW(w))return;
    const char *title=gtk_window_get_title(GTK_WINDOW(w));
    if(!title || !strstr(title,"Abu"))return;
    root=w;g_object_add_weak_pointer(G_OBJECT(w),(gpointer*)&root);
    gtk_widget_add_css_class(w,"abu");
    if(!g_strcmp0(g_get_prgname(),"abu-desktop"))gtk_window_set_icon_name(GTK_WINDOW(w),"abu-desktop");
    g_object_set(gtk_widget_get_settings(w),"gtk-recent-files-enabled",FALSE,NULL);
    palette(w);
    abuAppearance(dark);
    g_signal_connect(root,"notify::is-active",G_CALLBACK(focusChanged),NULL);
    GtkGesture *press=gtk_gesture_click_new();
    gtk_gesture_single_set_button(GTK_GESTURE_SINGLE(press),1);
    gtk_event_controller_set_propagation_phase(GTK_EVENT_CONTROLLER(press),GTK_PHASE_CAPTURE);
    g_signal_connect(press,"pressed",G_CALLBACK(tap),NULL);
    gtk_widget_add_controller(root,GTK_EVENT_CONTROLLER(press));
    GtkEventController *ctl=gtk_event_controller_key_new();
    gtk_event_controller_set_propagation_phase(ctl,GTK_PHASE_CAPTURE);
    g_signal_connect(ctl,"key-pressed",G_CALLBACK(key),NULL);
    gtk_widget_add_controller(root,ctl);
    GtkDropTarget *target=gtk_drop_target_new(GDK_TYPE_FILE_LIST,GDK_ACTION_COPY);
    g_signal_connect(target,"drop",G_CALLBACK(drop),NULL);
    gtk_widget_add_controller(root,GTK_EVENT_CONTROLLER(target));
    GdkSurface *s=gtk_native_get_surface(GTK_NATIVE(root));
    if(s)g_signal_connect(s,"layout",G_CALLBACK(layout),NULL);
}
#else
#define COBJMACROS
#define _WIN32_WINNT 0x0A00
#include <windows.h>
#include <commctrl.h>
#include <imm.h>
#include <commdlg.h>
#include <shellapi.h>
#include <objidl.h>
#include <richedit.h>
static HWND root, ime, pendingFind;
/* Measure the same 10 pt Segoe UI that Leaf installs in its plain RichEdit.
   Width/height passed across the UI boundary are logical, not device pixels. */
int abuPlainTextHeight(const wchar_t *text,int width,int points){
    if(!root || width<=0)return 0;
    UINT dpi=GetDpiForWindow(root);
    if(!dpi)return 0;
    HDC dc=GetDC(root);
    if(!dc)return 0;
    HFONT font=CreateFontW(-MulDiv(points,dpi,72),0,0,0,FW_NORMAL,FALSE,FALSE,FALSE,
        DEFAULT_CHARSET,OUT_DEFAULT_PRECIS,CLIP_DEFAULT_PRECIS,DEFAULT_QUALITY,DEFAULT_PITCH,L"Segoe UI");
    HGDIOBJ previous=font?SelectObject(dc,font):NULL;
    int available=MulDiv(width,dpi,96);
    RECT rect={0,0,available,0};
    int h=previous && previous!=HGDI_ERROR ? DrawTextW(dc,(wchar_t *)text,-1,&rect,
        DT_CALCRECT|DT_WORDBREAK|DT_EDITCONTROL|DT_NOPREFIX|DT_EXPANDTABS) : 0;
    /* DrawText can grow its rectangle for an unbreakable word. Use the
       conservative wrap estimate in that case instead of undermeasuring. */
    if(rect.right>available)h=0;
    if(previous && previous!=HGDI_ERROR)SelectObject(dc,previous);
    if(font)DeleteObject(font);
    ReleaseDC(root,dc);
    return h>0 ? MulDiv(h,96,dpi)+1 : 0;
}
int abuChatForeground(void){
    HWND active=GetForegroundWindow();
    return root && active && !IsIconic(root) && IsWindowVisible(root) &&
        (active==root || GetWindow(active,GW_OWNER)==root);
}
/* Leaf's named timeline has exactly one full-height content HWND. Its
   bottom follows the actual scroll offset even when a short page removes
   WS_VSCROLL and GetScrollInfo only returns stale values. */
static BOOL CALLBACK chatScroll(HWND view,LPARAM result){
    wchar_t cls[32],label[16];
    if(!(GetWindowLongPtrW(view,GWL_STYLE)&WS_TABSTOP) ||
       !GetClassNameW(view,cls,32) || _wcsicmp(cls,L"Static") ||
       !GetWindowTextW(view,label,16) || wcscmp(label,L"\u804a\u5929\u8bb0\u5f55"))return TRUE;
    HWND body=GetWindow(view,GW_CHILD);
    RECT viewport,content;
    if(!body || GetWindow(body,GW_HWNDNEXT) || !GetWindow(body,GW_CHILD) ||
       !IsWindowVisible(body) || !IsWindowEnabled(view) ||
       !GetClientRect(view,&viewport) || !GetWindowRect(body,&content) ||
       viewport.right<=0 || viewport.bottom<=0 || content.right<=content.left ||
       content.bottom<=content.top)return FALSE;
    POINT edge={0,viewport.bottom};
    if(!ClientToScreen(view,&edge))return FALSE;
    /* The body is at least one viewport high; allow DIP rounding only. */
    *(int*)result=content.top<=edge.y-viewport.bottom+1 &&
        content.bottom>=edge.y-1 && content.bottom<=edge.y+1;
    return FALSE;
}
int abuChatTail(void){
    int seen=0;
    if(abuChatForeground() && GetForegroundWindow()==root && IsWindowEnabled(root))
        EnumChildWindows(root,chatScroll,(LPARAM)&seen);
    return seen;
}
#define ABU_FIND_FOCUS (WM_APP+452)
static int dark;
void abuAppearance(int night){dark=night;}
static COLORREF paper;
void abuPaper(uint32_t rgb){paper=RGB(rgb>>16,rgb>>8,rgb);}

static BOOL contrast(void){
    HIGHCONTRASTW hc={sizeof(hc)};
    return !SystemParametersInfoW(SPI_GETHIGHCONTRAST,sizeof(hc),&hc,0) ||
           (hc.dwFlags&HCF_HIGHCONTRASTON);
}

/* Msftedit adds WS_EX_CLIENTEDGE to Leaf's WS_BORDER. Change only the
   non-client frame, and only on preparation, focus or contrast changes. */
static void readingFrame(HWND w,BOOL focused){
    LONG style=GetWindowLongW(w,GWL_STYLE),ex=GetWindowLongW(w,GWL_EXSTYLE);
    BOOL system=contrast();
    LONG next=(system||focused)?style|WS_BORDER:style&~WS_BORDER;
    LONG edge=system?ex|WS_EX_CLIENTEDGE:ex&~WS_EX_CLIENTEDGE;
    if(next==style && edge==ex)return;
    if(next!=style)SetWindowLongW(w,GWL_STYLE,next);
    /* Msftedit can add WS_EX_CLIENTEDGE synchronously on WS_BORDER. */
    if(edge!=GetWindowLongW(w,GWL_EXSTYLE))SetWindowLongW(w,GWL_EXSTYLE,edge);
    SetWindowPos(w,NULL,0,0,0,0,SWP_FRAMECHANGED|SWP_NOACTIVATE|SWP_NOZORDER|SWP_NOMOVE|SWP_NOSIZE);
}

static LRESULT CALLBACK readingProc(HWND w,UINT msg,WPARAM wp,LPARAM lp,UINT_PTR id,DWORD_PTR data){
    if(msg==WM_NCDESTROY)RemoveWindowSubclass(w,readingProc,id);
    if(msg==WM_SETFOCUS || msg==WM_KILLFOCUS)readingFrame(w,msg==WM_SETFOCUS);
    if(msg==EM_SETBKGNDCOLOR && !wp){
        readingFrame(w,GetFocus()==w);
        if(!contrast())lp=paper;
    }
    /* Leaf applies its base face to the whole selection first, followed
       by heading/code/link spans. Never rewrite the caller's buffer. */
    if(msg==EM_SETCHARFORMAT && wp==SCF_SELECTION && lp && !InSendMessageEx(NULL)){
        const CHARFORMAT2W *f=(const CHARFORMAT2W*)lp;
        if(f->cbSize==sizeof(*f) && (f->dwMask&CFM_SIZE) && f->yHeight==200 && !contrast()){
            CHARFORMAT2W body=*f;
            body.yHeight=225; /* 15 DIP in twips */
            return DefSubclassProc(w,msg,wp,(LPARAM)&body);
        }
    }
    return DefSubclassProc(w,msg,wp,lp);
}


/* The pinned Leaf neutral family has no accent override. Keep the real
   BUTTON and its keyboard/accessibility semantics. Only paint Login/Send,
   leaving disabled, high contrast, and every other state to Leaf. */
static int primaryKind(HWND button){
    wchar_t label[16],cls[16];
    if(!GetClassNameW(button,cls,16) || _wcsicmp(cls,L"Button") ||
       !GetWindowTextW(button,label,16))return 0;
    if(!wcscmp(label,L"\u767b\u5f55"))return 1;
    if(!wcscmp(label,L"\u53d1\u9001"))return 2;
    return 0;
}
static LRESULT CALLBACK primaryDraw(HWND w,UINT msg,WPARAM wp,LPARAM lp,UINT_PTR id,DWORD_PTR child){
    if(msg==WM_NCDESTROY)RemoveWindowSubclass(w,primaryDraw,id);
    if(msg!=WM_NOTIFY || !lp)return DefSubclassProc(w,msg,wp,lp);
    NMCUSTOMDRAW *d=(NMCUSTOMDRAW*)lp;
    HWND b=d->hdr.hwndFrom;
    if(d->hdr.code!=NM_CUSTOMDRAW || b!=(HWND)child || d->dwDrawStage!=CDDS_PREPAINT ||
       !IsWindowEnabled(b))return DefSubclassProc(w,msg,wp,lp);
    int kind=primaryKind(b);
    RECT r;
    if(!kind || !GetClientRect(b,&r) || (kind==2 && r.right!=r.bottom) ||
       contrast())return DefSubclassProc(w,msg,wp,lp);
    /* Let Leaf paint the surround and its keyboard focus adornment. */
    LRESULT result=DefSubclassProc(w,msg,wp,lp);
    if(!(result&CDRF_SKIPDEFAULT))return result;
    HDC dc=d->hdc;
    int saved=SaveDC(dc);
    if(!saved)return result;
    int u=MulDiv(8,GetDpiForWindow(b),96);
    COLORREF accent=d->uItemState&CDIS_SELECTED?RGB(78,54,176):
        d->uItemState&CDIS_HOT?RGB(91,65,196):dark?RGB(113,85,213):RGB(106,80,212);
    HPEN arrow=kind==2?CreatePen(PS_SOLID,u<4?1:u/4,RGB(255,255,255)):NULL;
    if(kind==2 && !arrow){RestoreDC(dc,saved);return result;}
    SelectObject(dc,GetStockObject(DC_BRUSH));SetDCBrushColor(dc,accent);
    SelectObject(dc,GetStockObject(NULL_PEN));
    /* Cover Leaf's 6 DIP rounded face, including its dark border. */
    RoundRect(dc,0,0,r.right+1,r.bottom+1,u+2,u+2);
    if(kind==1){
        SelectObject(dc,(HFONT)SendMessageW(b,WM_GETFONT,0,0));
        SetBkMode(dc,TRANSPARENT);SetTextColor(dc,RGB(255,255,255));
        DrawTextW(dc,L"\u767b\u5f55",-1,&r,DT_CENTER|DT_VCENTER|DT_SINGLELINE);
    }else{
        int x=r.right/2,y=r.bottom/2;
        SelectObject(dc,arrow);
        MoveToEx(dc,x,y+3*u/4,NULL);LineTo(dc,x,y-3*u/4);
        MoveToEx(dc,x-3*u/4,y,NULL);LineTo(dc,x,y-3*u/4);LineTo(dc,x+3*u/4,y);
    }
    RestoreDC(dc,saved);
    if(arrow)DeleteObject(arrow);
    return result;
}
static HHOOK keys;

static BOOL CALLBACK locate(HWND w,LPARAM ctx){
    wchar_t name[32],cls[32];
    if(GetClassNameW(w,cls,32) && !_wcsicmp(cls,L"Button") &&
       GetWindowTextW(w,name,32) && !wcscmp(name,L"Abu \u00b7 \u83dc\u5355") && (GetWindowLongPtrW(w,GWL_STYLE)&WS_VISIBLE)){
        *(HWND*)ctx=w;return FALSE;
    }
    return TRUE;
}
static int post(int c){
    if(!root)return 0;
    HWND button=NULL;
    EnumChildWindows(root,locate,(LPARAM)&button);
    if(!button || !IsWindowEnabled(button))return 0;
    if(command==DOCUMENT_FILE || (command && command!=RESIZE && c==RESIZE))return 1;
    if(!command && !PostMessageW(GetParent(button),WM_COMMAND,
        MAKEWPARAM(GetDlgCtrlID(button),BN_CLICKED),(LPARAM)button))return 0;
    command=c;return 1;
}
static wchar_t *wide(const char *s){
    int n=MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,s,-1,NULL,0);
    if(!n)return NULL;
    wchar_t *p=calloc(n,sizeof(wchar_t));
    if(p)MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,s,-1,p,n);
    return p;
}
static void file(const wchar_t *p){
    if(!p || p[0]==L'\\' || p[1]!=L':' || GetDriveTypeW((wchar_t[]){p[0],L':',L'\\',0})!=DRIVE_FIXED){
        post(BAD_FILE);return;
    }
    char bytes[32768];int n=WideCharToMultiByte(CP_UTF8,WC_ERR_INVALID_CHARS,p,-1,bytes,sizeof bytes,NULL,NULL);
    post(n>1?take(bytes,n-1,0):BAD_FILE);
}
void abuChoose(void){
    wchar_t name[8192]={0};OPENFILENAMEW of={0};
    of.lStructSize=sizeof of;of.hwndOwner=root;of.lpstrFile=name;of.nMaxFile=8192;
    of.lpstrFilter=L"Abu\0*.txt;*.md;*.csv;*.json;*.log;*.jpg;*.jpeg;*.png;*.pdf\0\0";
    of.Flags=OFN_FILEMUSTEXIST|OFN_PATHMUSTEXIST|OFN_NOCHANGEDIR|OFN_EXPLORER|OFN_DONTADDTORECENT;
    if(GetOpenFileNameW(&of))file(name);
}
int abuChooseDocument(uint64_t serial){
    if(!root)return 0;
    wchar_t name[8192]={0};OPENFILENAMEW of={0};
    of.lStructSize=sizeof of;of.hwndOwner=root;of.lpstrFile=name;of.nMaxFile=8192;
    of.lpstrFilter=L"Abu documents\0*.txt;*.md;*.markdown;*.csv;*.docx;*.pdf\0\0";
    of.Flags=OFN_FILEMUSTEXIST|OFN_PATHMUSTEXIST|OFN_NOCHANGEDIR|OFN_EXPLORER|OFN_DONTADDTORECENT|OFN_NODEREFERENCELINKS;
    char bytes[32768];
    const char *path=NULL;
    if(GetOpenFileNameW(&of)){
        int n=WideCharToMultiByte(CP_UTF8,WC_ERR_INVALID_CHARS,name,-1,bytes,sizeof bytes,NULL,NULL);
        path=n>1?bytes:" ";
    }else if(CommDlgExtendedError())path=" ";
    documentChoice(serial,path);
    if(post(DOCUMENT_FILE))return 1;
    abuReleaseDocument();
    return 0;
}
int abuCopy(const char *s){
    wchar_t *p=wide(s);int ok=0;
    if(p && OpenClipboard(root)){
        size_t len=(wcslen(p)+1)*sizeof(*p);
        HGLOBAL data=GlobalAlloc(GMEM_MOVEABLE,len);
        void *dst=data?GlobalLock(data):NULL;
        if(dst){
            memcpy(dst,p,len);GlobalUnlock(data);
            ok=EmptyClipboard() && SetClipboardData(CF_UNICODETEXT,data)!=NULL;
        }
        if(data && !ok)GlobalFree(data);
        CloseClipboard();
    }
    free(p);return ok;
}
int abuOpen(const char *url){
    wchar_t *w=wide(url);int ok=w && (INT_PTR)ShellExecuteW(root,L"open",w,NULL,NULL,SW_SHOWNORMAL)>32;
    free(w);return ok;
}
typedef struct { UINT32 version; void *log; BOOL suppress,codecs; } GpStartup;
extern int WINAPI GdiplusStartup(ULONG_PTR*,const GpStartup*,void*);
extern void WINAPI GdiplusShutdown(ULONG_PTR);
extern int WINAPI GdipCreateBitmapFromHBITMAP(HBITMAP,HPALETTE,void**);
extern int WINAPI GdipSaveImageToStream(void*,IStream*,const CLSID*,const void*);
extern int WINAPI GdipDisposeImage(void*);
static int bitmap(HBITMAP src){
    BITMAP b;
    if(!GetObjectW(src,sizeof b,&b) || b.bmWidth<1 || b.bmHeight<1 ||
       b.bmWidth>4096 || b.bmHeight>4096 || b.bmWidth*b.bmHeight>4000000)return BAD_FILE;
    GpStartup args={1,NULL,FALSE,TRUE};ULONG_PTR token;
    if(GdiplusStartup(&token,&args,NULL))return BAD_FILE;
    void *image=NULL;IStream *stream=NULL;int c=BAD_FILE;
    const CLSID png={0x557cf406,0x1a04,0x11d3,{0x9a,0x73,0,0,0xf8,0x1e,0xf3,0x2e}};
    if(!GdipCreateBitmapFromHBITMAP(src,NULL,&image) && SUCCEEDED(CreateStreamOnHGlobal(NULL,TRUE,&stream))){
        STATSTG stat;HGLOBAL handle;
        if(!GdipSaveImageToStream(image,stream,&png,NULL) &&
          SUCCEEDED(IStream_Stat(stream,&stat,STATFLAG_NONAME)) && stat.cbSize.QuadPart<=524288 &&
          SUCCEEDED(GetHGlobalFromStream(stream,&handle))){
            void *ptr=GlobalLock(handle);c=take(ptr,stat.cbSize.LowPart,1);if(ptr)GlobalUnlock(handle);
        }
        IStream_Release(stream);
    }
    if(image)GdipDisposeImage(image);
    GdiplusShutdown(token);return c;
}
static int imeKey(MSG *m){
    /* The multiline EDIT already asks for DLGC_WANTALLKEYS. Once probed by
       IsDialogMessage its default VK_ESCAPE handler posts WM_CLOSE to the
       parent. Cancel via the edit's input context, not a dialog keystroke. */
    int active=ime && m->hwnd==ime && GetFocus()==ime;
    if(m->wParam!=VK_ESCAPE)return active;
    /* An IME may synchronously end composition on the first keydown. Do not
       turn the rest of that physical press into stop/back commands. */
    if(m->lParam & 0x40000000L){m->message=WM_NULL;return 1;}
    if(!active)return 0;
    HWND edit=ime;
    m->message=WM_NULL;
    HIMC context=ImmGetContext(edit);
    if(context){
        ImmNotifyIME(context,NI_COMPOSITIONSTR,CPS_CANCEL,0);
        ImmReleaseContext(edit,context);
    }
    return 1;
}
static LRESULT CALLBACK key(int code,WPARAM wp,LPARAM lp){
    MSG *m=(MSG*)lp;
    if(code==HC_ACTION && wp==PM_REMOVE && root && screenEnabled && !command &&
       m->message==WM_LBUTTONDOWN && IsChild(root,m->hwnd)){
        RECT r;POINT p=m->pt;UINT dpi=GetDpiForWindow(root);if(!dpi)dpi=96;
        if(GetClientRect(m->hwnd,&r) && ScreenToClient(m->hwnd,&p) &&
           abs(r.right-MulDiv(270,dpi,96))<=2 && abs(r.bottom-MulDiv(480,dpi,96))<=2){
            tapX=720*p.x/r.right;tapY=1280*p.y/r.bottom;post(TAP);
        }
    }
    if(code==HC_ACTION && wp==PM_REMOVE && root && m->message==WM_KEYDOWN &&
       (m->hwnd==root || IsChild(root,m->hwnd)) && !(GetKeyState(VK_MENU)&0x8000) && !imeKey(m)){
        int ctrl=GetKeyState(VK_CONTROL)&0x8000;
        wchar_t cls[32];
        int multiline=(GetWindowLongPtrW(m->hwnd,GWL_STYLE)&ES_MULTILINE) &&
            GetClassNameW(m->hwnd,cls,32) && !_wcsicmp(cls,L"Edit");
        int write=composer && multiline;
        int c=0;
        if(ctrl){
            if(m->wParam=='N')c=(GetKeyState(VK_SHIFT)&0x8000)?NEW_WINDOW:NEW_CHAT;
            if(m->wParam=='F')c=FIND_TEXT;
            if(m->wParam=='K')c=FIND_CHAT;
            if(m->wParam==VK_OEM_COMMA && !(GetKeyState(VK_SHIFT)&0x8000))c=SETTINGS;
            if(m->wParam=='V' && write && IsClipboardFormatAvailable(CF_BITMAP) && OpenClipboard(root)){
                c=bitmap(GetClipboardData(CF_BITMAP));CloseClipboard();
            }
        }else if(m->wParam==VK_ESCAPE){
            /* Default multiline Edit closes its parent even when navigation is locked. */
            if(multiline)m->message=WM_NULL;
            c=write?EDIT_ESCAPE:BACK;
        }else if(write && m->wParam==VK_RETURN && !(GetKeyState(VK_SHIFT)&0x8000))c=SUBMIT;
        if(c && post(c))m->message=WM_NULL;
    }
    return CallNextHookEx(keys,code,wp,lp);
}
static int shellEvent(HWND,UINT,WPARAM,LPARAM);
static LRESULT CALLBACK subclass(HWND w,UINT msg,WPARAM wp,LPARAM lp,UINT_PTR id,DWORD_PTR data){
    if(msg==ABU_FIND_FOCUS){
        HWND target=pendingFind;
        pendingFind=NULL;
        if(target && !ime && GetForegroundWindow()==w && IsChild(w,target) &&
           IsWindowVisible(target) && IsWindowEnabled(target))SetFocus(target);
        return 0;
    }
    if(shellEvent(w,msg,wp,lp))return 0;
    if(msg==WM_ACTIVATE && LOWORD(wp)!=WA_INACTIVE && !command)post(FOCUSED);
    if(msg==WM_SIZE && wp!=SIZE_MINIMIZED){
        UINT dpi=GetDpiForWindow(w);if(!dpi)dpi=96;
        width=MulDiv(LOWORD(lp),96,dpi);height=MulDiv(HIWORD(lp),96,dpi);post(RESIZE);
    }
    if(msg==WM_DROPFILES){
        HDROP h=(HDROP)wp;wchar_t path[8192];
        if(composer && DragQueryFileW(h,0xffffffff,NULL,0)==1 &&
           DragQueryFileW(h,0,NULL,0)<8192 && DragQueryFileW(h,0,path,8192))file(path);
        else post(BAD_FILE);
        DragFinish(h);return 0;
    }
    if(msg==WM_NCDESTROY){
        RemoveWindowSubclass(w,subclass,1);root=pendingFind=NULL;
        if(keys){UnhookWindowsHookEx(keys);keys=NULL;}
    }
    return DefSubclassProc(w,msg,wp,lp);
}
/* Match the same two levels of controls as GTK roleRow. */
static LRESULT CALLBACK contactProc(HWND row,UINT msg,WPARAM wp,LPARAM lp,UINT_PTR id,DWORD_PTR data){
    HWND button=(HWND)data;
    if(msg==WM_NCDESTROY)RemoveWindowSubclass(row,contactProc,id);
    if(msg==WM_LBUTTONDOWN && IsChild(row,button) && IsWindowEnabled(button)){
        SetCapture(row);
        return 0;
    }
    if(msg==WM_LBUTTONUP && GetCapture()==row){
        ReleaseCapture();
        RECT r;GetClientRect(row,&r);
        POINT pt={(short)LOWORD(lp),(short)HIWORD(lp)};
        if(PtInRect(&r,pt) && IsChild(row,button) && IsWindowVisible(button) && IsWindowEnabled(button))
            SendMessageW(button,BM_CLICK,0,0);
        return 0;
    }
    return DefSubclassProc(row,msg,wp,lp);
}
static HWND contactContainer(HWND part){
    HWND parent=GetParent(part);
    wchar_t cls[32];
    if(!parent || !GetClassNameW(parent,cls,32) || _wcsicmp(cls,L"Static") ||
       !(GetWindowLongW(parent,GWL_STYLE)&WS_CLIPCHILDREN))return NULL;
    HWND first=GetWindow(parent,GW_CHILD),second=GetWindow(first,GW_HWNDNEXT);
    if(!second || GetWindow(second,GW_HWNDNEXT))return NULL;
    HWND other=first==part?second:first;
    if(!GetClassNameW(other,cls,32) || _wcsicmp(cls,L"Static") ||
       (GetWindowLongW(other,GWL_STYLE)&WS_CLIPCHILDREN))return NULL;
    return parent;
}
static void contactButton(HWND button){
    /* Leaf.Btn bit 8 denotes leading alignment; low byte zero means no icon. */
    if((UINT_PTR)GetPropW(button,L"Leaf.Btn")!=0x100)return;
    HWND heading=contactContainer(button),row=heading?contactContainer(heading):NULL;
    if(row && SetWindowSubclass(row,contactProc,4,(DWORD_PTR)button))
        SetWindowLongW(row,GWL_STYLE,GetWindowLongW(row,GWL_STYLE)|SS_NOTIFY);
}
void abuWindow(const CWPSTRUCT *msg){
    /* The thread hook also sees forwarded IME messages on hidden helper
       windows. Only our focused Edit can own the composition. */
    HWND w=msg->hwnd;
    /* Leaf disables automatic links once, before loading a document. */
    if(root && msg->message==EM_AUTOURLDETECT && !msg->wParam && IsChild(root,w) &&
       (GetWindowLongW(w,GWL_STYLE)&ES_READONLY)){
        wchar_t cls[32];
        if(GetClassNameW(w,cls,32) && !_wcsicmp(cls,L"RICHEDIT50W") &&
           SetWindowSubclass(w,readingProc,3,0))readingFrame(w,GetFocus()==w);
    }
    if(root && msg->message==WM_SHOWWINDOW && msg->wParam &&
       GetAncestor(w,GA_ROOTOWNER)==root)contactButton(w);
    if(root && msg->message==WM_SHOWWINDOW && msg->wParam && IsChild(root,w)){
        int kind=primaryKind(w);
        HWND parent=GetParent(w);
        /* Login shares its column with the password Edit. The compact
           send button sits below the composer; never style a session name. */
        if((kind==1 && !composer && FindWindowExW(parent,NULL,L"Edit",NULL)) ||
           (kind==2 && composer && FindWindowExW(GetParent(parent),NULL,L"Edit",NULL)))
            SetWindowSubclass(parent,primaryDraw,2,(DWORD_PTR)w);
    }
    if(msg->message==WM_IME_STARTCOMPOSITION && root && GetFocus()==w && IsChild(root,w)){
        wchar_t cls[32];
        if(GetClassNameW(w,cls,32) && !_wcsicmp(cls,L"Edit"))ime=w;
    }
    if(w==ime && (msg->message==WM_IME_ENDCOMPOSITION || msg->message==WM_KILLFOCUS ||
                  msg->message==WM_NCDESTROY))ime=NULL;
    /* Leaf installs the cue while the editor is still hidden. Complete the
       explicit find action once, after layout, never on focus/IME events. */
    if(w==pendingFind && (msg->message==WM_NCDESTROY || msg->message==EM_SETCUEBANNER))
        pendingFind=NULL;
    if(root && msg->message==EM_SETCUEBANNER && msg->lParam && IsChild(root,w) &&
       !wcscmp((LPCWSTR)msg->lParam,L"\u8f93\u5165\u5173\u952e\u8bcd\u5e76\u6309\u56de\u8f66") &&
       PostMessageW(root,ABU_FIND_FOCUS,0,0))pendingFind=w;
    if(!root && msg->message==EM_SETCUEBANNER){
        root=GetAncestor(msg->hwnd,GA_ROOT);
        if(root){
            SetWindowSubclass(root,subclass,1,0);DragAcceptFiles(root,TRUE);
            keys=SetWindowsHookExW(WH_GETMESSAGE,key,NULL,GetCurrentThreadId());
        }
    }
}
#endif

#include "shell.h"
