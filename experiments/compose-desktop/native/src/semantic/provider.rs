use std::{
    fs,
    path::{Path, PathBuf},
    sync::{
        Mutex,
        atomic::{AtomicU64, Ordering},
    },
};

use anyhow::{Context, Result, anyhow, ensure};
use ort::{
    AsPointer,
    device::HardwareDevice,
    environment::Environment,
    memory::DeviceType,
    session::{Session, builder::SessionBuilder},
};
use serde::{Deserialize, Serialize};

use super::assets::ModelAssets;

static RUNTIME: Mutex<Option<Runtime>> = Mutex::new(None);
static PROFILING_SEQUENCE: AtomicU64 = AtomicU64::new(0);
const WEBGPU_EP: &str = "WebGpuExecutionProvider";

struct Runtime {
    path: PathBuf,
    environment: Environment,
    webgpu: Option<PathBuf>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum Preference {
    #[default]
    Auto,
    Cpu,
    WebGpu,
    DirectMl,
}

#[derive(Default, Deserialize)]
#[serde(default)]
pub(super) struct Options {
    pub requested: Preference,
    webgpu_library: Option<PathBuf>,
    device_id: Option<u32>,
    profile_directory: Option<PathBuf>,
}

impl Options {
    pub fn cpu() -> Self {
        Self {
            requested: Preference::Cpu,
            ..Self::default()
        }
    }
}

#[derive(Serialize)]
pub(super) struct Status {
    pub requested: Preference,
    pub active: Preference,
    pub device: Option<String>,
    pub fallback: Option<String>,
}

pub(super) struct Sessions {
    pub text: Session,
    pub vision: Session,
    profiling: bool,
}

impl Drop for Sessions {
    fn drop(&mut self) {
        if self.profiling {
            for session in [&mut self.text, &mut self.vision] {
                if let Ok(path) = session.end_profiling() {
                    eprintln!("RapidRAW inference profile: {path}");
                }
            }
        }
    }
}

pub(super) struct Provider {
    environment: Environment,
    profile_directory: Option<PathBuf>,
    pub status: Status,
}

enum DeviceChoice {
    Cpu,
    WebGpu {
        vendor: u32,
        id: u32,
    },
    #[cfg(windows)]
    DirectMl(Option<i32>),
}

impl Provider {
    pub fn activate(
        runtime: &Path,
        options: Options,
        assets: &ModelAssets,
    ) -> Result<(Self, Sessions)> {
        let environment = environment(runtime)?;
        let profile_directory = options
            .profile_directory
            .as_deref()
            .map(|path| -> Result<PathBuf> {
                fs::create_dir_all(path)
                    .context("Could not create inference profiling directory.")?;
                Ok(path.canonicalize()?)
            })
            .transpose()?;
        let mut provider = Self {
            environment,
            profile_directory,
            status: Status {
                requested: options.requested,
                active: Preference::Cpu,
                device: None,
                fallback: None,
            },
        };
        let sessions = match provider.choose(options) {
            Ok((DeviceChoice::Cpu, _)) => provider.cpu(assets)?,
            Ok((gpu, name)) => match provider.sessions(assets, &gpu) {
                Ok(sessions) => {
                    provider.status.active = match gpu {
                        DeviceChoice::WebGpu { .. } => Preference::WebGpu,
                        #[cfg(windows)]
                        DeviceChoice::DirectMl(_) => Preference::DirectMl,
                        DeviceChoice::Cpu => unreachable!(),
                    };
                    provider.status.device = Some(name);
                    sessions
                }
                Err(error) => provider.fallback(
                    assets,
                    format!("Could not initialize GPU inference: {error:#}"),
                )?,
            },
            Err(error) => provider.fallback(assets, format!("{error:#}"))?,
        };
        Ok((provider, sessions))
    }

    pub fn cpu(&self, assets: &ModelAssets) -> Result<Sessions> {
        self.sessions(assets, &DeviceChoice::Cpu)
    }

    pub fn fallback(&mut self, assets: &ModelAssets, reason: String) -> Result<Sessions> {
        self.status = Status {
            requested: self.status.requested,
            active: Preference::Cpu,
            device: None,
            fallback: Some(reason),
        };
        self.cpu(assets)
            .context("CPU fallback could not initialize.")
    }

    fn choose(&self, options: Options) -> Result<(DeviceChoice, String)> {
        match options.requested {
            Preference::Cpu => Ok((DeviceChoice::Cpu, String::new())),
            Preference::Auto if !cfg!(target_os = "linux") || options.webgpu_library.is_none() => {
                Ok((DeviceChoice::Cpu, String::new()))
            }
            Preference::Auto | Preference::WebGpu => {
                ensure!(
                    cfg!(target_os = "linux"),
                    "Native WebGPU is unavailable on this platform."
                );
                let path = options
                    .webgpu_library
                    .as_deref()
                    .context("The optional WebGPU library is unavailable.")?;
                register_webgpu(&self.environment, path)?;
                let mut candidates = self.environment.devices().filter(|device| {
                    device.ep().ok() == Some(WEBGPU_EP)
                        && device.hardware_device().ty() == DeviceType::GPU
                        && options
                            .device_id
                            .is_none_or(|id| device.hardware_device().id() == id)
                });
                let selected = if options.requested == Preference::Auto {
                    let qualified = candidates.find(|device| {
                        let hardware = device.hardware_device();
                        // The RTX 5080 Laptop GPU is the first profiled Linux adapter.
                        hardware.id() == 0x2c59 && vendor_id(&hardware) == 0x10de
                    });
                    if let Some(device) = qualified {
                        device
                    } else {
                        return Ok((DeviceChoice::Cpu, String::new()));
                    }
                } else {
                    candidates
                        .max_by_key(|device| vendor_id(&device.hardware_device()) == 0x10de)
                        .context("No matching WebGPU adapter was found.")?
                };
                let hardware = selected.hardware_device();
                let vendor = vendor_id(&hardware);
                let id = hardware.id();
                let name = match vendor {
                    0x10de => "NVIDIA",
                    0x1002 => "AMD",
                    0x8086 => "Intel",
                    _ => hardware
                        .vendor()
                        .ok()
                        .filter(|value| !value.is_empty())
                        .unwrap_or("GPU"),
                };
                Ok((
                    DeviceChoice::WebGpu { vendor, id },
                    format!("{name} · {id:04x}"),
                ))
            }
            Preference::DirectMl => {
                #[cfg(windows)]
                {
                    let adapter = options.device_id.map(i32::try_from).transpose()?;
                    let name = adapter.map_or_else(
                        || "High-performance GPU".into(),
                        |id| format!("Adapter {id}"),
                    );
                    Ok((DeviceChoice::DirectMl(adapter), name))
                }
                #[cfg(not(windows))]
                anyhow::bail!("DirectML requires Windows.")
            }
        }
    }

    fn sessions(&self, assets: &ModelAssets, device: &DeviceChoice) -> Result<Sessions> {
        let run = PROFILING_SEQUENCE.fetch_add(1, Ordering::Relaxed);
        let text = self
            .session(&assets.text, "text", device, run)
            .context("Could not open the text ONNX graph.")?;
        let vision = self
            .session(&assets.vision, "vision", device, run)
            .context("Could not open the vision ONNX graph.")?;
        Ok(Sessions {
            text,
            vision,
            profiling: self.profile_directory.is_some(),
        })
    }

    fn session(
        &self,
        path: &Path,
        graph: &str,
        device: &DeviceChoice,
        run: u64,
    ) -> Result<Session> {
        let mut builder = Session::builder(&self.environment)?
            .with_intra_threads(4)
            .map_err(session_error)?
            .with_inter_threads(1)
            .map_err(session_error)?
            .with_parallel_execution(false)
            .map_err(session_error)?;
        if let Some(directory) = &self.profile_directory {
            builder = builder
                .with_profiling(
                    directory.join(format!("rapidraw-{}-{run}-{graph}", std::process::id())),
                )
                .map_err(session_error)?;
        }
        builder = match device {
            DeviceChoice::Cpu => builder
                .with_execution_providers([ort::ep::CPU::default()
                    .with_arena_allocator(true)
                    .build()
                    .error_on_failure()])
                .map_err(session_error)?,
            DeviceChoice::WebGpu { vendor, id } => {
                let device = self
                    .environment
                    .devices()
                    .find(|device| {
                        let hardware = device.hardware_device();
                        device.ep().ok() == Some(WEBGPU_EP)
                            && hardware.id() == *id
                            && vendor_id(&hardware) == *vendor
                    })
                    .context("The WebGPU adapter disappeared.")?;
                let options = [(format!("{WEBGPU_EP}.enableGraphCapture"), "0".to_owned())];
                builder
                    .with_devices([device], Some(&options))
                    .map_err(session_error)?
            }
            #[cfg(windows)]
            DeviceChoice::DirectMl(adapter) => {
                use ort::ep::directml::PerformancePreference;
                let dml = ort::ep::DirectML::default()
                    .with_performance_preference(PerformancePreference::HighPerformance);
                let dml = adapter.map_or_else(|| dml.clone(), |id| dml.clone().with_device_id(id));
                builder
                    .with_memory_pattern(false)
                    .map_err(session_error)?
                    .with_execution_providers([dml.build().error_on_failure()])
                    .map_err(session_error)?
            }
        };
        Ok(builder.commit_from_file(path)?)
    }
}

fn session_error(error: ort::Error<SessionBuilder>) -> anyhow::Error {
    anyhow!("{error}")
}

fn vendor_id(hardware: &HardwareDevice<'_>) -> u32 {
    // The device wrapper exposes the vendor string, which may be empty for a plugin device.
    // The pointer remains valid for the lifetime of the environment that discovered the device.
    unsafe { (ort::api().HardwareDevice_VendorId)(hardware.ptr()) }
}

fn environment(runtime: &Path) -> Result<Environment> {
    let path = runtime
        .canonicalize()
        .context("The ONNX Runtime library is missing.")?;
    ensure!(
        path.is_file(),
        "The ONNX Runtime location is not a library file."
    );
    let mut state = RUNTIME
        .lock()
        .map_err(|_| anyhow!("The ONNX Runtime state is unavailable."))?;
    if let Some(loaded) = state.as_ref() {
        ensure!(
            loaded.path == path,
            "Restart RapidRAW to select a different ONNX Runtime library."
        );
        return Ok(loaded.environment.clone());
    }
    let environment = ort::init_from(&path)
        .context("Could not load the ONNX Runtime library.")?
        .with_name("RapidRAW semantic search")
        .with_telemetry(false)
        .build()?;
    *state = Some(Runtime {
        path,
        environment: environment.clone(),
        webgpu: None,
    });
    Ok(environment)
}

fn register_webgpu(environment: &Environment, library: &Path) -> Result<()> {
    let path = library
        .canonicalize()
        .context("The optional WebGPU library is missing.")?;
    ensure!(
        path.is_file(),
        "The WebGPU provider location is not a library file."
    );
    let mut state = RUNTIME
        .lock()
        .map_err(|_| anyhow!("The ONNX Runtime state is unavailable."))?;
    let runtime = state
        .as_mut()
        .context("The ONNX Runtime environment is unavailable.")?;
    if let Some(loaded) = &runtime.webgpu {
        ensure!(
            loaded == &path,
            "Restart RapidRAW to select a different WebGPU library."
        );
        return Ok(());
    }
    environment
        .register_ep_library("rapidraw-webgpu", &path)
        .context("Could not register the WebGPU provider.")?;
    runtime.webgpu = Some(path);
    Ok(())
}
