package rapidraw.compose

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import java.awt.EventQueue
import java.awt.Window
import java.nio.file.Path
import java.util.concurrent.Executors

internal interface GtkDialogApi : Library {
    fun gtk_init_check(argc: Pointer?, argv: Pointer?): Int
    fun gtk_file_chooser_dialog_new(title: String, parent: Pointer?, action: Int, firstButton: String?): Pointer?
    fun gtk_file_chooser_set_current_folder(chooser: Pointer, folder: String): Int
    fun gtk_file_chooser_get_filename(chooser: Pointer): Pointer?
    fun gtk_message_dialog_new(parent: Pointer?, flags: Int, type: Int, buttons: Int, format: String,
        vararg arguments: Any): Pointer?
    fun gtk_window_set_title(window: Pointer, title: String)
    fun gtk_window_set_modal(window: Pointer, modal: Int)
    fun gtk_dialog_add_button(dialog: Pointer, label: String, response: Int): Pointer
    fun gtk_dialog_set_default_response(dialog: Pointer, response: Int)
    fun gtk_widget_realize(widget: Pointer)
    fun gtk_widget_get_window(widget: Pointer): Pointer?
    fun gtk_widget_get_display(widget: Pointer): Pointer
    fun gtk_widget_hide(widget: Pointer)
    fun gtk_dialog_run(dialog: Pointer): Int
    fun gtk_widget_destroy(widget: Pointer)
}

internal interface GdkDialogApi : Library {
    fun gdk_set_allowed_backends(backends: String)
    fun gdk_display_sync(display: Pointer)
    fun gdk_x11_window_foreign_new_for_display(display: Pointer, xid: NativeLong): Pointer?
    fun gdk_window_set_transient_for(window: Pointer, parent: Pointer)
}

internal interface GlibDialogApi : Library {
    fun g_free(pointer: Pointer)
}

internal interface GObjectDialogApi : Library {
    fun g_object_unref(pointer: Pointer)
}

internal class SystemDialogs(private val owner: Window, private val onError: (String) -> Unit) {
    private val gtkThread = Executors.newSingleThreadExecutor { task ->
        Thread(task, "RapidRAW system dialogs").apply { isDaemon = true }
    }
    private val gdk by lazy { Native.load("gdk-3", GdkDialogApi::class.java) }
    private val glib by lazy { Native.load("glib-2.0", GlibDialogApi::class.java) }
    private val objects by lazy { Native.load("gobject-2.0", GObjectDialogApi::class.java) }
    private val gtk by lazy {
        Native.load("gtk-3", GtkDialogApi::class.java).also {
            // The AWT owner is an X11 window. Use the same GDK backend for parenting.
            gdk.gdk_set_allowed_backends("x11")
            check(it.gtk_init_check(null, null) != 0) { "GTK could not open the X11 display." }
        }
    }

    var active = false
        private set

    fun chooseFolder(title: String, initial: Path?, accept: String, onSelect: (Path) -> Unit) {
        request({ parent ->
            val dialog = checkNotNull(gtk.gtk_file_chooser_dialog_new(title, null, selectFolder, null))
            try {
                initial?.let { gtk.gtk_file_chooser_set_current_folder(dialog, it.toString()) }
                gtk.gtk_dialog_add_button(dialog, "_Cancel", cancelResponse)
                gtk.gtk_dialog_add_button(dialog, accept, acceptResponse)
                gtk.gtk_dialog_set_default_response(dialog, acceptResponse)
                if (show(dialog, parent) != acceptResponse) return@request null
                val filename = checkNotNull(gtk.gtk_file_chooser_get_filename(dialog)) { "No folder was selected." }
                try {
                    Path.of(filename.getString(0, "UTF-8"))
                } finally {
                    glib.g_free(filename)
                }
            } finally {
                dismiss(dialog)
            }
        }) { it?.let(onSelect) }
    }

    fun confirmDiscard(onDiscard: () -> Unit) {
        request({ parent ->
            val dialog = checkNotNull(gtk.gtk_message_dialog_new(null, 0, warningMessage, noButtons, "%s",
                "Some photos have unsaved edits."))
            try {
                gtk.gtk_window_set_title(dialog, "Unsaved edits")
                gtk.gtk_dialog_add_button(dialog, "_Keep editing", cancelResponse)
                gtk.gtk_dialog_add_button(dialog, "Close _without saving", acceptResponse)
                gtk.gtk_dialog_set_default_response(dialog, cancelResponse)
                show(dialog, parent) == acceptResponse
            } finally {
                dismiss(dialog)
            }
        }) { if (it) onDiscard() }
    }

    private fun show(dialog: Pointer, parent: NativeLong): Int {
        gtk.gtk_window_set_modal(dialog, 1)
        gtk.gtk_widget_realize(dialog)
        val dialogWindow = checkNotNull(gtk.gtk_widget_get_window(dialog))
        val display = gtk.gtk_widget_get_display(dialog)
        val parentWindow = checkNotNull(gdk.gdk_x11_window_foreign_new_for_display(display, parent))
        try {
            gdk.gdk_window_set_transient_for(dialogWindow, parentWindow)
            return gtk.gtk_dialog_run(dialog)
        } finally {
            objects.g_object_unref(parentWindow)
        }
    }

    private fun dismiss(dialog: Pointer) {
        val display = gtk.gtk_widget_get_display(dialog)
        gtk.gtk_widget_hide(dialog)
        gtk.gtk_widget_destroy(dialog)
        // The GTK thread goes idle after gtk_dialog_run. Complete the X11 teardown
        // before AWT re-enables the owner and starts loading the selected folder.
        gdk.gdk_display_sync(display)
    }

    private fun <T> request(open: (NativeLong) -> T, complete: (T) -> Unit) {
        if (active || !owner.isShowing) return
        val parent = NativeLong(Native.getComponentID(owner))
        active = true
        owner.isEnabled = false
        gtkThread.execute {
            val result = runCatching { open(parent) }
            EventQueue.invokeLater {
                active = false
                if (!owner.isDisplayable) return@invokeLater
                owner.isEnabled = true
                result.onSuccess(complete).onFailure {
                    onError("Could not open the system dialog. ${it.message.orEmpty()}")
                }
            }
        }
    }

    private companion object {
        const val selectFolder = 2
        const val warningMessage = 1
        const val noButtons = 0
        const val acceptResponse = -3
        const val cancelResponse = -6
    }
}
