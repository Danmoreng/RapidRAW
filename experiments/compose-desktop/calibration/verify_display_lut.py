#!/usr/bin/env python3
"""Compare Compose's display sRGB LUT with a CPU tetrahedral sampler."""

import argparse
from itertools import product
import json
from pathlib import Path
import struct
import subprocess

from canon_baseline import dimensions, pixels, write_json


SWATCHES = [
    *product((0, 255), repeat=3), (3, 7, 12), (12, 16, 28), (29, 32, 41),
    (32, 32, 32), (96, 96, 96), (128, 128, 128), (195, 195, 195), (247, 247, 247),
    (182, 121, 92), (219, 160, 125), (116, 73, 56), (51, 119, 86),
    (38, 123, 154), (209, 88, 32), (240, 217, 160), (248, 241, 250),
]


def write_cube(path, size, low, high, transform):
    with path.open("x") as out:
        out.write(f"LUT_3D_SIZE {size}\n")
        for label, bound in [("MIN", low), ("MAX", high)]:
            out.write(f"DOMAIN_{label} " + " ".join(map(str, bound)) + "\n")
        for b, g, r in product(range(size), repeat=3):
            node = [i / (size - 1) for i in (r, g, b)]
            out.write(" ".join(f"{v:.8f}" for v in transform(node)) + "\n")


def cube_sampler(path):
    size, low, high, data = None, [0.0] * 3, [1.0] * 3, []
    for line in path.read_text().splitlines():
        line = line.split("#", 1)[0].split()
        if not line or line[0] == "TITLE":
            continue
        if line[0] == "LUT_3D_SIZE":
            size = int(line[1])
        elif line[0] == "DOMAIN_MIN":
            low = list(map(float, line[1:]))
        elif line[0] == "DOMAIN_MAX":
            high = list(map(float, line[1:]))
        else:
            data.append(struct.unpack("3e", struct.pack("3e", *map(float, line))))
    if size is None or len(data) != size ** 3 or any(b <= a for a, b in zip(low, high)):
        raise ValueError(f"Unexpected cube format: {path}")

    def sample(color):
        position = [(size - 1) * min(1, max(0, (v - a) / (b - a)))
                    for v, a, b in zip(color, low, high)]
        corner = [int(v) for v in position]
        fractional = [v - i for v, i in zip(position, corner)]
        axes = sorted(range(3), key=lambda axis: fractional[axis], reverse=True)
        def node():
            return data[corner[0] + size * (corner[1] + size * corner[2])]

        last = node()
        result = list(last)
        for axis in axes:
            corner[axis] = min(corner[axis] + 1, size - 1)
            current = node()
            result = [v + (c - l) * fractional[axis] for v, c, l in zip(result, current, last)]
            last = current
        return [min(1, max(0, v)) for v in result]

    return sample


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("renderer", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("candidate", nargs="*", type=Path)
    args = parser.parse_args()
    args.work.mkdir(parents=True, exist_ok=False, mode=0o700)
    patch = 24
    width, height = patch * 6, patch * 4
    image = bytes(channel for y in range(height) for x in range(width)
                  for channel in SWATCHES[(y // patch) * 6 + x // patch])
    chart = args.work / "swatches.png"
    subprocess.run(["ffmpeg", "-v", "error", "-n", "-f", "rawvideo", "-pix_fmt", "rgb24",
                    "-s", f"{width}x{height}", "-i", "-", "-frames:v", "1", "-threads", "1",
                    str(chart)], input=image, check=True)

    def render(name, cube=None):
        path = args.work / f"{name}.tiff"
        cmd = [str(args.renderer.resolve()), str(chart), str(path), "basic"]
        if cube:
            cmd += ["0", str(cube)]
        report = json.loads(subprocess.check_output(cmd, text=True))
        if dimensions("ffprobe", path) != (width, height):
            raise ValueError("Unexpected export geometry")
        data = pixels("ffmpeg", path, width, height)
        samples = []
        for y in range(4):
            for x in range(6):
                center = (y * patch + patch // 2) * width + x * patch + patch // 2
                samples.append([v / 65535 for v in data[center * 3:center * 3 + 3]])
        return report, samples

    _, source = render("baseline")
    identity = args.work / "identity.cube"
    nonlinear = args.work / "nonlinear.cube"
    write_cube(identity, 2, [0] * 3, [1] * 3, lambda c: c)
    write_cube(nonlinear, 3, [0.05, 0.10, 0.15], [0.95, 0.90, 0.85],
               lambda c: [0.12 + 0.56 * c[1] * c[2], 0.2 + 0.7 * c[0] ** 2, 0.1 + 0.8 * c[1]])
    results = []
    for index, cube in enumerate([identity, nonlinear, *args.candidate]):
        sample = cube_sampler(cube)
        report, actual = render(f"lut-{index}", cube)
        expected = [sample(color) for color in source]
        maximum = max(abs(a - b) * 255 for x, y in zip(actual, expected, strict=True)
                      for a, b in zip(x, y, strict=True))
        results.append({"table": str(cube.resolve()), "max_rgb_code_error": maximum,
                        "swatches": len(actual), "renderer": report})
    write_json(args.work / "verification.json", results)
    if any(item["max_rgb_code_error"] > 2 for item in results):
        raise ValueError("GPU LUT exceeds the two-code tolerance")


if __name__ == "__main__":
    main()
