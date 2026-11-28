use std::ffi::{c_int, c_void};
use std::{mem::size_of, ptr};

use anyhow::{Context, Result, ensure};
use windows::Win32::Foundation::{HWND, SetLastError, WIN32_ERROR};
use windows::Win32::Graphics::Gdi::{
    GetMonitorInfoW, MONITOR_DEFAULTTONEAREST, MONITORINFO, MonitorFromWindow,
};
use windows::Win32::UI::WindowsAndMessaging::{
    GWL_STYLE, GetWindowLongW, GetWindowPlacement, IsZoomed, SW_RESTORE, SWP_FRAMECHANGED,
    SWP_NOMOVE, SWP_NOOWNERZORDER, SWP_NOSIZE, SWP_NOZORDER, SetWindowLongW, SetWindowPlacement,
    SetWindowPos, ShowWindow, WINDOWPLACEMENT, WS_MAXIMIZE, WS_MINIMIZE, WS_OVERLAPPEDWINDOW,
    WS_POPUP,
};

use crate::raw::ffi_result;

pub(crate) struct WindowedState {
    window: HWND,
    style: u32,
    placement: WINDOWPLACEMENT,
}

impl WindowedState {
    fn set_style(&self, style: u32) -> Result<()> {
        unsafe {
            SetLastError(WIN32_ERROR(0));
            if SetWindowLongW(self.window, GWL_STYLE, style as i32) == 0 {
                let error = std::io::Error::last_os_error();
                if error.raw_os_error() != Some(0) {
                    return Err(error).context("Could not change the window frame");
                }
            }
        }
        Ok(())
    }

    fn restore(&self) -> Result<()> {
        // SetWindowPlacement restores the saved show state as well as the normal bounds.
        let style = self.set_style(self.style & !(WS_MAXIMIZE | WS_MINIMIZE).0);
        let placement = unsafe { SetWindowPlacement(self.window, &self.placement) };
        let frame = unsafe {
            SetWindowPos(
                self.window,
                None,
                0,
                0,
                0,
                0,
                SWP_FRAMECHANGED | SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOOWNERZORDER,
            )
        };
        style?;
        placement.context("Could not restore the window placement")?;
        frame.context("Could not restore the window frame")
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn photo_fullscreen_enter(window: *mut c_void) -> *mut WindowedState {
    ffi_result(ptr::null_mut(), || {
        ensure!(!window.is_null(), "Missing photo window");
        let window = HWND(window);
        let mut monitor = MONITORINFO {
            cbSize: size_of::<MONITORINFO>() as u32,
            ..Default::default()
        };
        let mut placement = WINDOWPLACEMENT {
            length: size_of::<WINDOWPLACEMENT>() as u32,
            ..Default::default()
        };
        unsafe {
            let display = MonitorFromWindow(window, MONITOR_DEFAULTTONEAREST);
            GetMonitorInfoW(display, &mut monitor)
                .ok()
                .context("Could not get the photo monitor bounds")?;
            GetWindowPlacement(window, &mut placement)
                .context("Could not save window placement")?;
        }
        let saved = WindowedState {
            window,
            style: unsafe { GetWindowLongW(window, GWL_STYLE) } as u32,
            placement,
        };
        ensure!(saved.style != 0, "Could not get the window frame");

        let rect = monitor.rcMonitor;
        let borderless =
            (saved.style & !(WS_OVERLAPPEDWINDOW | WS_MAXIMIZE | WS_MINIMIZE).0) | WS_POPUP.0;
        if unsafe { IsZoomed(window) }.as_bool() {
            let _ = unsafe { ShowWindow(window, SW_RESTORE) };
        }
        let enter = saved.set_style(borderless).and_then(|()| {
            unsafe {
                SetWindowPos(
                    window,
                    None,
                    rect.left,
                    rect.top,
                    rect.right - rect.left,
                    rect.bottom - rect.top,
                    SWP_FRAMECHANGED | SWP_NOZORDER | SWP_NOOWNERZORDER,
                )
            }
            .context("Could not size the fullscreen photo window")
        });
        if let Err(error) = enter {
            if let Err(restore_error) = saved.restore() {
                return Err(restore_error).context(error);
            }
            return Err(error);
        }
        Ok(Box::into_raw(Box::new(saved)))
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn photo_fullscreen_exit(state: *mut WindowedState) -> c_int {
    ffi_result(1, || {
        ensure!(!state.is_null(), "Missing saved window placement");
        let saved = unsafe { Box::from_raw(state) };
        saved.restore()?;
        Ok(0)
    })
}
