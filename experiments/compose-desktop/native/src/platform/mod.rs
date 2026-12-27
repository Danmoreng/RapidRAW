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

pub(crate) fn trash_photo(path: &std::path::Path) -> anyhow::Result<()> {
    anyhow::ensure!(
        path.is_absolute() && path.symlink_metadata()?.is_file(),
        "Only regular local photo files can be moved to the trash."
    );
    #[cfg(windows)]
    windows_dialogs::recycle(path)?;
    #[cfg(target_os = "linux")]
    {
        let status = std::process::Command::new("gio")
            .args(["trash", "--"])
            .arg(path)
            .output()?;
        anyhow::ensure!(
            status.status.success(),
            "Could not move the photo to the trash. {}",
            String::from_utf8_lossy(&status.stderr).trim()
        );
    }
    anyhow::ensure!(!path.try_exists()?, "The photo is still in its folder.");
    Ok(())
}
