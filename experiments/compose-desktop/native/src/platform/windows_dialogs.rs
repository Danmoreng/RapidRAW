use std::ffi::{CString, c_char, c_int, c_void};
use std::ptr;

use anyhow::{Result, ensure};
use windows::Win32::Foundation::{ERROR_CANCELLED, HWND};
use windows::Win32::Storage::FileSystem::GetDriveTypeW;
use windows::Win32::System::Com::{
    CLSCTX_ALL, CLSCTX_INPROC_SERVER, COINIT_APARTMENTTHREADED, COINIT_DISABLE_OLE1DDE,
    CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize,
};
use windows::Win32::UI::Shell::{
    Common::COMDLG_FILTERSPEC, FOS_FILEMUSTEXIST, FOS_FORCEFILESYSTEM, FOS_NOCHANGEDIR,
    FOS_OVERWRITEPROMPT, FOS_PATHMUSTEXIST, FOS_PICKFOLDERS, FileOpenDialog, FileSaveDialog,
    IFileDialog, IFileOpenDialog, IFileSaveDialog, IShellItem, SHCreateItemFromParsingName,
    SIGDN_FILESYSPATH,
};
use windows::Win32::UI::Shell::{
    FOF_NO_CONNECTED_ELEMENTS, FOF_NO_UI, FOF_NORECURSION, FOF_WANTNUKEWARNING, FOFX_EARLYFAILURE,
    FOFX_RECYCLEONDELETE, FileOperation, IFileOperation, SHQUERYRBINFO, SHQueryRecycleBinW,
};
use windows::Win32::UI::WindowsAndMessaging::{
    IDYES, MB_DEFBUTTON2, MB_ICONWARNING, MB_YESNO, MessageBoxW,
};
use windows::core::{HRESULT, PCWSTR, w};

use crate::raw::{ffi_result, ffi_string};

struct Apartment;

impl Apartment {
    fn open() -> Result<Self> {
        unsafe { CoInitializeEx(None, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE) }.ok()?;
        Ok(Self)
    }
}

impl Drop for Apartment {
    fn drop(&mut self) {
        unsafe { CoUninitialize() };
    }
}

fn wide(value: &str) -> Vec<u16> {
    value.encode_utf16().chain([0]).collect()
}

pub(super) fn recycle(path: &std::path::Path) -> Result<()> {
    let _com = Apartment::open()?;
    let name = path.to_string_lossy();
    ensure!(
        name.as_bytes().get(1..3) == Some(b":\\"),
        "Only local drives with a Recycle Bin are supported."
    );
    let mut info = SHQUERYRBINFO {
        cbSize: size_of::<SHQUERYRBINFO>() as u32,
        ..Default::default()
    };
    unsafe {
        const DRIVE_FIXED: u32 = 3;
        let root = wide(&name[..3]);
        ensure!(
            GetDriveTypeW(PCWSTR(root.as_ptr())) == DRIVE_FIXED,
            "Only local fixed drives with a Recycle Bin are supported."
        );
        SHQueryRecycleBinW(PCWSTR(root.as_ptr()), &mut info)?;
        let item: IShellItem = SHCreateItemFromParsingName(PCWSTR(wide(&name).as_ptr()), None)?;
        let operation: IFileOperation = CoCreateInstance(&FileOperation, None, CLSCTX_ALL)?;
        operation.SetOperationFlags(
            FOFX_RECYCLEONDELETE
                | FOFX_EARLYFAILURE
                | FOF_NO_UI
                | FOF_NORECURSION
                | FOF_NO_CONNECTED_ELEMENTS
                | FOF_WANTNUKEWARNING,
        )?;
        operation.DeleteItem(&item, None)?;
        operation.PerformOperations()?;
        ensure!(
            !operation.GetAnyOperationsAborted()?.as_bool(),
            "The move to the Recycle Bin was cancelled."
        );
    }
    Ok(())
}

fn choose_path(
    owner: HWND,
    title: &str,
    initial: Option<&str>,
    accept: &str,
    folder: bool,
) -> Result<Option<CString>> {
    let _com = Apartment::open()?;
    unsafe {
        let dialog: IFileOpenDialog =
            CoCreateInstance(&FileOpenDialog, None, CLSCTX_INPROC_SERVER)?;
        let kind = if folder { FOS_PICKFOLDERS } else { FOS_FILEMUSTEXIST };
        dialog.SetOptions(
            dialog.GetOptions()? | kind | FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST | FOS_NOCHANGEDIR,
        )?;
        if !folder {
            dialog.SetFileTypes(&[COMDLG_FILTERSPEC {
                pszName: w!("Color LUTs"),
                pszSpec: w!("*.cube;*.3dl;*.png;*.jpg;*.jpeg;*.tif;*.tiff"),
            }])?;
        }
        dialog.SetTitle(PCWSTR(wide(title).as_ptr()))?;
        dialog.SetOkButtonLabel(PCWSTR(wide(accept).as_ptr()))?;
        show_path(&dialog, owner, initial)
    }
}

fn show_path(dialog: &IFileDialog, owner: HWND, initial: Option<&str>) -> Result<Option<CString>> {
    unsafe {
        if let Some(initial) = initial {
            let folder: windows::core::Result<IShellItem> =
                SHCreateItemFromParsingName(PCWSTR(wide(initial).as_ptr()), None);
            if let Ok(folder) = folder {
                dialog.SetFolder(&folder)?;
            }
        }
        match dialog.Show(Some(owner)) {
            Ok(()) => {}
            Err(error) if error.code() == HRESULT::from_win32(ERROR_CANCELLED.0) => {
                return Ok(None);
            }
            Err(error) => return Err(error.into()),
        }
        let selected = dialog.GetResult()?;
        let path = selected.GetDisplayName(SIGDN_FILESYSPATH)?;
        let value = path.to_string();
        CoTaskMemFree(Some(path.0.cast()));
        Ok(Some(CString::new(value?)?))
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn windows_save_photo(
    owner: *mut c_void,
    initial: *const c_char,
    filename: *const c_char,
    extension: *const c_char,
    output: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        ensure!(!owner.is_null() && !output.is_null(), "The save dialog has no owner.");
        let initial = (!initial.is_null())
            .then(|| unsafe { ffi_string(initial) })
            .transpose()?;
        let filename = unsafe { ffi_string(filename)? };
        let extension = unsafe { ffi_string(extension)? };
        let _com = Apartment::open()?;
        let selected = unsafe {
            let dialog: IFileSaveDialog =
                CoCreateInstance(&FileSaveDialog, None, CLSCTX_INPROC_SERVER)?;
            dialog.SetOptions(
                (dialog.GetOptions()? & !FOS_OVERWRITEPROMPT) |
                FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST | FOS_NOCHANGEDIR,
            )?;
            dialog.SetTitle(w!("Save exported photo"))?;
            dialog.SetFileName(PCWSTR(wide(filename).as_ptr()))?;
            dialog.SetDefaultExtension(PCWSTR(wide(extension).as_ptr()))?;
            show_path(&dialog, HWND(owner), initial)?
        };
        unsafe { *output = selected.map_or(ptr::null_mut(), CString::into_raw) };
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn windows_choose_folder(
    owner: *mut c_void,
    title: *const c_char,
    initial: *const c_char,
    accept: *const c_char,
    output: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !owner.is_null() && !output.is_null(),
            "The folder chooser has no owner."
        );
        let initial = (!initial.is_null())
            .then(|| unsafe { ffi_string(initial) })
            .transpose()?;
        let selected = choose_path(
            HWND(owner),
            unsafe { ffi_string(title)? },
            initial,
            unsafe { ffi_string(accept)? },
            true,
        )?;
        unsafe { *output = selected.map_or(ptr::null_mut(), CString::into_raw) };
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn windows_choose_lut(
    owner: *mut c_void,
    initial: *const c_char,
    output: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        ensure!(!owner.is_null() && !output.is_null(), "The LUT chooser has no owner.");
        let initial = (!initial.is_null())
            .then(|| unsafe { ffi_string(initial) })
            .transpose()?;
        let selected = choose_path(HWND(owner), "Import LUT", initial, "Import", false)?;
        unsafe { *output = selected.map_or(ptr::null_mut(), CString::into_raw) };
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn windows_free_folder(value: *mut c_char) {
    if !value.is_null() {
        drop(unsafe { CString::from_raw(value) });
    }
}

#[unsafe(no_mangle)]
extern "C" fn windows_confirm_discard(owner: *mut c_void) -> c_int {
    ffi_result(-1, || {
        ensure!(!owner.is_null(), "The confirmation dialog has no owner.");
        let result = unsafe {
            MessageBoxW(
                Some(HWND(owner)),
                w!("Some photos have unsaved edits. Close without saving?"),
                w!("Unsaved edits"),
                MB_YESNO | MB_ICONWARNING | MB_DEFBUTTON2,
            )
        };
        ensure!(
            result.0 != 0,
            "Windows could not open the confirmation dialog."
        );
        Ok(c_int::from(result == IDYES))
    })
}
