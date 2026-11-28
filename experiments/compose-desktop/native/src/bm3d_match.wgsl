struct Search {
    width: u32,
    height: u32,
    first_row: u32,
    threshold: f32,
}

@group(0) @binding(0) var y_plane: texture_2d<f32>;
@group(0) @binding(1) var cb_plane: texture_2d<f32>;
@group(0) @binding(2) var cr_plane: texture_2d<f32>;
@group(0) @binding(3) var<storage, read_write> groups: array<u32>;
@group(0) @binding(4) var<uniform> search: Search;

const THREADS: u32 = 128;
const BLOCK: u32 = 8;
const STRIDE: u32 = 6;
const WINDOW: u32 = 19;
const MARGIN: u32 = WINDOW / 2;
const TILE: u32 = WINDOW + BLOCK - 1;
const SORT_SIZE: u32 = 512;
const GROUP_SIZE: u32 = 16;

// A workgroup evaluates all candidate blocks around one reference. Cache their
// common source pixels once, including the outermost block's right/bottom edge.
var<workgroup> tile: array<vec3<f32>, TILE * TILE>;
var<workgroup> scores: array<f32, SORT_SIZE>;
var<workgroup> locations: array<u32, SORT_SIZE>;

fn distance(dx: u32, dy: u32) -> f32 {
    var ssd = vec3<f32>(0.0);
    for (var y = 0u; y < BLOCK; y++) {
        for (var x = 0u; x < BLOCK; x++) {
            let a = tile[(MARGIN + y) * TILE + MARGIN + x];
            let b = tile[(dy + y) * TILE + dx + x];
            let difference = a - b;
            ssd += difference * difference;
        }
    }
    let mean = ssd / f32(BLOCK * BLOCK);
    // RapidRAW's CPU matcher rejects a plane if its running, unnormalized
    // sum exceeds the remaining budget. Squared differences are nonnegative.
    let after_y = search.threshold - mean.x;
    let after_cb = search.threshold - (mean.x + mean.y);
    let total = mean.x + mean.y + mean.z;
    if ssd.x > search.threshold || ssd.y > after_y || ssd.z > after_cb || total >= search.threshold {
        return 1e30;
    }
    return total;
}

@compute @workgroup_size(THREADS)
fn find_groups(
    @builtin(workgroup_id) patch_group: vec3<u32>,
    @builtin(num_workgroups) grid: vec3<u32>,
    @builtin(local_invocation_index) lane: u32,
) {
    let center = vec2<u32>(patch_group.x, search.first_row + patch_group.y) * STRIDE;
    let top_left = vec2<i32>(center) - vec2<i32>(i32(MARGIN));
    let highest = vec2<i32>(i32(search.width) - 1, i32(search.height) - 1);
    for (var i = lane; i < TILE * TILE; i += THREADS) {
        let coord = clamp(top_left + vec2<i32>(i32(i % TILE), i32(i / TILE)), vec2<i32>(0), highest);
        tile[i] = vec3<f32>(textureLoad(y_plane, coord, 0).x,
            textureLoad(cb_plane, coord, 0).x, textureLoad(cr_plane, coord, 0).x);
    }
    workgroupBarrier();

    for (var i = lane; i < SORT_SIZE; i += THREADS) {
        scores[i] = 1e30;
        locations[i] = 0u;
        if i < WINDOW * WINDOW {
            let dx = i % WINDOW;
            let dy = i / WINDOW;
            let coord = top_left + vec2<i32>(i32(dx), i32(dy));
            if all(coord >= vec2<i32>(0)) && all(coord + vec2<i32>(i32(BLOCK) - 1) <= highest) {
                // The reference belongs to its group, including for ties.
                let score = select(distance(dx, dy), -1.0, dx == MARGIN && dy == MARGIN);
                scores[i] = score;
                if score < 1e30 {
                    locations[i] = u32(coord.y) * search.width + u32(coord.x) + 1u;
                }
            }
        }
    }
    workgroupBarrier();

    // Sort the candidate distances locally. Use linear position as the
    // tiebreaker so the output remains deterministic for identical patches.
    for (var length = 2u; length <= SORT_SIZE; length *= 2u) {
        for (var span = length / 2u; span > 0u; span /= 2u) {
            for (var pair = lane; pair < SORT_SIZE / 2u; pair += THREADS) {
                let a = (pair / span) * (2u * span) + pair % span;
                let b = a + span;
                let score_a = scores[a];
                let score_b = scores[b];
                let location_a = locations[a];
                let location_b = locations[b];
                let a_before_b = score_a < score_b || (score_a == score_b && location_a <= location_b);
                if a_before_b != ((a & length) == 0u) {
                    scores[a] = score_b;
                    scores[b] = score_a;
                    locations[a] = location_b;
                    locations[b] = location_a;
                }
            }
            workgroupBarrier();
        }
    }
    if lane < GROUP_SIZE {
        let index = (patch_group.y * grid.x + patch_group.x) * GROUP_SIZE;
        groups[index + lane] = locations[lane];
    }
}
