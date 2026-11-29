use std::{
    collections::VecDeque,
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
pub(crate) enum Preference {
    #[default]
    Auto,
    Cpu,
    WebGpu,
    DirectMl,
    #[cfg(windows)]
    Cuda,
}

#[derive(Default, Deserialize)]
#[serde(default)]
pub(crate) struct Options {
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

#[derive(Clone, Serialize)]
pub(crate) struct Status {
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

#[derive(Clone)]
pub(super) struct Provider {
    environment: Environment,
    #[cfg(windows)]
    runtime_path: PathBuf,
    profile_directory: Option<PathBuf>,
    remaining: VecDeque<(DeviceChoice, String)>,
    pub status: Status,
}

#[derive(Clone)]
enum DeviceChoice {
    Cpu,
    WebGpu {
        vendor: u32,
        id: u32,
    },
    #[cfg(windows)]
    DirectMl(Option<i32>),
    #[cfg(windows)]
    Cuda(i32),
}

#[derive(Default)]
struct WebGpuSessionOptions<'a> {
    cpu_nodes: Option<&'a str>,
    segmentation: bool,
}

impl DeviceChoice {
    fn preference(&self) -> Preference {
        match self {
            Self::Cpu => Preference::Cpu,
            Self::WebGpu { .. } => Preference::WebGpu,
            #[cfg(windows)]
            Self::DirectMl(_) => Preference::DirectMl,
            #[cfg(windows)]
            Self::Cuda(_) => Preference::Cuda,
        }
    }

    fn prefers_fp16(&self) -> bool {
        match self {
            #[cfg(windows)]
            Self::Cuda(_) => true,
            Self::WebGpu { vendor, id } => qualified_embedding_gpu(*vendor, *id),
            _ => false,
        }
    }
}

fn qualified_embedding_gpu(vendor: u32, id: u32) -> bool {
    // Qualified with both graph exports on the RTX 5080 Laptop GPU.
    vendor == 0x10de && id == 0x2c59
}

#[cfg(windows)]
fn windows_gpu_order() -> Vec<(u32, u32)> {
    use windows::Win32::Graphics::Dxgi::{
        CreateDXGIFactory1, DXGI_ADAPTER_FLAG_SOFTWARE, DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE,
        IDXGIAdapter1, IDXGIFactory6,
    };
    let Ok(factory) = (unsafe { CreateDXGIFactory1::<IDXGIFactory6>() }) else {
        return Vec::new();
    };
    (0..)
        .map_while(|index| unsafe {
            factory
                .EnumAdapterByGpuPreference::<IDXGIAdapter1>(
                    index,
                    DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE,
                )
                .ok()
        })
        .filter_map(|adapter| unsafe { adapter.GetDesc1().ok() })
        .filter(|adapter| adapter.Flags & DXGI_ADAPTER_FLAG_SOFTWARE.0 as u32 == 0)
        .map(|adapter| (adapter.VendorId, adapter.DeviceId))
        .collect()
}

#[cfg(windows)]
fn automatic_cuda(runtime: &Path, options: &Options) -> bool {
    options.device_id.is_none()
        && runtime
            .with_file_name("onnxruntime_providers_cuda.dll")
            .is_file()
        && windows_gpu_order()
            .iter()
            .any(|(vendor, _)| *vendor == 0x10de)
}

#[cfg(not(windows))]
fn automatic_cuda(_runtime: &Path, _options: &Options) -> bool {
    false
}

#[cfg(windows)]
fn load_local_cudnn(runtime: &Path) -> Result<()> {
    use std::{os::windows::ffi::OsStrExt, sync::OnceLock};
    use windows::{
        Win32::System::LibraryLoader::{
            LOAD_LIBRARY_SEARCH_DEFAULT_DIRS, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR, LoadLibraryExW,
        },
        core::PCWSTR,
    };

    static LOADED: OnceLock<std::result::Result<(), String>> = OnceLock::new();
    LOADED
        .get_or_init(|| {
            let directory = runtime.parent().expect("runtime has a directory");
            if !directory.join("cudnn64_9.dll").is_file() {
                // ORT can also load a system-installed cuDNN through its normal search path.
                return Ok(());
            }
            // cuDNN lazily loads its execution libraries by name. Preload the matching files
            // from the configured runtime without changing the process-wide DLL search path.
            for name in [
                "cudnn64_9.dll",
                "cudnn_graph64_9.dll",
                "cudnn_ops64_9.dll",
                "cudnn_adv64_9.dll",
                "cudnn_cnn64_9.dll",
                "cudnn_heuristic64_9.dll",
                "cudnn_engines_precompiled64_9.dll",
                "cudnn_engines_runtime_compiled64_9.dll",
                "cudnn_engines_tensor_ir64_9.dll",
                "cudnn_ext64_9.dll",
            ] {
                let path = directory.join(name);
                if !path.is_file() {
                    continue;
                }
                let wide: Vec<_> = path
                    .as_os_str()
                    .encode_wide()
                    .chain(std::iter::once(0))
                    .collect();
                // These modules must stay loaded for the lifetime of ORT's CUDA sessions.
                unsafe {
                    LoadLibraryExW(
                        PCWSTR(wide.as_ptr()),
                        None,
                        LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_DEFAULT_DIRS,
                    )
                }
                .map_err(|error| format!("Could not load {name} from the CUDA runtime: {error}"))?;
            }
            Ok(())
        })
        .as_ref()
        .map(|_| ())
        .map_err(|reason| anyhow!("{reason}"))
}

#[derive(Clone)]
pub(crate) struct InferenceContext {
    provider: Provider,
    device: DeviceChoice,
}

impl InferenceContext {
    pub(crate) fn open(runtime: &Path, options: Options) -> Result<Self> {
        let mut provider = Provider::new(runtime, &options)?;
        let device = match provider.choose(&options) {
            Ok((device, name)) => {
                provider.status.active = device.preference();
                provider.status.device = (!name.is_empty()).then_some(name);
                device
            }
            Err(error) => {
                provider.status.fallback = Some(format!("{error:#}"));
                DeviceChoice::Cpu
            }
        };
        Ok(Self { provider, device })
    }

    pub(crate) fn status(&self) -> &Status {
        &self.provider.status
    }

    pub(crate) fn session(
        &self,
        path: &Path,
        model: &str,
        cpu_nodes: Option<&str>,
    ) -> Result<Session> {
        let run = PROFILING_SEQUENCE.fetch_add(1, Ordering::Relaxed);
        self.provider.session(
            path,
            model,
            &self.device,
            run,
            WebGpuSessionOptions {
                cpu_nodes,
                segmentation: true,
            },
        )
    }

    pub(crate) fn fall_back(&mut self, failure: &anyhow::Error) {
        self.device = DeviceChoice::Cpu;
        self.provider.status.active = Preference::Cpu;
        self.provider.status.device = None;
        self.provider.status.fallback = Some(format!("{failure:#}"));
    }
}

impl Provider {
    pub(super) fn prefers_fp16(runtime: &Path, options: &Options) -> bool {
        #[cfg(windows)]
        if options.requested == Preference::Cuda {
            return runtime
                .with_file_name("onnxruntime_providers_cuda.dll")
                .is_file();
        }
        if !matches!(options.requested, Preference::Auto | Preference::WebGpu) {
            return false;
        }
        if options.requested == Preference::Auto && automatic_cuda(runtime, options) {
            return true;
        }
        options.webgpu_library.is_some()
            && Self::new(runtime, options)
                .and_then(|provider| provider.webgpu_choices(options))
                .is_ok_and(|devices| {
                    devices
                        .first()
                        .is_some_and(|(device, _)| device.prefers_fp16())
                })
    }

    fn new(runtime: &Path, options: &Options) -> Result<Self> {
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
        Ok(Self {
            environment,
            #[cfg(windows)]
            runtime_path: runtime.to_owned(),
            profile_directory,
            remaining: VecDeque::new(),
            status: Status {
                requested: options.requested,
                active: Preference::Cpu,
                device: None,
                fallback: None,
            },
        })
    }

    pub fn activate(
        runtime: &Path,
        options: &Options,
        assets: &ModelAssets,
    ) -> Result<(Self, Sessions)> {
        let mut provider = Self::new(runtime, options)?;
        if options.requested == Preference::Auto {
            #[cfg(windows)]
            if automatic_cuda(runtime, options) {
                provider
                    .remaining
                    .push_back((DeviceChoice::Cuda(0), "NVIDIA GPU 0".into()));
            }
            if options.webgpu_library.is_some() {
                match provider.webgpu_choices(options) {
                    Ok(choices) => provider.remaining.extend(choices),
                    Err(error) => provider.record_failure(format!("WebGPU: {error:#}")),
                }
            }
        } else {
            match provider.choose(options) {
                Ok((DeviceChoice::Cpu, _)) => {}
                Ok(choice) => provider.remaining.push_back(choice),
                Err(error) => provider.record_failure(format!("{error:#}")),
            }
        }
        let sessions = provider.next_sessions(assets)?;
        Ok((provider, sessions))
    }

    pub fn cpu(&self, assets: &ModelAssets) -> Result<Sessions> {
        self.sessions(assets, &DeviceChoice::Cpu)
    }

    pub fn fallback(&mut self, assets: &ModelAssets, reason: String) -> Result<Sessions> {
        self.record_failure(reason);
        self.next_sessions(assets)
    }

    fn record_failure(&mut self, reason: String) {
        self.status.fallback = Some(match self.status.fallback.take() {
            Some(previous) => format!("{previous} · {reason}"),
            None => reason,
        });
    }

    fn next_sessions(&mut self, assets: &ModelAssets) -> Result<Sessions> {
        while let Some((device, name)) = self.remaining.pop_front() {
            match self.sessions(assets, &device) {
                Ok(sessions) => {
                    self.status.active = device.preference();
                    self.status.device = Some(name);
                    return Ok(sessions);
                }
                Err(error) => {
                    self.record_failure(format!("Could not initialize {name}: {error:#}"))
                }
            }
        }
        self.status.active = Preference::Cpu;
        self.status.device = None;
        self.cpu(assets)
            .context("Could not initialize CPU inference.")
    }

    fn webgpu_choices(&self, options: &Options) -> Result<Vec<(DeviceChoice, String)>> {
        let path = options
            .webgpu_library
            .as_deref()
            .context("The optional WebGPU library is unavailable.")?;
        register_webgpu(&self.environment, path)?;
        #[cfg(windows)]
        let order = windows_gpu_order();
        let mut choices: Vec<_> = self
            .environment
            .devices()
            .filter_map(|device| {
                let hardware = device.hardware_device();
                let id = hardware.id();
                let vendor = vendor_id(&hardware);
                (device.ep().ok() == Some(WEBGPU_EP)
                    && hardware.ty() == DeviceType::GPU
                    && options.device_id.is_none_or(|requested| requested == id))
                .then(|| {
                    let vendor_name = match vendor {
                        0x10de => "NVIDIA",
                        0x1002 => "AMD",
                        0x8086 => "Intel",
                        _ => hardware
                            .vendor()
                            .ok()
                            .filter(|value| !value.is_empty())
                            .unwrap_or("GPU"),
                    };
                    (vendor, id, format!("{vendor_name} · {id:04x}"))
                })
            })
            .collect();
        choices.sort_by_key(|&(vendor, id, _)| {
            #[cfg(windows)]
            let rank = order.iter().position(|&key| key == (vendor, id));
            #[cfg(not(windows))]
            let rank: Option<usize> = None;
            (
                rank.unwrap_or(usize::MAX),
                !qualified_embedding_gpu(vendor, id),
                vendor != 0x10de,
            )
        });
        choices.dedup_by_key(|(vendor, id, _)| (*vendor, *id));
        ensure!(!choices.is_empty(), "No matching WebGPU adapter was found.");
        Ok(choices
            .into_iter()
            .map(|(vendor, id, name)| (DeviceChoice::WebGpu { vendor, id }, name))
            .collect())
    }

    fn choose(&self, options: &Options) -> Result<(DeviceChoice, String)> {
        match options.requested {
            Preference::Cpu => Ok((DeviceChoice::Cpu, String::new())),
            Preference::Auto if options.webgpu_library.is_none() => {
                Ok((DeviceChoice::Cpu, String::new()))
            }
            Preference::Auto => Ok(self
                .webgpu_choices(options)?
                .into_iter()
                .find(|(device, _)| device.prefers_fp16())
                .unwrap_or((DeviceChoice::Cpu, String::new()))),
            Preference::WebGpu => self
                .webgpu_choices(options)?
                .into_iter()
                .next()
                .context("No matching WebGPU adapter was found."),
            #[cfg(windows)]
            Preference::Cuda => {
                let index = options
                    .device_id
                    .map(i32::try_from)
                    .transpose()?
                    .unwrap_or(0);
                Ok((DeviceChoice::Cuda(index), format!("NVIDIA GPU {index}")))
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
            .session(
                &assets.text,
                "text",
                device,
                run,
                WebGpuSessionOptions::default(),
            )
            .context("Could not open the text ONNX graph.")?;
        let vision = self
            .session(
                &assets.vision,
                "vision",
                device,
                run,
                WebGpuSessionOptions::default(),
            )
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
        webgpu: WebGpuSessionOptions<'_>,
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
                let mut options = vec![(format!("{WEBGPU_EP}.enableGraphCapture"), "0".to_owned())];
                if let Some(nodes) = webgpu.cpu_nodes {
                    options.push((format!("{WEBGPU_EP}.forceCpuNodeNames"), nodes.to_owned()));
                }
                if webgpu.segmentation {
                    options.push((
                        format!("{WEBGPU_EP}.storageBufferCacheMode"),
                        "disabled".to_owned(),
                    ));
                }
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
            #[cfg(windows)]
            DeviceChoice::Cuda(index) => {
                load_local_cudnn(&self.runtime_path)?;
                builder
                    .with_execution_providers([ort::ep::CUDA::default()
                        .with_device_id(*index)
                        .with_tf32(false)
                        .build()
                        .error_on_failure()])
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
        .with_name("RapidRAW")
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
