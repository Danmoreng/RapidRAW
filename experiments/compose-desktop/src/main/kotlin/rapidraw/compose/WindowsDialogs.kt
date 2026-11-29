package rapidraw.compose

import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.nio.file.Path

internal class WindowsDialogs : PlatformDialogs {
    override fun chooseFolder(owner: Pointer, title: String, initial: Path?, accept: String): Path? =
        selectPath { nativeImages.windows_choose_folder(owner, title, initial?.toString(), accept.removePrefix("_"), it) }

    override fun chooseLut(owner: Pointer, initial: Path?): Path? =
        selectPath { nativeImages.windows_choose_lut(owner, initial?.toString(), it) }

    override fun savePhoto(owner: Pointer, initial: Path?, filename: String, extension: String): Path? =
        selectPath { nativeImages.windows_save_photo(owner, initial?.toString(), filename, extension, it) }

    private fun selectPath(choose: (PointerByReference) -> Int): Path? {
        val result = PointerByReference()
        checkNative(choose(result), "Could not open the Windows file chooser.")
        val path = result.value ?: return null
        try {
            return Path.of(path.getString(0, "UTF-8"))
        } finally {
            nativeImages.windows_free_folder(path)
        }
    }

    override fun confirmDiscard(owner: Pointer): Boolean {
        val result = nativeImages.windows_confirm_discard(owner)
        if (result < 0) checkNative(result, "Could not show the Windows confirmation dialog.")
        return result == 1
    }
}
