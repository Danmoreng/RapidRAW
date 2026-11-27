use std::ffi::{c_char, c_int, c_long, c_uchar, c_ulong, c_void};
use std::ptr::{self, NonNull};

use anyhow::{Context, Result, ensure};
use raw_window_handle::{RawDisplayHandle, RawWindowHandle, XlibDisplayHandle, XlibWindowHandle};

pub(crate) const NAME: &str = "X11";

#[link(name = "X11")]
unsafe extern "C" {
    fn XOpenDisplay(name: *const c_char) -> *mut c_void;
    fn XDefaultScreen(display: *mut c_void) -> c_int;
    fn XCloseDisplay(display: *mut c_void) -> c_int;
    fn XSetWindowBackground(display: *mut c_void, window: c_ulong, pixel: c_ulong) -> c_int;
    fn XFlush(display: *mut c_void) -> c_int;
    fn XDefaultRootWindow(display: *mut c_void) -> c_ulong;
    fn XInternAtom(display: *mut c_void, name: *const c_char, only_if_exists: c_int) -> c_ulong;
    fn XGetWindowProperty(
        display: *mut c_void,
        window: c_ulong,
        property: c_ulong,
        offset: c_long,
        length: c_long,
        delete: c_int,
        requested_type: c_ulong,
        actual_type: *mut c_ulong,
        format: *mut c_int,
        count: *mut c_ulong,
        bytes_after: *mut c_ulong,
        value: *mut *mut c_uchar,
    ) -> c_int;
    fn XFree(ptr: *mut c_void) -> c_int;
}

pub(crate) struct PreviewWindow {
    display: NonNull<c_void>,
    window: c_ulong,
}

impl PreviewWindow {
    pub(crate) fn new(window: *mut c_void, clip: *mut c_void) -> Result<Self> {
        ensure!(!window.is_null(), "The X11 preview window is missing.");
        let display = NonNull::new(unsafe { XOpenDisplay(ptr::null()) })
            .context("Could not open the X11 display.")?;
        let window = window as usize as c_ulong;
        let clip = clip as usize as c_ulong;
        // Keep both native backgrounds in agreement with the cleared swapchain.
        unsafe {
            for child in [window, clip].into_iter().filter(|child| *child != 0) {
                XSetWindowBackground(display.as_ptr(), child, 0x232323);
            }
            XFlush(display.as_ptr());
        }
        Ok(Self { display, window })
    }

    pub(crate) unsafe fn surface(
        &self,
        instance: &wgpu::Instance,
    ) -> Result<wgpu::Surface<'static>> {
        let screen = unsafe { XDefaultScreen(self.display.as_ptr()) };
        Ok(unsafe {
            instance.create_surface_unsafe(wgpu::SurfaceTargetUnsafe::RawHandle {
                raw_display_handle: Some(RawDisplayHandle::Xlib(XlibDisplayHandle::new(
                    Some(self.display),
                    screen,
                ))),
                raw_window_handle: RawWindowHandle::Xlib(XlibWindowHandle::new(self.window)),
            })
        }?)
    }

    pub(crate) fn monitor_profile(&self) -> Option<Vec<u8>> {
        let display = self.display.as_ptr();
        unsafe {
            let property = XInternAtom(display, c"_ICC_PROFILE".as_ptr(), 1);
            if property == 0 {
                return None;
            }
            let mut actual_type = 0;
            let mut format = 0;
            let mut count = 0;
            let mut remaining = 0;
            let mut bytes = ptr::null_mut();
            let status = XGetWindowProperty(
                display,
                XDefaultRootWindow(display),
                property,
                0,
                4 * 1024 * 1024,
                0,
                0,
                &mut actual_type,
                &mut format,
                &mut count,
                &mut remaining,
                &mut bytes,
            );
            if bytes.is_null() {
                return None;
            }
            let result =
                (status == 0 && actual_type != 0 && format == 8 && count > 0 && remaining == 0)
                    .then(|| std::slice::from_raw_parts(bytes, count as usize).to_vec());
            XFree(bytes.cast());
            result
        }
    }
}

impl Drop for PreviewWindow {
    fn drop(&mut self) {
        unsafe { XCloseDisplay(self.display.as_ptr()) };
    }
}
