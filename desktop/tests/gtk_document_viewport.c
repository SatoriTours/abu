/* Test-only observer. SIGUSR1 snapshots native viewport geometry, never edits
   the widgets or scroll position. Only synthetic test markers are inspected. */
#include <gtk/gtk.h>
#include <gdk/x11/gdkx.h>
#include <glib-unix.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>

static const char *caption(GtkWidget *widget) {
    if (GTK_IS_LABEL(widget)) return gtk_label_get_text(GTK_LABEL(widget));
    for (GtkWidget *child=gtk_widget_get_first_child(widget);child;child=gtk_widget_get_next_sibling(child)) {
        const char *text=caption(child);
        if (text && *text) return text;
    }
    return NULL;
}

static graphene_rect_t viewport(GtkWidget *widget, GtkWidget *root) {
    graphene_rect_t clip=GRAPHENE_RECT_INIT(0,0,gtk_widget_get_width(root),gtk_widget_get_height(root));
    for (GtkWidget *p=widget;p && p!=root;p=gtk_widget_get_parent(p)) {
        if (p!=widget && !GTK_IS_SCROLLED_WINDOW(p) && !GTK_IS_VIEWPORT(p)) continue;
        graphene_rect_t bounds, intersection;
        if (!gtk_widget_compute_bounds(p,root,&bounds) || !graphene_rect_intersection(&clip,&bounds,&intersection))
            return GRAPHENE_RECT_INIT(0,0,0,0);
        clip=intersection;
    }
    return clip;
}

static void bounds(FILE *out, const char *type, GtkWidget *widget, GtkWidget *root, const char *label) {
    graphene_rect_t b;
    if (!gtk_widget_compute_bounds(widget,root,&b)) return;
    graphene_rect_t p=viewport(widget,root);
    fprintf(out,"%s\t%.0f\t%.0f\t%.0f\t%.0f\t%.0f\t%.0f\t%.0f\t%.0f\t%d\t%s\n",
        type,b.origin.x,b.origin.y,b.size.width,b.size.height,p.origin.x,p.origin.y,p.size.width,
        p.size.height,gtk_widget_is_sensitive(widget),label?label:"");
}

static gboolean contains_quote(GtkWidget *widget, GtkWidget *scroll) {
    if (widget!=scroll && GTK_IS_SCROLLED_WINDOW(widget)) return FALSE;
    if (GTK_IS_BUTTON(widget) && !g_strcmp0(caption(widget),"引用")) return TRUE;
    for (GtkWidget *child=gtk_widget_get_first_child(widget);child;child=gtk_widget_get_next_sibling(child))
        if (contains_quote(child,scroll)) return TRUE;
    return FALSE;
}

static const char *contact_name(GtkWidget *widget) {
    if (GTK_IS_BUTTON(widget)) return caption(widget);
    for (GtkWidget *child=gtk_widget_get_first_child(widget);child;child=gtk_widget_get_next_sibling(child)) {
        const char *name=contact_name(child);
        if (name) return name;
    }
    return NULL;
}

static void markers(FILE *out, GtkWidget *widget, GtkWidget *root, char **needles, graphene_rect_t clip) {
    GtkTextView *view=GTK_TEXT_VIEW(widget);
    GtkTextBuffer *buf=gtk_text_view_get_buffer(view);
    GtkAdjustment *scroll=gtk_scrollable_get_vadjustment(GTK_SCROLLABLE(view));
    for (char **needle=needles;*needle;needle++) {
        GtkTextIter start, match, end;
        gtk_text_buffer_get_start_iter(buf,&start);
        if (!gtk_text_iter_forward_search(&start,*needle,GTK_TEXT_SEARCH_TEXT_ONLY,&match,&end,NULL)) continue;
        int visible=1;
        float top=0,bottom=0;
        for (GtkTextIter at=match;gtk_text_iter_compare(&at,&end)<0;gtk_text_iter_forward_char(&at)) {
            GdkRectangle glyph;
            int x,y;
            graphene_point_t point;
            gtk_text_view_get_iter_location(view,&at,&glyph);
            gtk_text_view_buffer_to_window_coords(view,GTK_TEXT_WINDOW_WIDGET,glyph.x,glyph.y,&x,&y);
            if (!gtk_widget_compute_point(widget,root,&GRAPHENE_POINT_INIT(x,y),&point)) {visible=0; break;}
            if (gtk_text_iter_equal(&at,&match)) top=point.y;
            bottom=point.y+glyph.height;
            if (point.x<clip.origin.x-1 || point.y<clip.origin.y-1 ||
                point.x+glyph.width>clip.origin.x+clip.size.width+1 ||
                bottom>clip.origin.y+clip.size.height+1) visible=0;
        }
        fprintf(out,"text\t%s\t%d\t%.0f\t%.0f\t%.0f\t%d\t%.0f\n",*needle,visible,top,bottom,
            gtk_adjustment_get_upper(scroll)-gtk_adjustment_get_page_size(scroll),
            gtk_text_view_get_editable(view),gtk_adjustment_get_value(scroll));
    }
}

static void walk(FILE *out, GtkWidget *widget, GtkWidget *root, char **needles) {
    if (!gtk_widget_get_mapped(widget)) return;
    if (GTK_IS_ENTRY(widget)) {
        GtkEntry *entry=GTK_ENTRY(widget);
        const char *cue=gtk_entry_get_placeholder_text(entry);
        if (!g_strcmp0(cue,"家庭账号密码") || !g_strcmp0(cue,"家庭邀请码") ||
            !g_strcmp0(cue,"模型 API Key"))
            fprintf(out,"credential\t%s\t%d\t%d\n",cue,
                !gtk_entry_get_visibility(entry) && gtk_entry_get_input_purpose(entry)==GTK_INPUT_PURPOSE_PASSWORD,
                gtk_entry_get_text_length(entry)==0);
    }
    if (GTK_IS_TEXT_VIEW(widget)) {
        markers(out,widget,root,needles,viewport(widget,root));
        if (gtk_text_view_get_editable(GTK_TEXT_VIEW(widget))) {
            GtkBorder border;
            gtk_style_context_get_border(gtk_widget_get_style_context(widget),&border);
            fprintf(out,"editor\t%d\t%d\t%d\t%d\t%d\n",gtk_widget_has_focus(widget),
                    border.top,border.right,border.bottom,border.left);
        }
        else if (gtk_widget_has_css_class(widget,"abu-editor")) {
            fprintf(out,"locked-editor\t%d\n",gtk_widget_has_focus(widget));
            bounds(out,"locked-edit",widget,root,NULL);
        }
    }
    if (gtk_widget_has_css_class(widget,"abu-contact") && GTK_IS_OVERLAY(widget)) {
        const char *role=contact_name(widget);
        bounds(out,"contact",widget,root,role);
        for (GtkWidget *cells=gtk_widget_get_first_child(widget);cells;cells=gtk_widget_get_next_sibling(cells)) {
            if (!GTK_IS_FIXED(cells)) continue;
            for (GtkWidget *part=gtk_widget_get_first_child(cells);part;part=gtk_widget_get_next_sibling(part))
                if (GTK_IS_LABEL(part)) bounds(out,"contact-preview",part,root,role);
        }
    }
    if (GTK_IS_BUTTON(widget) || GTK_IS_ENTRY(widget) || GTK_IS_LABEL(widget) || GTK_IS_TEXT_VIEW(widget) ||
        GTK_IS_SCROLLED_WINDOW(widget) || GTK_IS_SCROLLBAR(widget)) {
        const char *type=GTK_IS_BUTTON(widget)?"button":GTK_IS_LABEL(widget)?"label":
            GTK_IS_ENTRY(widget)?"entry":GTK_IS_SCROLLED_WINDOW(widget)?"scroll":GTK_IS_SCROLLBAR(widget)?"bar":
            gtk_text_view_get_editable(GTK_TEXT_VIEW(widget))?"edit":"view";
        const char *label=(GTK_IS_BUTTON(widget) || GTK_IS_LABEL(widget))?caption(widget):
            GTK_IS_ENTRY(widget)?gtk_entry_get_placeholder_text(GTK_ENTRY(widget)):
            GTK_IS_SCROLLED_WINDOW(widget) && contains_quote(widget,widget)?"chat":"";
        bounds(out,type,widget,root,label);
    }
    for (GtkWidget *child=gtk_widget_get_first_child(widget);child;child=gtk_widget_get_next_sibling(child))
        walk(out,child,root,needles);
}

static gboolean dump(gpointer ignored) {
    (void)ignored;
    const char *path=getenv("ABU_DOC_VIEWPORT");
    char *temp=g_strconcat(path,".tmp",NULL);
    FILE *out=fopen(temp,"w");
    if (out) {
        char **needles=g_strsplit(getenv("ABU_DOC_MARKERS"),"|",-1);
        GListModel *windows=gtk_window_get_toplevels();
        for (guint i=0;i<g_list_model_get_n_items(windows);i++) {
            GtkWidget *win=g_list_model_get_item(windows,i);
            gboolean modal=gtk_window_get_transient_for(GTK_WINDOW(win))!=NULL;
            if (gtk_widget_get_mapped(win) && (!modal || getenv("ABU_GTK_MODAL_VIEW"))) {
                GdkSurface *surface=gtk_native_get_surface(GTK_NATIVE(win));
                unsigned long xid=GDK_IS_X11_SURFACE(surface)?gdk_x11_surface_get_xid(surface):0;
                fprintf(out,"window\t%lu\t%d\t%d\n",xid,gtk_widget_get_scale_factor(win),modal);
                walk(out,win,win,needles);
            }
            g_object_unref(win);
        }
        g_strfreev(needles);
        fclose(out);
        rename(temp,path);
    }
    g_free(temp);
    return G_SOURCE_CONTINUE;
}

__attribute__((constructor)) static void init_probe(void) {
    if (getenv("ABU_DOC_VIEWPORT") && getenv("ABU_DOC_MARKERS"))
        g_unix_signal_add(SIGUSR1,dump,NULL);
}
