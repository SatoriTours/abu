/* Synthetic file source for the private Xvfb desktop. */
#include <gtk/gtk.h>
int main(void) {
    gtk_init();
    GtkWidget *window = gtk_window_new();
    gtk_window_set_title(GTK_WINDOW(window), "Abu test drag");
    gtk_window_set_default_size(GTK_WINDOW(window), 160, 130);
    GtkDragSource *source = gtk_drag_source_new();
    GFile *file = g_file_new_for_path("art/face0.png");
    GdkFileList *list = gdk_file_list_new_from_array(&file, 1);
    GdkContentProvider *data = gdk_content_provider_new_typed(GDK_TYPE_FILE_LIST, list);
    gtk_drag_source_set_content(source, data);
    gtk_drag_source_set_actions(source, GDK_ACTION_COPY);
    gtk_widget_add_controller(window, GTK_EVENT_CONTROLLER(source));
    gtk_window_present(GTK_WINDOW(window));
    g_main_loop_run(g_main_loop_new(NULL, FALSE));
}
