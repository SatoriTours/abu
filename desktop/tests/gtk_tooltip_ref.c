/* Reference window: shows the same tooltip text with the stock GTK theme only,
   so tests/gtk_tooltip.py can compare the application palette against it. */
#include <gtk/gtk.h>

int main(void) {
    gtk_init();
    GtkWidget *window = gtk_window_new();
    gtk_window_set_title(GTK_WINDOW(window), "AbuTooltipRef");
    gtk_window_set_default_size(GTK_WINDOW(window), 220, 120);
    GtkWidget *button = gtk_button_new_with_label("x");
    gtk_widget_set_size_request(button, 120, 40);
    gtk_widget_set_halign(button, GTK_ALIGN_CENTER);
    gtk_widget_set_valign(button, GTK_ALIGN_CENTER);
    gtk_window_set_child(GTK_WINDOW(window), button);
    gtk_widget_set_tooltip_text(button, "Abu \xc2\xb7 \xe8\x8f\x9c\xe5\x8d\x95");
    gtk_window_present(GTK_WINDOW(window));
    GMainLoop *loop = g_main_loop_new(NULL, FALSE);
    g_main_loop_run(loop);
    return 0;
}
