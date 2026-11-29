use std::{
    collections::VecDeque,
    ffi::{c_char, c_int},
    fmt,
    fs::{self, File},
    io::{self, BufReader, Cursor, Read, Write},
    path::{Path, PathBuf},
    ptr,
    sync::{Arc, Mutex},
};

use anyhow::{Context, Result, ensure};
use half::f16;
use serde::{Deserialize, Serialize};

use crate::raw::{ffi_result, ffi_string};
use crate::render::lut_table::{Lut, parse_cube, parse_hald};

const MAX_EDGE: u32 = 129;
const MAX_SOURCE_BYTES: u64 = 128 * 1024 * 1024;
const MAX_CACHE_BYTES: usize = 64 * 1024 * 1024;
const MAGIC: &[u8; 8] = b"RRLUT\0\x01\0";
const PAYLOAD_HEADER: usize = 28;
const NAME_BYTES: usize = 512;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(try_from = "String", into = "String")]
pub(crate) struct LutId(pub [u16; 8]);

impl LutId {
    fn of(payload: &[u8]) -> Self {
        let hash = blake3::hash(payload);
        Self(std::array::from_fn(|index| {
            let start = index * 2;
            u16::from_be_bytes([hash.as_bytes()[start], hash.as_bytes()[start + 1]])
        }))
    }

    fn from_wire(words: &[f32]) -> Result<Option<Self>> {
        let mut id = [0; 8];
        for (out, value) in id.iter_mut().zip(words) {
            ensure!(
                (0.0..=f32::from(u16::MAX)).contains(value) && value.fract() == 0.0,
                "Invalid LUT identifier."
            );
            *out = *value as u16;
        }
        Ok((id != [0; 8]).then_some(Self(id)))
    }
}

impl fmt::Display for LutId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        for value in self.0 {
            write!(f, "{value:04x}")?;
        }
        Ok(())
    }
}

impl TryFrom<String> for LutId {
    type Error = anyhow::Error;

    fn try_from(value: String) -> Result<Self> {
        ensure!(
            value.len() == 32 && value.bytes().all(|byte| byte.is_ascii_hexdigit()),
            "Invalid LUT identifier."
        );
        let mut words = [0; 8];
        for (index, word) in words.iter_mut().enumerate() {
            let start = index * 4;
            *word = u16::from_str_radix(&value[start..start + 4], 16)?;
        }
        ensure!(words != [0; 8], "Invalid LUT identifier.");
        Ok(Self(words))
    }
}

impl From<LutId> for String {
    fn from(id: LutId) -> Self {
        id.to_string()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct ColorLut {
    pub asset: Option<LutId>,
    pub intensity: f32,
    pub scene_referred: bool,
}

impl Default for ColorLut {
    fn default() -> Self {
        Self {
            asset: None,
            intensity: 100.0,
            scene_referred: false,
        }
    }
}

impl ColorLut {
    pub const WORDS: usize = 10;

    pub fn is_default(&self) -> bool {
        *self == Self::default()
    }

    pub fn wire(self) -> [f32; Self::WORDS] {
        let mut words = [0.0; Self::WORDS];
        if let Some(asset) = self.asset {
            words[..8].copy_from_slice(&asset.0.map(f32::from));
        }
        words[8] = self.intensity;
        words[9] = f32::from(u8::from(self.scene_referred));
        words
    }

    pub fn from_wire(words: &[f32]) -> Result<Self> {
        ensure!(matches!(words[9], 0.0 | 1.0), "Unknown LUT input encoding.");
        Ok(Self {
            asset: LutId::from_wire(&words[..8])?,
            intensity: words[8].clamp(0.0, 100.0),
            scene_referred: words[9] == 1.0,
        })
    }

    pub fn active(self) -> Option<LutId> {
        self.asset.filter(|_| self.intensity > 0.0)
    }

    pub fn prepare(self, store: Option<&SharedLuts>) -> Result<Option<Arc<LutAsset>>> {
        self.active()
            .map(|id| {
                store
                    .context("The LUT library is unavailable.")?
                    .prepare(id)
            })
            .transpose()
    }
}

#[derive(Clone, Copy)]
pub(crate) struct LutDomain {
    pub min: [f32; 3],
    pub inverse_range: [f32; 3],
}

impl Default for LutDomain {
    fn default() -> Self {
        Self {
            min: [0.0; 3],
            inverse_range: [1.0; 3],
        }
    }
}

pub(crate) struct LutAsset {
    pub edge: u32,
    pub domain: LutDomain,
    pub rgba: Vec<[f16; 4]>,
}

struct RegisteredLut {
    id: LutId,
    asset: Arc<LutAsset>,
}

pub(crate) struct LutStore {
    directory: PathBuf,
    cache: Mutex<VecDeque<RegisteredLut>>,
}

pub(crate) type SharedLuts = Arc<LutStore>;

impl LutStore {
    pub fn new(directory: PathBuf) -> Self {
        Self { directory, cache: Mutex::new(VecDeque::new()) }
    }

    fn path(&self, id: LutId) -> PathBuf {
        self.directory.join(format!("{id}.rrlut"))
    }

    pub fn lookup(&self, id: LutId) -> Option<Arc<LutAsset>> {
        let mut cache = self.cache.lock().ok()?;
        let index = cache.iter().position(|entry| entry.id == id)?;
        let entry = cache.remove(index)?;
        let asset = Arc::clone(&entry.asset);
        cache.push_back(entry);
        Some(asset)
    }

    fn insert(&self, id: LutId, asset: LutAsset) -> Result<Arc<LutAsset>> {
        let mut cache = self
            .cache
            .lock()
            .map_err(|_| anyhow::anyhow!("LUT cache is unavailable."))?;
        if let Some(entry) = cache.iter().find(|entry| entry.id == id) {
            return Ok(Arc::clone(&entry.asset));
        }
        let asset = Arc::new(asset);
        cache.push_back(RegisteredLut {
            id,
            asset: Arc::clone(&asset),
        });
        let mut bytes = cache
            .iter()
            .map(|entry| entry.asset.rgba.len() * size_of::<[f16; 4]>())
            .sum::<usize>();
        while bytes > MAX_CACHE_BYTES {
            let Some(index) = cache
                .iter()
                .position(|entry| Arc::strong_count(&entry.asset) == 1)
            else {
                break;
            };
            let removed = cache.remove(index).expect("LUT cache entry");
            bytes -= removed.asset.rgba.len() * size_of::<[f16; 4]>();
        }
        Ok(asset)
    }

    pub fn prepare(&self, id: LutId) -> Result<Arc<LutAsset>> {
        if let Some(asset) = self.lookup(id) {
            return Ok(asset);
        }
        self.insert(id, read_archive(&self.path(id), id)?)
    }

    pub fn import(&self, path: &Path) -> Result<LutId> {
        let filename = path
            .file_name()
            .and_then(|name| name.to_str())
            .unwrap_or("LUT");
        let end = filename.floor_char_boundary(filename.len().min(NAME_BYTES - 1));
        let name = &filename[..end];
        ensure!(
            !name.is_empty() && !name.as_bytes().contains(&0),
            "Invalid LUT filename."
        );
        let (table, domain) = read_source(path)?;
        let rgba = table_rgba(&table)?;
        let asset = LutAsset {
            edge: table.size,
            domain,
            rgba,
        };
        let payload = asset_payload(&asset);
        let id = LutId::of(&payload);
        let destination = self.path(id);
        if destination.is_file() {
            self.prepare(id)?;
            return Ok(id);
        }
        fs::create_dir_all(&self.directory)?;
        let mut file = tempfile::NamedTempFile::new_in(&self.directory)?;
        file.write_all(MAGIC)?;
        file.write_all(&(name.len() as u16).to_le_bytes())?;
        file.write_all(name.as_bytes())?;
        file.write_all(&payload)?;
        file.as_file().sync_all()?;
        if let Err(failure) = file.persist_noclobber(&destination) {
            if failure.error.kind() != io::ErrorKind::AlreadyExists {
                return Err(failure.into());
            }
        }
        #[cfg(unix)]
        File::open(&self.directory)?.sync_all()?;
        self.insert(id, asset)?;
        Ok(id)
    }
}

pub(crate) fn validate_archive(path: &Path, id: LutId) -> Result<()> {
    read_archive(path, id).map(drop)
}

fn read_archive(path: &Path, id: LutId) -> Result<LutAsset> {
    let bytes = read_bounded(path, MAX_SOURCE_BYTES).context("The saved LUT is unavailable.")?;
    let (name_end, _) = archive_name(&bytes)?;
    let payload = &bytes[name_end..];
    ensure!(
        LutId::of(payload) == id,
        "The saved LUT content does not match its identifier."
    );
    asset_from_payload(payload)
}

fn read_bounded(path: &Path, max: u64) -> Result<Vec<u8>> {
    let mut bytes = Vec::new();
    File::open(path)?.take(max + 1).read_to_end(&mut bytes)?;
    ensure!(bytes.len() as u64 <= max, "The LUT file is too large.");
    Ok(bytes)
}

fn archive_name(bytes: &[u8]) -> Result<(usize, &str)> {
    ensure!(
        bytes.starts_with(MAGIC) && bytes.len() >= 10,
        "Invalid saved LUT."
    );
    let len = usize::from(u16::from_le_bytes([bytes[8], bytes[9]]));
    ensure!(
        len > 0 && len < NAME_BYTES && bytes.len() >= 10 + len,
        "Invalid saved LUT name."
    );
    let end = 10 + len;
    let name = std::str::from_utf8(&bytes[10..end])?;
    ensure!(!name.as_bytes().contains(&0), "Invalid saved LUT name.");
    Ok((end, name))
}

fn table_rgba(lut: &Lut) -> Result<Vec<[f16; 4]>> {
    ensure!(
        (2..=MAX_EDGE).contains(&lut.size),
        "The LUT must be a 3D table with between 2 and {MAX_EDGE} samples per axis."
    );
    ensure!(
        lut.data.len() == (lut.size as usize).pow(3) * 3,
        "Invalid LUT data length."
    );
    ensure!(
        lut.data.iter().all(|v| v.is_finite() && v.abs() < 65504.0),
        "The LUT contains invalid color values."
    );
    Ok(lut
        .data
        .chunks_exact(3)
        .map(|rgb| {
            [
                f16::from_f32(rgb[0]),
                f16::from_f32(rgb[1]),
                f16::from_f32(rgb[2]),
                f16::ONE,
            ]
        })
        .collect())
}

fn asset_payload(asset: &LutAsset) -> Vec<u8> {
    let mut payload = Vec::with_capacity(PAYLOAD_HEADER + asset.rgba.len() * size_of::<[f16; 4]>());
    payload.extend_from_slice(&asset.edge.to_le_bytes());
    for value in asset
        .domain
        .min
        .into_iter()
        .chain(asset.domain.inverse_range)
    {
        payload.extend_from_slice(&value.to_le_bytes());
    }
    for pixel in &asset.rgba {
        for value in pixel {
            payload.extend_from_slice(&value.to_le_bytes());
        }
    }
    payload
}

fn asset_from_payload(bytes: &[u8]) -> Result<LutAsset> {
    ensure!(bytes.len() >= PAYLOAD_HEADER, "Invalid saved LUT data.");
    let edge = u32::from_le_bytes(bytes[..4].try_into().unwrap());
    ensure!((2..=MAX_EDGE).contains(&edge), "Invalid saved LUT size.");
    let edge = edge as usize;
    ensure!(
        bytes.len() == PAYLOAD_HEADER + edge.pow(3) * 8,
        "Invalid saved LUT length."
    );
    let values: [f32; 6] = std::array::from_fn(|i| {
        let start = 4 + i * 4;
        f32::from_le_bytes(bytes[start..start + 4].try_into().unwrap())
    });
    let [low_r, low_g, low_b, scale_r, scale_g, scale_b] = values;
    ensure!(
        values.iter().all(|value| value.is_finite())
            && values[3..].iter().all(|value| *value > 0.0),
        "Invalid saved LUT input range."
    );
    let rgba: Vec<_> = bytes[PAYLOAD_HEADER..]
        .chunks_exact(8)
        .map(|pixel| std::array::from_fn(|i| f16::from_le_bytes([pixel[i * 2], pixel[i * 2 + 1]])))
        .collect();
    ensure!(
        rgba.iter().flatten().all(|value| value.is_finite()),
        "Invalid saved LUT colors."
    );
    let domain = LutDomain {
        min: [low_r, low_g, low_b],
        inverse_range: [scale_r, scale_g, scale_b],
    };
    Ok(LutAsset {
        edge: edge as u32,
        domain,
        rgba,
    })
}

fn cube_domain(text: &str) -> Result<LutDomain> {
    let mut min = [0.0f32; 3];
    let mut max = [1.0f32; 3];
    for line in text.lines() {
        let mut words = line
            .split('#')
            .next()
            .unwrap_or_default()
            .split_whitespace();
        let Some(heading) = words.next() else {
            continue;
        };
        match heading.to_ascii_uppercase().as_str() {
            "LUT_1D_SIZE" => {
                anyhow::bail!("This .cube contains a 1D shaper. A 3D-only LUT is required.")
            }
            "DOMAIN_MIN" | "DOMAIN_MAX" => {
                let target = if heading.eq_ignore_ascii_case("DOMAIN_MIN") {
                    &mut min
                } else {
                    &mut max
                };
                for value in target {
                    *value = words
                        .next()
                        .context("Incomplete .cube input range.")?
                        .parse()?;
                }
            }
            "LUT_3D_INPUT_RANGE" => {
                min = [words
                    .next()
                    .context("Missing .cube range minimum.")?
                    .parse()?; 3];
                max = [words
                    .next()
                    .context("Missing .cube range maximum.")?
                    .parse()?; 3];
            }
            _ => {}
        }
    }
    let inverse_range = std::array::from_fn(|i| 1.0 / (max[i] - min[i]));
    ensure!(
        min.iter().chain(&max).all(|v| v.is_finite())
            && inverse_range
                .iter()
                .all(|range| range.is_finite() && *range > 0.0),
        "Invalid .cube input range."
    );
    Ok(LutDomain { min, inverse_range })
}

fn read_source(path: &Path) -> Result<(Lut, LutDomain)> {
    let extension = path
        .extension()
        .and_then(|suffix| suffix.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    let bytes = read_bounded(path, MAX_SOURCE_BYTES).context("Could not read LUT file.")?;
    let (table, domain) = match extension.as_str() {
        "cube" => {
            let text = std::str::from_utf8(&bytes)?.trim_start_matches('\u{feff}');
            (
                parse_cube(BufReader::new(text.as_bytes()), true)?,
                cube_domain(text)?,
            )
        }
        "3dl" => (
            read_discreet(std::str::from_utf8(&bytes)?)?,
            LutDomain::default(),
        ),
        "png" | "jpg" | "jpeg" | "tiff" | "tif" => {
            let mut reader = image::ImageReader::new(Cursor::new(bytes)).with_guessed_format()?;
            let mut limits = image::Limits::default();
            limits.max_image_width = Some(4096);
            limits.max_image_height = Some(4096);
            limits.max_alloc = Some(128 * 1024 * 1024);
            reader.limits(limits);
            (parse_hald(reader.decode()?)?, LutDomain::default())
        }
        _ => anyhow::bail!("Choose a .cube, .3dl or HALD image file."),
    };
    Ok((table, domain))
}

fn read_discreet(text: &str) -> Result<Lut> {
    let mut triplets = Vec::new();
    let mut depth = None;
    let mut shaper = None;
    for line in text.trim_start_matches('\u{feff}').lines() {
        let fields: Vec<_> = line
            .split('#')
            .next()
            .unwrap_or_default()
            .split_whitespace()
            .collect();
        let Some(heading) = fields.first() else {
            continue;
        };
        if heading.eq_ignore_ascii_case("Mesh") {
            let output: u32 = fields
                .get(2)
                .context("Incomplete .3dl Mesh header.")?
                .parse()?;
            ensure!((1..=16).contains(&output), "Invalid .3dl output bit depth.");
            depth = Some(output);
            continue;
        }
        if heading.parse::<f32>().is_err() {
            continue;
        }
        if fields.len() > 3 && triplets.is_empty() {
            ensure!(shaper.is_none(), "Unexpected .3dl shaper data.");
            let values: Vec<f32> = fields
                .iter()
                .map(|word| word.parse())
                .collect::<Result<_, _>>()?;
            shaper = Some(values);
            continue;
        }
        ensure!(
            fields.len() == 3,
            "Expected three color values in .3dl table."
        );
        triplets.push([
            fields[0].parse::<f32>()?,
            fields[1].parse()?,
            fields[2].parse()?,
        ]);
    }
    let edge = (triplets.len() as f64).cbrt().round() as usize;
    ensure!(
        (2..=MAX_EDGE as usize).contains(&edge) && edge.pow(3) == triplets.len(),
        "Invalid .3dl table size."
    );
    if let Some(shaper) = shaper {
        let max = *shaper.last().unwrap();
        let linear = shaper.len() == edge
            && max.is_finite()
            && max > 0.0
            && shaper
                .iter()
                .enumerate()
                .all(|(i, value)| (*value - max * i as f32 / (edge - 1) as f32).abs() <= 2.0);
        ensure!(linear, "This .3dl contains a nonlinear 1D shaper.");
    }
    let maximum = triplets.iter().flatten().copied().fold(0.0f32, f32::max);
    // Mesh declares the depth. Older files omit it, so pick a common depth from their range.
    let depth = depth.or(if maximum > 1.0 {
        Some(match maximum {
            ..=511.0 => 8,
            ..=2047.0 => 10,
            ..=8191.0 => 12,
            _ => 16,
        })
    } else {
        None
    });
    let scale = depth.map_or(1.0, |bits| ((1u32 << bits) - 1) as f32);
    // Discreet files index blue fastest. The GPU table indexes red fastest.
    let mut data = Vec::with_capacity(triplets.len() * 3);
    for b in 0..edge {
        for g in 0..edge {
            for r in 0..edge {
                data.extend(triplets[(r * edge + g) * edge + b].map(|value| value / scale));
            }
        }
    }
    Ok(Lut {
        size: edge as u32,
        data,
    })
}

pub(crate) unsafe fn clone_luts(handle: *const SharedLuts) -> Option<SharedLuts> {
    unsafe { handle.as_ref() }.cloned()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn lut_store_create(directory: *const c_char) -> *mut SharedLuts {
    ffi_result(ptr::null_mut(), || {
        let directory = PathBuf::from(unsafe { ffi_string(directory)? });
        let store = Arc::new(LutStore::new(directory));
        Ok(Box::into_raw(Box::new(store)))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn lut_store_destroy(store: *mut SharedLuts) {
    if !store.is_null() {
        drop(unsafe { Box::from_raw(store) });
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn lut_import(
    store: *const SharedLuts,
    path: *const c_char,
    id: *mut [u16; 8],
) -> c_int {
    ffi_result(1, || {
        let store = unsafe { store.as_ref() }.context("The LUT library is unavailable.")?;
        let id = unsafe { id.as_mut() }.context("Missing LUT import output.")?;
        *id = store.import(Path::new(unsafe { ffi_string(path)? }))?.0;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn lut_prepare(store: *const SharedLuts, id: *const c_char) -> c_int {
    ffi_result(1, || {
        let store = unsafe { store.as_ref() }.context("The LUT library is unavailable.")?;
        store.prepare(LutId::try_from(unsafe { ffi_string(id)? }.to_owned())?)?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn lut_name(
    store: *const SharedLuts,
    id: *const c_char,
    out: *mut [u8; NAME_BYTES],
) -> c_int {
    ffi_result(1, || {
        let store = unsafe { store.as_ref() }.context("The LUT library is unavailable.")?;
        let out = unsafe { out.as_mut() }.context("Missing LUT name output.")?;
        let id = LutId::try_from(unsafe { ffi_string(id)? }.to_owned())?;
        let mut header = Vec::new();
        File::open(store.path(id))?
            .take((NAME_BYTES + 10) as u64)
            .read_to_end(&mut header)?;
        let (_, name) = archive_name(&header)?;
        *out = [0; NAME_BYTES];
        out[..name.len()].copy_from_slice(name.as_bytes());
        Ok(0)
    })
}
