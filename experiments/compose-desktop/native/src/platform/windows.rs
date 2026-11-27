use std::ffi::{OsString, c_void};
use std::num::NonZeroIsize;
use std::os::windows::ffi::OsStringExt;
use std::path::PathBuf;

use anyhow::{Context, Result, ensure};
use raw_window_handle::{
    RawDisplayHandle, RawWindowHandle, Win32WindowHandle, WindowsDisplayHandle,
};
use windows::Win32::Foundation::HWND;
use windows::Win32::Graphics::Gdi::{
    CreateDCW, DeleteDC, GetMonitorInfoW, MONITOR_DEFAULTTONEAREST, MONITORINFO, MONITORINFOEXW,
    MonitorFromWindow,
};
use windows::Win32::UI::ColorSystem::GetICMProfileW;
use windows::Win32::UI::WindowsAndMessaging::{GWLP_HINSTANCE, GetWindowLongPtrW, IsWindow};
use windows::core::{PCWSTR, PWSTR};

pub(crate) const NAME: &str = "Win32";

pub(crate) struct PreviewWindow(Win32WindowHandle);

impl PreviewWindow {
    pub(crate) fn new(window: *mut c_void, _clip: *mut c_void) -> Result<Self> {
        let hwnd =
            NonZeroIsize::new(window as isize).context("The Windows preview window is missing.")?;
        let window = HWND(window);
        ensure!(
            unsafe { IsWindow(Some(window)) }.as_bool(),
            "The Windows preview window is unavailable."
        );
        let mut handle = Win32WindowHandle::new(hwnd);
        let instance = unsafe { GetWindowLongPtrW(window, GWLP_HINSTANCE) };
        handle.hinstance = Some(
            NonZeroIsize::new(instance).context("Could not find the Windows preview module.")?,
        );
        Ok(Self(handle))
    }

    pub(crate) unsafe fn surface(
        &self,
        instance: &wgpu::Instance,
    ) -> Result<wgpu::Surface<'static>> {
        Ok(unsafe {
            instance.create_surface_unsafe(wgpu::SurfaceTargetUnsafe::RawHandle {
                raw_display_handle: Some(RawDisplayHandle::Windows(WindowsDisplayHandle::new())),
                raw_window_handle: RawWindowHandle::Win32(self.0),
            })
        }?)
    }

    pub(crate) fn monitor_profile(&self) -> Option<Vec<u8>> {
        let window = HWND(self.0.hwnd.get() as *mut c_void);
        let monitor = unsafe { MonitorFromWindow(window, MONITOR_DEFAULTTONEAREST) };
        if monitor.is_invalid() {
            return None;
        }
        let mut info = MONITORINFOEXW::default();
        info.monitorInfo.cbSize = size_of::<MONITORINFOEXW>() as u32;
        let details = std::ptr::from_mut(&mut info).cast::<MONITORINFO>();
        if !unsafe { GetMonitorInfoW(monitor, details) }.as_bool() {
            return None;
        }
        let device = PCWSTR(info.szDevice.as_ptr());
        let dc = unsafe { CreateDCW(device, device, PCWSTR::null(), None) };
        if dc.is_invalid() {
            return None;
        }
        let mut units = [0u16; 1024];
        let mut length = units.len() as u32;
        let found = unsafe { GetICMProfileW(dc, &mut length, Some(PWSTR(units.as_mut_ptr()))) };
        let _ = unsafe { DeleteDC(dc) };
        if !found.as_bool() {
            return None;
        }
        let end = units
            .iter()
            .position(|unit| *unit == 0)
            .filter(|end| *end > 0)?;
        std::fs::read(PathBuf::from(OsString::from_wide(&units[..end]))).ok()
    }
}
