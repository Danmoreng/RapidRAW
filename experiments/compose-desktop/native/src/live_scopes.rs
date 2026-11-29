use std::sync::mpsc::{self, Receiver, TryRecvError};

use anyhow::{Context, Result, bail, ensure};

use crate::{
    renderer::{Picture, Renderer},
    scope_sampler::ScopeSampler,
};

pub(crate) const PLANE_BYTES: usize = 256 * 256 * 4;

#[derive(Clone, Copy)]
pub(crate) enum ScopeKind {
    Rgb,
    Luma,
    Parade,
    Vectorscope,
}

impl ScopeKind {
    pub fn from_code(code: i32) -> Result<Self> {
        Ok(match code {
            0 => Self::Rgb,
            1 => Self::Luma,
            2 => Self::Parade,
            3 => Self::Vectorscope,
            _ => bail!("Unknown scope kind."),
        })
    }

    fn channel(self) -> &'static str {
        match self {
            Self::Rgb => "rgb",
            Self::Luma => "luma",
            Self::Parade => "parade",
            Self::Vectorscope => "vectorscope",
        }
    }
}

enum Running {
    Gpu(ScopeKind, [u32; 2]),
    Cpu(Receiver<Result<ScopePlane>>),
}

pub(crate) struct ScopePlane {
    pub rgba: Vec<u8>,
    pub readback_bytes: u64,
    pub valid_pixels: usize,
    pub covered_pixels: f64,
}

pub(crate) struct LiveScopes {
    sampler: ScopeSampler,
    running: Option<Running>,
}

impl LiveScopes {
    pub fn new(device: &wgpu::Device) -> Self {
        Self {
            sampler: ScopeSampler::new(device),
            running: None,
        }
    }

    pub fn start(
        &mut self,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        renderer: &Renderer,
        picture: &Picture,
        original: bool,
        size: [u32; 2],
        kind: ScopeKind,
    ) -> Result<()> {
        ensure!(
            self.running.is_none(),
            "A live scope request is already running."
        );
        self.sampler
            .start(device, queue, renderer, picture, original, size)?;
        self.running = Some(Running::Gpu(kind, size));
        Ok(())
    }

    pub fn poll(&mut self, device: &wgpu::Device) -> Result<Option<ScopePlane>> {
        let Some(running) = self.running.take() else {
            return Ok(None);
        };
        match running {
            Running::Gpu(kind, size) => {
                let Some(samples) = self.sampler.poll(device)? else {
                    self.running = Some(Running::Gpu(kind, size));
                    return Ok(None);
                };
                let (send, receive) = mpsc::channel();
                rayon::spawn(move || {
                    let result = samples
                        .analyze(Some(kind.channel()))
                        .and_then(|measurement| {
                            let planes = measurement.analysis.planes;
                            ensure!(
                                [planes.width, planes.height] == [256, 256],
                                "Unexpected scope dimensions."
                            );
                            let rgba = match kind {
                                ScopeKind::Rgb => planes.rgb,
                                ScopeKind::Luma => planes.luma,
                                ScopeKind::Parade => planes.parade,
                                ScopeKind::Vectorscope => planes.vectorscope,
                            };
                            Ok(ScopePlane {
                                rgba,
                                readback_bytes: ScopeSampler::byte_len(size),
                                valid_pixels: measurement.valid_pixels,
                                covered_pixels: measurement.effective_coverage,
                            })
                        });
                    let _ = send.send(result);
                });
                self.running = Some(Running::Cpu(receive));
                Ok(None)
            }
            Running::Cpu(result) => match result.try_recv() {
                Err(TryRecvError::Empty) => {
                    self.running = Some(Running::Cpu(result));
                    Ok(None)
                }
                result => Ok(Some(
                    result.context("Scope calculation was disconnected.")??,
                )),
            },
        }
    }
}
