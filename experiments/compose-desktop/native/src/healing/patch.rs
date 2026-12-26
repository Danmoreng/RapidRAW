use rayon::prelude::*;

const NO_NEIGHBOR: u32 = u32::MAX;

struct Level {
    width: u32,
    height: u32,
    coords: Vec<(u32, u32)>,
    unknown: Vec<bool>,
    values: Vec<[f32; 3]>,
}

impl Level {
    fn find(&self, x: i64, y: i64) -> Option<usize> {
        if x < 0 || y < 0 || x >= self.width as i64 || y >= self.height as i64 {
            return None;
        }
        self.coords.binary_search(&(y as u32, x as u32)).ok()
    }
}

fn build_level(
    width: u32,
    height: u32,
    unknown_coords: Vec<(u32, u32)>,
    known_value: impl Fn(u32, u32) -> [f32; 3] + Sync,
) -> Level {
    let is_unknown = |y: u32, x: u32| unknown_coords.binary_search(&(y, x)).is_ok();

    let mut ring: Vec<(u32, u32)> = unknown_coords
        .par_iter()
        .flat_map_iter(|&(y, x)| {
            let mut candidates = Vec::with_capacity(4);
            if x > 0 {
                candidates.push((y, x - 1));
            }
            if x + 1 < width {
                candidates.push((y, x + 1));
            }
            if y > 0 {
                candidates.push((y - 1, x));
            }
            if y + 1 < height {
                candidates.push((y + 1, x));
            }
            candidates
                .into_iter()
                .filter(|&(ny, nx)| !is_unknown(ny, nx))
        })
        .collect();
    ring.par_sort_unstable();
    ring.dedup();

    let mut coords = Vec::with_capacity(unknown_coords.len() + ring.len());
    let mut unknown = Vec::with_capacity(coords.capacity());
    let (mut a, mut b) = (0, 0);
    while a < unknown_coords.len() || b < ring.len() {
        if b >= ring.len() || (a < unknown_coords.len() && unknown_coords[a] < ring[b]) {
            coords.push(unknown_coords[a]);
            unknown.push(true);
            a += 1;
        } else {
            coords.push(ring[b]);
            unknown.push(false);
            b += 1;
        }
    }

    let values = coords
        .par_iter()
        .zip(unknown.par_iter())
        .map(|(&(y, x), &is_unknown)| {
            if is_unknown {
                [0.0; 3]
            } else {
                known_value(x, y)
            }
        })
        .collect();

    Level {
        width,
        height,
        coords,
        unknown,
        values,
    }
}

fn relax(level: &mut Level, omega: f32, max_iterations: usize, tolerance: f32) {
    let cells: Vec<(u32, [u32; 4])> = (0..level.coords.len())
        .into_par_iter()
        .filter(|&i| level.unknown[i])
        .map(|i| {
            let (y, x) = level.coords[i];
            let (x, y) = (x as i64, y as i64);
            let neighbors = [(x - 1, y), (x + 1, y), (x, y - 1), (x, y + 1)]
                .map(|(nx, ny)| level.find(nx, ny).map_or(NO_NEIGHBOR, |n| n as u32));
            (i as u32, neighbors)
        })
        .collect();
    let (red, black): (Vec<_>, Vec<_>) = cells.into_iter().partition(|&(i, _)| {
        let (y, x) = level.coords[i as usize];
        (x + y) % 2 == 0
    });

    for _ in 0..max_iterations {
        let mut max_delta = 0.0f32;
        for cells in [&red, &black] {
            let values = &level.values;
            let updates: Vec<([f32; 3], f32)> = cells
                .par_iter()
                .map(|&(i, neighbors)| {
                    let mut sum = [0.0f32; 3];
                    let mut count = 0.0f32;
                    for n in neighbors {
                        if n != NO_NEIGHBOR {
                            let v = values[n as usize];
                            sum[0] += v[0];
                            sum[1] += v[1];
                            sum[2] += v[2];
                            count += 1.0;
                        }
                    }
                    let current = values[i as usize];
                    if count == 0.0 {
                        return (current, 0.0);
                    }
                    let mut next = current;
                    let mut delta = 0.0f32;
                    for c in 0..3 {
                        next[c] = current[c] + omega * (sum[c] / count - current[c]);
                        delta = delta.max((next[c] - current[c]).abs());
                    }
                    (next, delta)
                })
                .collect();
            for (&(i, _), (value, delta)) in cells.iter().zip(updates) {
                level.values[i as usize] = value;
                max_delta = max_delta.max(delta);
            }
        }
        if max_delta < tolerance {
            break;
        }
    }
}

pub(super) fn solve_patch_correction(
    img_w: u32,
    img_h: u32,
    positions: Vec<(u32, u32)>,
    difference: impl Fn(i64, i64) -> [f32; 3] + Sync,
    tolerance: f32,
) -> impl Fn(u32, u32) -> [f32; 3] + Sync {
    let mut levels = vec![build_level(img_w, img_h, positions, |x, y| {
        difference(x as i64, y as i64)
    })];

    while levels.len() < 12 {
        let fine = levels.last().unwrap();
        let unknown_count = fine.unknown.iter().filter(|&&u| u).count();
        if unknown_count <= 256 {
            break;
        }
        let scale = 1i64 << levels.len();
        let mut parents: Vec<(u32, u32)> = fine
            .coords
            .iter()
            .zip(&fine.unknown)
            .filter(|&(_, &u)| u)
            .map(|(&(y, x), _)| (y / 2, x / 2))
            .collect();
        parents.par_sort_unstable();
        parents.dedup();
        let width = fine.width.div_ceil(2);
        let height = fine.height.div_ceil(2);
        levels.push(build_level(width, height, parents, |x, y| {
            let x0 = x as i64 * scale;
            let y0 = y as i64 * scale;
            let x1 = (x0 + scale).min(img_w as i64);
            let y1 = (y0 + scale).min(img_h as i64);
            let mut sum = [0.0f32; 3];
            for sy in y0..y1 {
                for sx in x0..x1 {
                    let d = difference(sx, sy);
                    sum[0] += d[0];
                    sum[1] += d[1];
                    sum[2] += d[2];
                }
            }
            let n = ((x1 - x0) * (y1 - y0)).max(1) as f32;
            [sum[0] / n, sum[1] / n, sum[2] / n]
        }));
    }

    let coarsest = levels.last_mut().unwrap();
    let (mut ring_sum, mut ring_count) = ([0.0f32; 3], 0.0f32);
    for (v, _) in coarsest
        .values
        .iter()
        .zip(&coarsest.unknown)
        .filter(|(_, u)| !**u)
    {
        for c in 0..3 {
            ring_sum[c] += v[c];
        }
        ring_count += 1.0;
    }
    let ring_mean = ring_sum.map(|s| s / ring_count.max(1.0));
    for (v, _) in coarsest
        .values
        .iter_mut()
        .zip(&coarsest.unknown)
        .filter(|(_, u)| **u)
    {
        *v = ring_mean;
    }
    relax(coarsest, 1.85, 2000, tolerance);

    for index in (0..levels.len() - 1).rev() {
        let (fine_levels, coarse_levels) = levels.split_at_mut(index + 1);
        let fine = &mut fine_levels[index];
        let coarse = &coarse_levels[0];
        let guesses: Vec<(usize, [f32; 3])> = (0..fine.coords.len())
            .into_par_iter()
            .filter(|&i| fine.unknown[i])
            .map(|i| {
                let (y, x) = fine.coords[i];
                let parent = coarse
                    .find((x / 2) as i64, (y / 2) as i64)
                    .map_or([0.0; 3], |p| coarse.values[p]);
                let cx = (x as f32 + 0.5) / 2.0 - 0.5;
                let cy = (y as f32 + 0.5) / 2.0 - 0.5;
                let x0 = cx.floor();
                let y0 = cy.floor();
                let fx = cx - x0;
                let fy = cy - y0;
                let at = |dx: i64, dy: i64| {
                    coarse
                        .find(x0 as i64 + dx, y0 as i64 + dy)
                        .map_or(parent, |p| coarse.values[p])
                };
                let (v00, v10, v01, v11) = (at(0, 0), at(1, 0), at(0, 1), at(1, 1));
                let mut out = [0.0f32; 3];
                for c in 0..3 {
                    let top = v00[c] + (v10[c] - v00[c]) * fx;
                    let bottom = v01[c] + (v11[c] - v01[c]) * fx;
                    out[c] = top + (bottom - top) * fy;
                }
                (i, out)
            })
            .collect();
        for (i, value) in guesses {
            fine.values[i] = value;
        }
        relax(fine, 1.9, if index == 0 { 150 } else { 80 }, tolerance);
    }

    let finest = levels.swap_remove(0);
    move |x, y| {
        finest
            .find(x as i64, y as i64)
            .map_or([0.0; 3], |i| finest.values[i])
    }
}
