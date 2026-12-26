use std::{
    ffi::{c_char, c_int},
    fs::File,
    io::{BufReader, BufWriter, Read, Write},
    path::Path,
    ptr,
};

use anyhow::{Context, Result, bail, ensure};
use half::f16;
use rawler::rawsource::RawSource;
use serde::{Deserialize, Serialize};

use crate::{
    denoise::DenoisedFrame,
    lens::LensInspection,
    raw::{RawFrame, ffi_result, ffi_string, read_lens_metadata},
    renderer::SourceColor,
};

// Bump this when RAW development, BM3D output or the frame encoding changes.
const MAGIC: &[u8; 8] = b"RRFP16\0\x02";
const MAX_HEADER: usize = 16 * 1024;
const MAX_PIXELS: usize = 512 * 1024 * 1024 / size_of::<[f16; 4]>();

#[derive(Deserialize, Serialize)]
struct Header {
    width: u32,
    height: u32,
    metadata: Metadata,
}

#[derive(Deserialize, Serialize)]
enum Metadata {
    Raw {
        color: SourceColor,
        lens: LensInspection,
    },
    Bm3d {
        color: Option<SourceColor>,
        cpu_fallback: bool,
    },
}

fn read(path: &Path) -> Result<(Header, Vec<[f16; 4]>)> {
    let file = File::open(path)?;
    let length = file.metadata()?.len();
    let mut input = BufReader::new(file);
    let (decoded, header, count) = read_header(&mut input, length)?;
    let mut pixels = vec![[f16::ZERO; 4]; count];
    let bytes = bytemuck::cast_slice_mut(&mut pixels);
    input.read_exact(bytes)?;
    let mut checksum = [0; 32];
    input.read_exact(&mut checksum)?;
    ensure!(
        checksum == frame_hash(&header, bytes),
        "Preview cache checksum mismatch."
    );
    Ok((decoded, pixels))
}

fn read_header(input: &mut impl Read, length: u64) -> Result<(Header, Vec<u8>, usize)> {
    let mut magic = [0; MAGIC.len()];
    input.read_exact(&mut magic)?;
    ensure!(&magic == MAGIC, "Incompatible preview cache format.");
    let mut size = [0; 4];
    input.read_exact(&mut size)?;
    let header_size = u32::from_le_bytes(size) as usize;
    ensure!(
        header_size <= MAX_HEADER,
        "Invalid preview cache header size."
    );
    let mut header = vec![0; header_size];
    input.read_exact(&mut header)?;
    let decoded: Header = serde_json::from_slice(&header)?;
    let count = pixel_count(decoded.width, decoded.height)?;
    let byte_count = count * size_of::<[f16; 4]>();
    ensure!(
        length == (MAGIC.len() + size.len() + header_size + byte_count + 32) as u64,
        "Truncated or invalid preview cache length."
    );
    Ok((decoded, header, count))
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_cached_dimensions(path: *const c_char, output: *mut [u32; 2]) -> c_int {
    ffi_result(1, || {
        ensure!(!output.is_null(), "Missing RAW dimensions output.");
        let file = File::open(Path::new(unsafe { ffi_string(path)? }))?;
        let length = file.metadata()?.len();
        let (header, _, _) = read_header(&mut BufReader::new(file), length)?;
        ensure!(matches!(header.metadata, Metadata::Raw { .. }), "The cache file is not a RAW preview.");
        unsafe { *output = [header.width, header.height] };
        Ok(0)
    })
}

fn write(path: &Path, header: Header, pixels: &[[f16; 4]]) -> Result<()> {
    ensure!(
        pixel_count(header.width, header.height)? == pixels.len(),
        "Invalid preview cache frame length."
    );
    let header = serde_json::to_vec(&header)?;
    ensure!(
        header.len() <= MAX_HEADER,
        "Preview cache header is too large."
    );
    let parent = path.parent().context("Missing preview cache directory.")?;
    std::fs::create_dir_all(parent)?;
    let mut temporary = tempfile::Builder::new()
        .prefix("preview-")
        .suffix(".partial")
        .tempfile_in(parent)?;
    let bytes = bytemuck::cast_slice(pixels);
    {
        let mut output = BufWriter::new(temporary.as_file_mut());
        output.write_all(MAGIC)?;
        output.write_all(&(header.len() as u32).to_le_bytes())?;
        output.write_all(&header)?;
        output.write_all(bytes)?;
        output.write_all(&frame_hash(&header, bytes))?;
        output.flush()?;
    }
    temporary.persist(path)?;
    Ok(())
}

fn pixel_count(width: u32, height: u32) -> Result<usize> {
    let count = u64::from(width) * u64::from(height);
    ensure!(
        count > 0 && count <= MAX_PIXELS as u64,
        "Preview cache frame exceeds its size limit."
    );
    Ok(count as usize)
}

fn frame_hash(header: &[u8], bytes: &[u8]) -> [u8; 32] {
    let mut hash = blake3::Hasher::new();
    hash.update(header);
    hash.update(bytes);
    *hash.finalize().as_bytes()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_read_cached(path: *const c_char, source: *const c_char) -> *mut RawFrame {
    ffi_result(ptr::null_mut(), || {
        let (header, rgba) = read(Path::new(unsafe { ffi_string(path)? }))?;
        let Metadata::Raw { mut color, mut lens } = header.metadata else {
            bail!("Expected a cached RAW frame.");
        };
        // Older entries have the correct pixels but lack the macro lens profile.
        // Re-read the exposure metadata to recover aperture and focus distance.
        if lens.profile.is_none()
            && lens.macro_calibration_focal().is_some()
            && let Ok(source) = RawSource::new(Path::new(unsafe { ffi_string(source)? }))
            && let Ok((_, refreshed)) = read_lens_metadata(&source)
            && refreshed.profile.is_some()
        {
            color.lens = refreshed.profile;
            lens = refreshed;
        }
        Ok(Box::into_raw(Box::new(RawFrame {
            width: header.width,
            height: header.height,
            rgba,
            color,
            lens,
        })))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn raw_write_cached(path: *const c_char, frame: &RawFrame) -> c_int {
    ffi_result(1, || {
        let header = Header {
            width: frame.width,
            height: frame.height,
            metadata: Metadata::Raw {
                color: frame.color,
                lens: frame.lens.clone(),
            },
        };
        write(Path::new(unsafe { ffi_string(path)? }), header, &frame.rgba)?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn bm3d_read_cached(
    path: *const c_char,
    cpu_fallback: &mut c_int,
) -> *mut DenoisedFrame {
    ffi_result(ptr::null_mut(), || {
        let (header, rgba) = read(Path::new(unsafe { ffi_string(path)? }))?;
        let Metadata::Bm3d {
            color,
            cpu_fallback: fallback,
        } = header.metadata
        else {
            bail!("Expected a cached BM3D frame.");
        };
        *cpu_fallback = i32::from(fallback);
        Ok(Box::into_raw(Box::new(DenoisedFrame {
            photo_source: false,
            width: header.width,
            height: header.height,
            rgba,
            color,
        })))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn bm3d_write_cached(
    path: *const c_char,
    frame: &DenoisedFrame,
    cpu_fallback: c_int,
) -> c_int {
    ffi_result(1, || {
        let header = Header {
            width: frame.width,
            height: frame.height,
            metadata: Metadata::Bm3d {
                color: frame.color,
                cpu_fallback: cpu_fallback != 0,
            },
        };
        write(Path::new(unsafe { ffi_string(path)? }), header, &frame.rgba)?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
extern "C" fn bm3d_frame_bytes(frame: &DenoisedFrame) -> u64 {
    (frame.rgba.len() * size_of::<[f16; 4]>()) as u64
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stored_frame_preserves_half_bits_and_rejects_damage() -> Result<()> {
        let directory = tempfile::tempdir()?;
        let path = directory.path().join("frame.f16");
        let pixel = [0x3555, 0x3c02, 0x0001, 0x3c00].map(f16::from_bits);
        let pixels = [pixel; 6];
        write(
            &path,
            Header {
                width: 2,
                height: 3,
                metadata: Metadata::Bm3d {
                    color: None,
                    cpu_fallback: true,
                },
            },
            &pixels,
        )?;
        let (header, restored) = read(&path)?;
        assert_eq!([header.width, header.height], [2, 3]);
        assert!(matches!(
            header.metadata,
            Metadata::Bm3d {
                color: None,
                cpu_fallback: true
            }
        ));
        assert_eq!(
            bytemuck::cast_slice::<_, u16>(&restored),
            bytemuck::cast_slice::<_, u16>(&pixels)
        );

        let mut damaged = std::fs::read(&path)?;
        let header_start = MAGIC.len() + 4;
        let header_size = u32::from_le_bytes(damaged[MAGIC.len()..header_start].try_into()?) as usize;
        damaged[header_start + header_size] ^= 1;
        std::fs::write(&path, &damaged)?;
        assert!(read(&path).is_err());
        std::fs::write(&path, &damaged[..damaged.len() - 1])?;
        assert!(read(&path).is_err());
        Ok(())
    }
}
