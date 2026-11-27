use std::ffi::{CString, c_char, c_int, c_void};
use std::ptr;

use anyhow::{Result, ensure};
use windows::Win32::Foundation::{ERROR_CANCELLED, HWND};
use windows::Win32::System::Com::{
    CLSCTX_INPROC_SERVER, COINIT_APARTMENTTHREADED, COINIT_DISABLE_OLE1DDE, CoCreateInstance,
    CoInitializeEx, CoTaskMemFree, CoUninitialize,
};
use windows::Win32::UI::Shell::{
    FOS_FORCEFILESYSTEM, FOS_NOCHANGEDIR, FOS_PATHMUSTEXIST, FOS_PICKFOLDERS, FileOpenDialog,
    IFileOpenDialog, IShellItem, SHCreateItemFromParsingName, SIGDN_FILESYSPATH,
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

fn choose_folder(
    owner: HWND,
    title: &str,
    initial: Option<&str>,
    accept: &str,
) -> Result<Option<CString>> {
    let _com = Apartment::open()?;
    unsafe {
        let dialog: IFileOpenDialog =
            CoCreateInstance(&FileOpenDialog, None, CLSCTX_INPROC_SERVER)?;
        dialog.SetOptions(
            dialog.GetOptions()?
                | FOS_PICKFOLDERS
                | FOS_FORCEFILESYSTEM
                | FOS_PATHMUSTEXIST
                | FOS_NOCHANGEDIR,
        )?;
        dialog.SetTitle(PCWSTR(wide(title).as_ptr()))?;
        dialog.SetOkButtonLabel(PCWSTR(wide(accept).as_ptr()))?;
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
        let selected = choose_folder(
            HWND(owner),
            unsafe { ffi_string(title)? },
            initial,
            unsafe { ffi_string(accept)? },
        )?;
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
