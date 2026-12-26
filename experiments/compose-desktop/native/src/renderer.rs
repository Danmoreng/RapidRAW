use std::{cell::{Cell, RefCell}, sync::Arc};

use anyhow::{Context, Result, ensure};

use crate::color_edits::{COLOR_RANGES, CURVE_SAMPLES, curves_default, mixer_default};
use crate::decode::camera_match::{CameraMatch, CameraMatchSettings};
use crate::decode::white_balance::{WhiteBalance, adaptation_log_gains, rgb_to_lms};
use crate::global_adjustments::estimate_airlight;
use crate::healing::{HealingStroke, PreparedHealing, apply_healing};
use crate::lens::{CHROMATIC_ABERRATION, LensWarp};
use crate::lens_profile::LensProfile;
use crate::lut::{ColorLut, LutAsset, LutDomain, LutId, SharedLuts};
use crate::masks::{LocalMask, MAX_MASKS};
use crate::recipe::Edit;
use crate::render::color_grading::grade_components;
use crate::render::color_space::{
    OutputTransform, compression_uniform, wgsl_mat3, with_shader_prelude,
};

pub(crate) const HDR_EXPORT_HEADROOM: f32 = 4.0;

pub(crate) fn photo_matte(dim: f32) -> wgpu::Color {
    let gray = f64::from(crate::render::color_space::srgb_decode((35.0 / 255.0) * (1.0 - dim)));
    wgpu::Color {
        r: gray,
        g: gray,
        b: gray,
        a: 1.0,
    }
}

#[derive(Clone, Copy, serde::Serialize, serde::Deserialize)]
pub(crate) struct SourceColor {
    pub white_balance: WhiteBalance,
    pub baseline: f32,
    pub canon_r6m3: bool,
    #[serde(default)]
    pub camera_match: Option<CameraMatch>,
    pub lens: Option<LensProfile>,
    #[serde(default)]
    pub lens_tca_applied: bool,
}

impl SourceColor {
    pub(crate) fn baseline_for(&self, edit: &Edit) -> f32 {
        self.camera_match.as_ref()
            .filter(|_| edit.matches_camera())
            .map_or(self.baseline, |look| look.color(edit.agx).exposure)
    }
}

#[derive(Default, Clone, Copy)]
pub(crate) struct Viewing {
    pub analysis_mask: Option<usize>,
    pub zoom: f32,
    pub pan: [f32; 2],
    pub grid: u8,
    pub monitor: bool,
    pub clipping: bool,
    pub draft: [f32; 4],
    pub horizon: [f32; 4],
    pub geometry: Option<[u32; 2]>,
    pub split: Option<u32>,
    pub split_horizontal: bool,
    pub origin_x: u32,
    pub origin_y: u32,
    pub focused: bool,
    pub drawing_perspective: bool,
    pub brush: bool,
    pub silence_masks: bool,
    pub mask_guide: u8,
    pub modal_dim: f32,
}

pub(crate) fn photo_shader(device: &wgpu::Device) -> wgpu::ShaderModule {
    let rgb_lms = rgb_to_lms();
    let gamut = compression_uniform(&OutputTransform::srgb(true).compression);
    let source = with_shader_prelude(&format!(
        "{}{}{}\nconst WB_RGB_TO_LMS = {};\nconst WB_LMS_TO_RGB = {};\nconst OUTPUT_GAMUT = vec4f({:?}, {:?}, {:?}, {:?});\nconst CURVE_SAMPLES = {}u;\nconst HDR_EXPORT_HEADROOM: f32 = {HDR_EXPORT_HEADROOM:?};\n{}{}{}{}{}{}{}{}{}{}{}",
        crate::render::agx::agx().shader_constants(),
        crate::decode::camera_match::shader_constants(),
        crate::render::hdr::shader_constants(),
        wgsl_mat3(rgb_lms),
        wgsl_mat3(rgb_lms.inverse()),
        gamut[0],
        gamut[1],
        gamut[2],
        gamut[3],
        CURVE_SAMPLES,
        include_str!("../../../../src-tauri/src/shaders/raw_display.wgsl"),
        include_str!("../../../../src-tauri/src/shaders/detail.wgsl"),
        include_str!("canon_profiles.wgsl"),
        include_str!("../../../../src-tauri/src/shaders/lens_warp.wgsl"),
        include_str!("../../../../src-tauri/src/shaders/hue_ranges.wgsl"),
        include_str!("../../../../src-tauri/src/shaders/monochrome.wgsl"),
        include_str!("color_mixer.wgsl"),
        include_str!("global_adjustments.wgsl"),
        include_str!("../../../../src-tauri/src/shaders/color_grading.wgsl"),
        include_str!("../../../../src-tauri/src/shaders/lut_table.wgsl"),
        include_str!("preview.wgsl"),
    ));
    device.create_shader_module(wgpu::ShaderModuleDescriptor {
        label: Some("Shared SDR photo development"),
        source: wgpu::ShaderSource::Wgsl(source.into()),
    })
}

fn pipeline(
    device: &wgpu::Device,
    format: wgpu::TextureFormat,
    fragment: &str,
) -> wgpu::RenderPipeline {
    let shader = photo_shader(device);
    device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
        label: Some(fragment),
        layout: None,
        vertex: wgpu::VertexState {
            module: &shader,
            entry_point: Some("vertex_main"),
            buffers: &[],
            compilation_options: Default::default(),
        },
        fragment: Some(wgpu::FragmentState {
            module: &shader,
            entry_point: Some(fragment),
            targets: &[Some(format.into())],
            compilation_options: Default::default(),
        }),
        primitive: Default::default(),
        depth_stencil: None,
        multisample: Default::default(),
        multiview_mask: None,
        cache: None,
    })
}

pub(crate) struct Renderer {
    device: wgpu::Device,
    pipeline: wgpu::RenderPipeline,
    parameters: wgpu::Buffer,
    sampler: wgpu::Sampler,
    luts: Option<SharedLuts>,
    lut: RefCell<GpuLut>,
    missing_lut: Cell<Option<LutId>>,
    empty_lut: wgpu::TextureView,
    masks: RefCell<GpuMasks>,
}

struct GpuMasks {
    texture: wgpu::Texture,
    view: wgpu::TextureView,
    layers: Vec<LocalMask>,
    overlay: Option<usize>,
}

impl GpuMasks {
    fn new(device: &wgpu::Device, size: wgpu::Extent3d) -> Self {
        let texture = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("Local adjustment masks"),
            size,
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::R8Unorm,
            usage: wgpu::TextureUsages::COPY_DST | wgpu::TextureUsages::TEXTURE_BINDING,
            view_formats: &[],
            texture_binding_view_dimension: None,
        });
        let view = texture.create_view(&wgpu::TextureViewDescriptor {
            dimension: Some(wgpu::TextureViewDimension::D2Array),
            ..Default::default()
        });
        Self { texture, view, layers: Vec::new(), overlay: None }
    }

    fn empty(device: &wgpu::Device) -> Self {
        Self::new(device, wgpu::Extent3d { width: 1, height: 1, depth_or_array_layers: 1 })
    }
}

struct GpuLut {
    asset: Option<(LutId, Arc<LutAsset>)>,
    texture: wgpu::TextureView,
    bindings: wgpu::BindGroup,
}

fn create_lut_texture(device: &wgpu::Device, edge: u32) -> wgpu::Texture {
    device.create_texture(&wgpu::TextureDescriptor {
        label: Some("Creative photo LUT"),
        size: wgpu::Extent3d { width: edge, height: edge, depth_or_array_layers: edge },
        mip_level_count: 1,
        sample_count: 1,
        dimension: wgpu::TextureDimension::D3,
        format: wgpu::TextureFormat::Rgba16Float,
        usage: wgpu::TextureUsages::COPY_DST | wgpu::TextureUsages::TEXTURE_BINDING,
        view_formats: &[],
        texture_binding_view_dimension: None,
    })
}

fn lut_group(device: &wgpu::Device, layout: &wgpu::BindGroupLayout, texture: &wgpu::TextureView,
    masks: &wgpu::TextureView) -> wgpu::BindGroup {
    device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("Creative photo LUT"),
        layout,
        entries: &[
            wgpu::BindGroupEntry { binding: 0, resource: wgpu::BindingResource::TextureView(texture) },
            wgpu::BindGroupEntry { binding: 1, resource: wgpu::BindingResource::TextureView(masks) },
        ],
    })
}

pub(crate) struct Picture {
    pub extent: wgpu::Extent3d,
    texture: wgpu::Texture,
    pub view: wgpu::TextureView,
    bindings: wgpu::BindGroup,
    healed: Option<HealedPicture>,
    pub color: Option<SourceColor>,
    camera: Option<[CameraMatchSettings; 2]>,
    lens: Option<LensWarp>,
    pub(crate) airlight: [f32; 4],
}

struct HealedPicture {
    copies_photo: bool,
    texture: wgpu::Texture,
    view: wgpu::TextureView,
    bindings: wgpu::BindGroup,
}

const BASE_WORDS: usize = 60;
const MIXER_START: usize = BASE_WORDS + LensWarp::LENGTH;
const CURVE_START: usize = MIXER_START + COLOR_RANGES * 4;
const PERSPECTIVE_START: usize = CURVE_START + CURVE_SAMPLES * 4;
const GUIDE_POINTS_START: usize = PERSPECTIVE_START + 12;
const GUIDE_KINDS_START: usize = GUIDE_POINTS_START + 16;
const GRADING_START: usize = GUIDE_KINDS_START + 4;
const GRADING_CONTROLS: usize = GRADING_START + 16;
const MONOCHROME_START: usize = GRADING_CONTROLS + 4;
const LUT_START: usize = MONOCHROME_START + crate::monochrome::Monochrome::GPU_WORDS;
const LOCAL_START: usize = LUT_START + 8;
const LOCAL_RANGES_START: usize = LOCAL_START + 4 + MAX_MASKS * 8;
const CHROMATIC_CORRECTION_START: usize = LOCAL_RANGES_START + MAX_MASKS * 8;
const CAMERA_START: usize = CHROMATIC_CORRECTION_START + 4;
const PARAMETER_WORDS: usize = CAMERA_START + size_of::<CameraMatchSettings>() / size_of::<f32>();

impl Renderer {
    fn parameter_buffer(device: &wgpu::Device) -> wgpu::Buffer {
        device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("Photo development parameters"),
            size: (PARAMETER_WORDS * size_of::<f32>()) as u64,
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        })
    }

    pub fn new(
        device: &wgpu::Device,
        format: wgpu::TextureFormat,
        fragment: &str,
        luts: Option<SharedLuts>,
    ) -> Self {
        let pipeline = pipeline(device, format, fragment);
        let empty_lut = create_lut_texture(device, 1).create_view(&Default::default());
        let masks = GpuMasks::empty(device);
        Self {
            device: device.clone(),
            missing_lut: Cell::new(None),
            lut: RefCell::new(GpuLut {
                asset: None,
                bindings: lut_group(device, &pipeline.get_bind_group_layout(1), &empty_lut, &masks.view),
                texture: empty_lut.clone(),
            }),
            pipeline,
            luts,
            empty_lut,
            masks: RefCell::new(masks),
            parameters: Self::parameter_buffer(device),
            sampler: device.create_sampler(&wgpu::SamplerDescriptor {
                mag_filter: wgpu::FilterMode::Linear,
                min_filter: wgpu::FilterMode::Linear,
                ..Default::default()
            }),
        }
    }

    pub fn with_separate_parameters(&self, device: &wgpu::Device) -> Self {
        let masks = GpuMasks::empty(device);
        Self {
            device: device.clone(),
            pipeline: self.pipeline.clone(),
            parameters: Self::parameter_buffer(device),
            sampler: self.sampler.clone(),
            luts: self.luts.clone(),
            empty_lut: self.empty_lut.clone(),
            missing_lut: Cell::new(None),
            lut: RefCell::new(GpuLut {
                asset: None,
                bindings: lut_group(device, &self.pipeline.get_bind_group_layout(1), &self.empty_lut, &masks.view),
                texture: self.empty_lut.clone(),
            }),
            masks: RefCell::new(masks),
        }
    }

    pub fn prepare_preview_lut(&self, edit: ColorLut) -> Option<Arc<LutAsset>> {
        let id = edit.active()?;
        if self.lut.borrow().asset.as_ref().is_some_and(|(key, _)| *key == id) {
            return None;
        }
        let store = self.luts.as_ref()?;
        if self.missing_lut.get() == Some(id) {
            return store.lookup(id);
        }
        match store.prepare(id) {
            Ok(asset) => Some(asset),
            Err(error) => {
                self.missing_lut.set(Some(id));
                eprintln!("RapidRAW LUT {id}: {error}");
                None
            }
        }
    }

    fn update_lut(&self, queue: &wgpu::Queue, edit: ColorLut) -> Option<LutDomain> {
        let id = edit.active()?;
        let mut current = self.lut.borrow_mut();
        if let Some((_, asset)) = current.asset.as_ref().filter(|(key, _)| *key == id) {
            return Some(asset.domain);
        }
        let asset = self.luts.as_ref()?.lookup(id)?;
        let texture = create_lut_texture(&self.device, asset.edge);
        queue.write_texture(
            texture.as_image_copy(),
            bytemuck::cast_slice(&asset.rgba),
            wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(asset.edge * 8),
                rows_per_image: Some(asset.edge),
            },
            texture.size(),
        );
        let view = texture.create_view(&Default::default());
        let domain = asset.domain;
        *current = GpuLut {
            asset: Some((id, asset)),
            bindings: lut_group(&self.device, &self.pipeline.get_bind_group_layout(1), &view, &self.masks.borrow().view),
            texture: view,
        };
        Some(domain)
    }

    pub fn histogram_lut_group(&self, layout: &wgpu::BindGroupLayout) -> wgpu::BindGroup {
        lut_group(&self.device, layout, &self.lut.borrow().texture, &self.masks.borrow().view)
    }

    pub fn local_mask_count(&self) -> usize {
        self.masks.borrow().layers.len()
    }

    pub fn set_local_masks(&self, queue: &wgpu::Queue, picture: &Picture, layers: Vec<LocalMask>, overlay: Option<usize>) -> Result<()> {
        let mut state = self.masks.borrow_mut();
        if layers.iter().any(LocalMask::uses_bitmap) {
            let [width, height] = [picture.extent.width, picture.extent.height];
            let longest = width.max(height);
            let edge = longest.min(crate::masks::MAX_MASK_EDGE);
            let scale = |size| (u64::from(size) * u64::from(edge)).div_ceil(u64::from(longest)) as u32;
            let size = wgpu::Extent3d { width: scale(width), height: scale(height), depth_or_array_layers: MAX_MASKS as u32 };
            let resize = state.texture.size() != size;
            let patches = layers.iter().enumerate()
                .filter(|(_, mask)| mask.uses_bitmap())
                .filter(|(index, mask)| resize || !state.layers.get(*index).is_some_and(|previous| previous.shares_geometry(mask)))
                .map(|(index, mask)| Ok((index, mask.rasterize([size.width, size.height])?)))
                .collect::<Result<Vec<_>>>()?;
            if resize {
                *state = GpuMasks::new(&self.device, size);
                let mut lut = self.lut.borrow_mut();
                lut.bindings = lut_group(&self.device, &self.pipeline.get_bind_group_layout(1), &lut.texture, &state.view);
            }
            for (index, mask) in patches {
                queue.write_texture(
                    wgpu::TexelCopyTextureInfo {
                        texture: &state.texture,
                        mip_level: 0,
                        origin: wgpu::Origin3d { x: 0, y: 0, z: index as u32 },
                        aspect: wgpu::TextureAspect::All,
                    },
                    mask.as_raw(),
                    wgpu::TexelCopyBufferLayout { offset: 0, bytes_per_row: Some(size.width), rows_per_image: Some(size.height) },
                    wgpu::Extent3d { depth_or_array_layers: 1, ..size },
                );
            }
        }
        state.overlay = overlay.filter(|index| *index < layers.len());
        state.layers = layers;
        Ok(())
    }

    pub fn set_local_parameters(
        &self, parameters: &[[f32; 8]], ranges: Option<&[[f32; 8]]>, overlay: Option<usize>,
    ) -> Result<()> {
        let mut state = self.masks.borrow_mut();
        ensure!(state.layers.len() == parameters.len(), "Local mask parameters do not match the geometry.");
        for [enabled, inverted, opacity, exposure, contrast, highlights, shadows, saturation] in parameters {
            ensure!(
                matches!(enabled, 0.0 | 1.0) && matches!(inverted, 0.0 | 1.0)
                    && (0.0..=1.0).contains(opacity) && (-5.0..=5.0).contains(exposure)
                    && [contrast, highlights, shadows, saturation].iter().all(|value| (-1.0..=1.0).contains(*value)),
                "Invalid local adjustment parameters."
            );
        }
        let ranges = ranges.map(|ranges| {
            ensure!(ranges.len() == state.layers.len(), "Range mask parameters do not match the geometry.");
            ranges.iter().zip(&state.layers).map(|(values, mask)| {
                let ranges = crate::masks::MaskRanges::from_wire(*values)?;
                mask.validate_ranges(ranges)?;
                Ok(ranges)
            }).collect::<Result<Vec<_>>>()
        }).transpose()?;
        for (mask, [enabled, inverted, opacity, exposure, contrast, highlights, shadows, saturation]) in
            state.layers.iter_mut().zip(parameters.iter().copied())
        {
            mask.enabled = enabled == 1.0;
            mask.inverted = inverted == 1.0;
            mask.opacity = opacity;
            mask.exposure = exposure;
            mask.contrast = contrast;
            mask.highlights = highlights;
            mask.shadows = shadows;
            mask.saturation = saturation;
        }
        if let Some(ranges) = ranges {
            for (mask, ranges) in state.layers.iter_mut().zip(ranges) {
                mask.ranges = ranges;
            }
        }
        state.overlay = overlay.filter(|index| *index < parameters.len());
        Ok(())
    }

    pub fn bind_picture(
        &self,
        device: &wgpu::Device,
        picture: &Picture,
        monitor: &wgpu::TextureView,
    ) -> wgpu::BindGroup {
        self.source_group(
            device,
            &self.pipeline.get_bind_group_layout(0),
            &picture.view,
            &picture.view,
            Some(monitor),
        )
    }

    pub fn picture(
        &self,
        device: &wgpu::Device,
        width: u32,
        height: u32,
        format: wgpu::TextureFormat,
        color: Option<SourceColor>,
        monitor: Option<&wgpu::TextureView>,
    ) -> Result<Picture> {
        let max = device.limits().max_texture_dimension_2d;
        ensure!(
            width > 0 && height > 0 && width <= max && height <= max,
            "Image exceeds the Vulkan texture limits."
        );
        let extent = wgpu::Extent3d {
            width,
            height,
            depth_or_array_layers: 1,
        };
        let texture = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("Photo source"),
            size: extent,
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format,
            usage: wgpu::TextureUsages::TEXTURE_BINDING
                | wgpu::TextureUsages::COPY_DST
                | wgpu::TextureUsages::COPY_SRC,
            view_formats: &[],
            texture_binding_view_dimension: None,
        });
        let view = texture.create_view(&Default::default());
        let bindings = self.source_group(
            device,
            &self.pipeline.get_bind_group_layout(0),
            &view,
            &view,
            monitor,
        );
        Ok(Picture {
            extent,
            texture,
            view,
            bindings,
            healed: None,
            color,
            camera: color.and_then(|c| c.camera_match).map(|look| {
                [false, true].map(|agx| CameraMatchSettings::new(&look, agx))
            }),
            airlight: [0.4, 0.4, 0.4, 0.0],
            lens: color
                .and_then(|color| color.lens)
                .map(|profile| LensWarp::new(profile, width, height)),
        })
    }

    pub fn apply_healing(
        &self,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        picture: &mut Picture,
        patch: Option<&PreparedHealing>,
        monitor: Option<&wgpu::TextureView>,
    ) -> Result<usize> {
        let Some(patch) = patch.filter(|patch| !patch.is_empty()) else {
            picture.healed = None;
            return Ok(0);
        };
        if picture.healed.as_ref().is_some_and(|p| p.copies_photo != patch.copies_photo) {
            picture.healed = None;
        }
        let healed = picture.healed.get_or_insert_with(|| {
            let texture = device.create_texture(&wgpu::TextureDescriptor {
                label: Some("Healed photo source"),
                size: picture.extent,
                mip_level_count: 1,
                sample_count: 1,
                dimension: wgpu::TextureDimension::D2,
                format: picture.texture.format(),
                usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
                view_formats: &[],
                texture_binding_view_dimension: None,
            });
            let view = texture.create_view(&Default::default());
            let bindings = self.source_group(
                device,
                &self.pipeline.get_bind_group_layout(0),
                &view,
                if patch.copies_photo { &view } else { &picture.view },
                monitor,
            );
            HealedPicture {
                copies_photo: patch.copies_photo,
                texture,
                view,
                bindings,
            }
        });
        let mut copy = device.create_command_encoder(&Default::default());
        copy.copy_texture_to_texture(
            picture.texture.as_image_copy(),
            healed.texture.as_image_copy(),
            picture.extent,
        );
        // Submit the GPU copy before queueing the sparse CPU patch writes.
        queue.submit([copy.finish()]).context("Failed to submit healing copy.")?;
        patch.upload(queue, &healed.texture)
    }

    pub fn source_group(
        &self,
        device: &wgpu::Device,
        layout: &wgpu::BindGroupLayout,
        view: &wgpu::TextureView,
        original: &wgpu::TextureView,
        monitor: Option<&wgpu::TextureView>,
    ) -> wgpu::BindGroup {
        let mut entries = vec![
            wgpu::BindGroupEntry {
                binding: 0,
                resource: self.parameters.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 1,
                resource: wgpu::BindingResource::TextureView(view),
            },
            wgpu::BindGroupEntry {
                binding: 2,
                resource: wgpu::BindingResource::Sampler(&self.sampler),
            },
            wgpu::BindGroupEntry {
                binding: 4,
                resource: wgpu::BindingResource::TextureView(original),
            },
        ];
        if let Some(monitor) = monitor {
            entries.push(wgpu::BindGroupEntry {
                binding: 3,
                resource: wgpu::BindingResource::TextureView(monitor),
            });
        }
        device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("Photo source and uniforms"),
            layout,
            entries: &entries,
        })
    }

    pub fn update(
        &self,
        queue: &wgpu::Queue,
        viewport: [u32; 2],
        picture: &Picture,
        edit: Edit,
        viewing: Viewing,
        mode: u32,
    ) {
        let source = picture.color.unwrap_or(SourceColor {
            white_balance: WhiteBalance::reference(),
            baseline: 0.0,
            canon_r6m3: false,
            camera_match: None,
            lens: None,
            lens_tca_applied: false,
        });
        let target = source
            .white_balance
            .shifted(edit.temperature as f64, edit.tint as f64);
        let [red, green, blue] = adaptation_log_gains(source.white_balance, target);
        let [pan_x, pan_y] = viewing.pan;
        let [left, top, right, bottom] = edit.crop;
        let [draft_left, draft_top, draft_right, draft_bottom] = viewing.draft;
        let profile = if edit.matches_camera() {
            u8::from(edit.agx) as f32
        } else if edit.raw_profile.is_some() && !source.canon_r6m3 {
            0.0
        } else {
            edit.profile_code()
        };
        let has_mixer = !mixer_default(&edit.color_mixer);
        let has_curves = !curves_default(&edit.curves);
        let [width, height] = viewing
            .geometry
            .unwrap_or([picture.extent.width, picture.extent.height]);
        let base = [
            viewport[0] as f32,
            viewport[1] as f32,
            width as f32,
            height as f32,
            edit.exposure,
            edit.contrast / 100.0,
            edit.highlights / 100.0,
            edit.shadows / 100.0,
            viewing.zoom,
            pan_x,
            pan_y,
            edit.angle,
            left,
            top,
            right,
            bottom,
            red,
            green,
            blue,
            source.baseline_for(&edit),
            mode as f32,
            f32::from(viewing.grid),
            u8::from(viewing.monitor) as f32,
            profile,
            draft_left,
            draft_top,
            draft_right,
            draft_bottom,
            edit.blacks / 100.0,
            edit.saturation / 100.0,
            u8::from(viewing.clipping) as f32,
            u8::from(has_mixer) as f32,
            edit.sharpening / 50.0,
            edit.luma_noise_reduction / 100.0,
            f32::from(edit.quarter_turns),
            u8::from(has_curves) as f32,
            viewing.split.map_or(-1.0, |x| x as f32),
            viewing.origin_x as f32,
            u8::from(viewing.split_horizontal) as f32,
            viewing.origin_y as f32,
            viewing.horizon[0],
            viewing.horizon[1],
            viewing.horizon[2],
            viewing.horizon[3],
            edit.whites / 100.0,
            edit.brightness / 100.0,
            edit.vibrance / 100.0,
            viewing.modal_dim,
            edit.clarity / 100.0,
            edit.structure / 100.0,
            edit.dehaze / 100.0,
            0.0,
            picture.airlight[0],
            picture.airlight[1],
            picture.airlight[2],
            picture.airlight[3],
            edit.color_noise_reduction / 100.0,
            edit.sharpening_threshold,
            u8::from(viewing.focused) as f32,
            u8::from(viewing.brush) as f32,
        ];
        let mut values = [0.0; PARAMETER_WORDS];
        values[..BASE_WORDS].copy_from_slice(&base);
        let mut lens_flags = edit.lens_corrections;
        if source.lens_tca_applied {
            lens_flags &= !CHROMATIC_ABERRATION;
        }
        if let Some(lens) = &picture.lens {
            let parameters = lens.for_edit(lens_flags, edit.lens_distortion_adjustment, edit.lens_vignetting_adjustment);
            values[BASE_WORDS..MIXER_START].copy_from_slice(&parameters);
        }
        for (output, source) in values[MIXER_START..CURVE_START]
            .chunks_exact_mut(4)
            .zip(edit.color_mixer)
        {
            output[..3].copy_from_slice(&source.map(|v| v / 100.0));
        }
        if has_curves {
            for (i, pixel) in values[CURVE_START..PERSPECTIVE_START].chunks_exact_mut(4).enumerate() {
                let x = i as f32 / (CURVE_SAMPLES - 1) as f32;
                let master = edit.curves[0].sample(x);
                for (value, curve) in pixel[..3].iter_mut().zip(&edit.curves[1..]) {
                    *value = curve.sample(master);
                }
            }
        }
        if viewing.drawing_perspective {
            let (points, kinds) = edit.perspective.overlay(edit.quarter_turns);
            values[GUIDE_POINTS_START..GUIDE_KINDS_START].copy_from_slice(&points);
            values[GUIDE_KINDS_START..GRADING_START].copy_from_slice(&kinds);
        } else if let Some(inverse) = edit.perspective.inverse(width, height) {
            for (row, coefficients) in values[PERSPECTIVE_START..GUIDE_POINTS_START].chunks_exact_mut(4)
                .zip(inverse.transpose().to_cols_array_2d())
            {
                row[..3].copy_from_slice(&coefficients.map(|value| value as f32));
            }
            values[GUIDE_POINTS_START - 1] = 1.0;
        }
        for (target, wheel) in values[GRADING_START..GRADING_CONTROLS]
            .chunks_exact_mut(4)
            .zip(edit.color_grading.wheels)
        {
            target[..3].copy_from_slice(&grade_components(wheel.hue, wheel.saturation, wheel.luminance));
        }
        values[GRADING_CONTROLS] = edit.color_grading.blending / 100.0;
        values[GRADING_CONTROLS + 1] = edit.color_grading.balance / 100.0;
        if edit.monochrome.enabled {
            values[MONOCHROME_START..LUT_START].copy_from_slice(&edit.monochrome.parameters());
        }
        if let Some(domain) = self.update_lut(queue, edit.lut) {
            values[LUT_START..LUT_START + 3].copy_from_slice(&domain.min);
            values[LUT_START + 3] = edit.lut.intensity / 100.0;
            values[LUT_START + 4..LUT_START + 7].copy_from_slice(&domain.inverse_range);
            values[LUT_START + 7] = f32::from(u8::from(edit.lut.scene_referred));
        }
        let masks = self.masks.borrow();
        values[LOCAL_START] = if viewing.silence_masks { 0.0 } else { masks.layers.len() as f32 };
        values[LOCAL_START + 1] = masks.overlay.map_or(0.0, |index| (index + 1) as f32);
        values[LOCAL_START + 2] = f32::from(viewing.mask_guide);
        values[LOCAL_START + 3] = viewing.analysis_mask.map_or(0.0, |index| (index + 1) as f32);
        for (index, layer) in masks.layers.iter().enumerate() {
            let start = LOCAL_START + 4 + index * 8;
            values[start..start + 8].copy_from_slice(&[
                layer.exposure, layer.contrast, layer.highlights, layer.shadows,
                layer.saturation, if layer.enabled { layer.opacity } else { 0.0 },
                f32::from(u8::from(layer.inverted)), f32::from(u8::from(layer.uses_bitmap())),
            ]);
            let [color, luminance] = layer.ranges.values();
            let start = LOCAL_RANGES_START + index * 8;
            values[start..start + 4].copy_from_slice(&color);
            values[start + 4..start + 8].copy_from_slice(&luminance);
        }
        // Match the original RapidRAW manual CA scale: ±100 shifts by ±1% of the radius.
        values[CHROMATIC_CORRECTION_START..CAMERA_START].copy_from_slice(&[
            edit.chromatic_aberration_red_cyan / 10_000.0,
            edit.chromatic_aberration_blue_yellow / 10_000.0,
            edit.defringe_purple / 100.0,
            edit.defringe_green / 100.0,
        ]);
        if edit.matches_camera() && let Some(camera) = &picture.camera {
            let settings = &camera[usize::from(edit.agx)];
            values[CAMERA_START..].copy_from_slice(bytemuck::cast_slice(std::slice::from_ref(settings)));
        }
        queue.write_buffer(&self.parameters, 0, bytemuck::cast_slice(&values));
    }

    pub fn render(
        &self,
        commands: &mut wgpu::CommandEncoder,
        destination: &wgpu::TextureView,
        picture: &Picture,
    ) {
        self.render_layer(
            commands,
            destination,
            picture.bindings(),
            Some(wgpu::Color::BLACK),
            None,
        );
    }

    pub fn render_layer(
        &self,
        commands: &mut wgpu::CommandEncoder,
        destination: &wgpu::TextureView,
        bindings: &wgpu::BindGroup,
        clear: Option<wgpu::Color>,
        scissor: Option<[u32; 4]>,
    ) {
        let lut = self.lut.borrow();
        let mut pass = commands.begin_render_pass(&wgpu::RenderPassDescriptor {
            color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                view: destination,
                resolve_target: None,
                depth_slice: None,
                ops: wgpu::Operations {
                    load: clear.map_or(wgpu::LoadOp::Load, wgpu::LoadOp::Clear),
                    store: wgpu::StoreOp::Store,
                },
            })],
            ..Default::default()
        });
        pass.set_pipeline(&self.pipeline);
        pass.set_bind_group(0, bindings, &[]);
        pass.set_bind_group(1, &lut.bindings, &[]);
        if let Some([x, y, width, height]) = scissor {
            pass.set_scissor_rect(x, y, width, height);
        }
        pass.draw(0..3, 0..1);
    }
}

impl Picture {
    pub fn bindings(&self) -> &wgpu::BindGroup {
        self.healed
            .as_ref()
            .map_or(&self.bindings, |healed| &healed.bindings)
    }

    pub fn sampled_view(&self, original: bool) -> &wgpu::TextureView {
        if !original && let Some(healed) = &self.healed {
            return &healed.view;
        }
        &self.view
    }

    pub fn range_view(&self, original: bool) -> &wgpu::TextureView {
        self.sampled_view(original || !self.healed.as_ref().is_some_and(|p| p.copies_photo))
    }

    pub fn upload_edited(
        &mut self,
        queue: &wgpu::Queue,
        rgba: &mut [[f32; 4]],
        strokes: &[HealingStroke],
        check_cancel: impl FnMut() -> Result<()>,
    ) -> Result<()> {
        let target_airlight = strokes.iter().any(HealingStroke::copies_photo)
            .then(|| self.estimate_airlight(bytemuck::cast_slice(rgba)));
        apply_healing(rgba, self.extent.width, self.extent.height, strokes, check_cancel)
            .map_err(|error| anyhow::anyhow!("Could not apply the healing strokes. {error}"))?;
        self.upload(queue, bytemuck::cast_slice(rgba), target_airlight);
        Ok(())
    }

    fn estimate_airlight(&self, rgba: &[u8]) -> [f32; 4] {
        estimate_airlight(rgba, self.extent, self.texture.format(), self.color.is_some())
    }

    pub fn upload(&mut self, queue: &wgpu::Queue, rgba: &[u8], target: Option<[f32; 4]>) {
        self.airlight = target.unwrap_or_else(|| self.estimate_airlight(rgba));
        let stride = self
            .texture
            .format()
            .block_copy_size(None)
            .expect("RGBA texture size");
        queue.write_texture(
            self.texture.as_image_copy(),
            rgba,
            wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(self.extent.width * stride),
                rows_per_image: Some(self.extent.height),
            },
            self.extent,
        );
    }
}

pub(crate) fn vulkan_instance() -> wgpu::Instance {
    let mut descriptor = wgpu::InstanceDescriptor::new_without_display_handle();
    descriptor.backends = wgpu::Backends::VULKAN;
    wgpu::Instance::new(descriptor)
}
