#[cfg(target_os = "linux")]
mod x11;
#[cfg(target_os = "linux")]
pub(crate) use x11::{NAME, PreviewWindow};

#[cfg(windows)]
mod windows;
#[cfg(windows)]
pub(crate) use windows::{NAME, PreviewWindow};
#[cfg(windows)]
mod windows_dialogs;
