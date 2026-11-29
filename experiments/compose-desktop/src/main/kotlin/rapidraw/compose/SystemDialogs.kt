package rapidraw.compose

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import java.awt.EventQueue
import java.awt.Window
import java.nio.file.Path
import java.util.concurrent.Executors

internal interface PlatformDialogs {
    fun chooseFolder(owner: Pointer, title: String, initial: Path?, accept: String): Path?
    fun chooseLut(owner: Pointer, initial: Path?): Path?
    fun savePhoto(owner: Pointer, initial: Path?, filename: String, extension: String): Path?
    fun confirmDiscard(owner: Pointer): Boolean
}

internal class SystemDialogs(private val owner: Window, private val onError: (String) -> Unit) {
    private val platform: PlatformDialogs = if (Platform.isWindows()) WindowsDialogs() else GtkDialogs()
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "RapidRAW system dialogs").apply { isDaemon = true }
    }

    var active = false
        private set

    fun chooseFolder(title: String, initial: Path?, accept: String, onSelect: (Path) -> Unit) {
        request({ parent -> platform.chooseFolder(parent, title, initial, accept) }) { it?.let(onSelect) }
    }

    fun chooseLut(initial: Path?, onSelect: (Path) -> Unit) {
        request({ parent -> platform.chooseLut(parent, initial) }) { it?.let(onSelect) }
    }

    fun savePhoto(initial: Path?, filename: String, extension: String, onSelect: (Path) -> Unit) {
        request({ parent -> platform.savePhoto(parent, initial, filename, extension) }) { it?.let(onSelect) }
    }

    fun confirmDiscard(onDiscard: () -> Unit) {
        request(platform::confirmDiscard) { if (it) onDiscard() }
    }

    private fun <T> request(open: (Pointer) -> T, complete: (T) -> Unit) {
        if (active || !owner.isShowing) return
        val parent = Native.getWindowPointer(owner)
        active = true
        owner.isEnabled = false
        worker.execute {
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
}
