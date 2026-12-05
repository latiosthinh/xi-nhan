"""Validate the rendered Clawd SVG frame atlases under assets/clawd/."""

import json
import struct
import unittest
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CLAWD_DIR = ROOT / "app" / "src" / "main" / "assets" / "clawd"
SOURCE_LICENSE = ROOT / "tools" / "clawd" / "LICENSE.txt"

EXPECTED_STEMS = {
    "clawd-disconnected",
    "clawd-happy",
    "clawd-idle-living",
    "clawd-notification",
    "clawd-sleeping",
    "clawd-working-beacon",
    "clawd-working-building",
    "clawd-working-conducting",
    "clawd-working-debugger",
    "clawd-working-thinking",
    "clawd-working-typing",
    "clawd-working-wizard",
}

REQUIRED_FIELDS = (
    "frameWidth",
    "frameHeight",
    "fps",
    "frameCount",
    "columns",
    "loop",
    "scale",
    "atlas",
    "crop",
    "body",
    "anchor",
    "viewBox",
)
RECT_FIELDS = ("x", "y", "w", "h")
MAX_ATLAS = 4096
EPS = 0.011  # crop/viewBox values are rounded to 2 decimals


def decode_png(data: bytes):
    """Decode a non-interlaced 8-bit RGB/RGBA PNG -> (width, height, pixels)."""
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("not a PNG")
    pos = 8
    idat = b""
    width = height = None
    bit_depth = color_type = interlace = None
    while pos + 8 <= len(data):
        length, ctype = struct.unpack(">I4s", data[pos : pos + 8])
        chunk = data[pos + 8 : pos + 8 + length]
        pos += 12 + length
        if ctype == b"IHDR":
            width, height, bit_depth, color_type, _, _, interlace = struct.unpack(
                ">IIBBBBB", chunk
            )
        elif ctype == b"IDAT":
            idat += chunk
        elif ctype == b"IEND":
            break
    if bit_depth != 8 or color_type not in (2, 6) or interlace != 0:
        raise ValueError(f"unsupported PNG (depth={bit_depth} color={color_type})")
    channels = 4 if color_type == 6 else 3
    stride = width * channels
    raw = zlib.decompress(idat)
    out = bytearray(stride * height)
    prev = bytearray(stride)
    p = 0
    for y in range(height):
        filter_type = raw[p]
        p += 1
        line = bytearray(raw[p : p + stride])
        p += stride
        if filter_type == 1:
            for i in range(channels, stride):
                line[i] = (line[i] + line[i - channels]) & 0xFF
        elif filter_type == 2:
            for i in range(stride):
                line[i] = (line[i] + prev[i]) & 0xFF
        elif filter_type == 3:
            for i in range(stride):
                a = line[i - channels] if i >= channels else 0
                line[i] = (line[i] + ((a + prev[i]) >> 1)) & 0xFF
        elif filter_type == 4:
            for i in range(stride):
                a = line[i - channels] if i >= channels else 0
                b = prev[i]
                c = prev[i - channels] if i >= channels else 0
                pa, pb, pc = abs(b - c), abs(a - c), abs(a + b - 2 * c)
                if pa <= pb and pa <= pc:
                    pred = a
                elif pb <= pc:
                    pred = b
                else:
                    pred = c
                line[i] = (line[i] + pred) & 0xFF
        elif filter_type != 0:
            raise ValueError(f"bad PNG filter {filter_type}")
        out[y * stride : (y + 1) * stride] = line
        prev = line
    if channels == 3:
        rgba = bytearray(width * height * 4)
        for i in range(width * height):
            rgba[i * 4 : i * 4 + 3] = out[i * 3 : i * 3 + 3]
            rgba[i * 4 + 3] = 255
        return width, height, bytes(rgba)
    return width, height, bytes(out)


def slice_frame(pixels, atlas_w, frame_w, frame_h, col, row):
    """Extract one frame (row-major atlas) as bytes."""
    out = bytearray()
    for y in range(row * frame_h, (row + 1) * frame_h):
        base = (y * atlas_w + col * frame_w) * 4
        out += pixels[base : base + frame_w * 4]
    return bytes(out)


def frame_alpha_extent(frame, fw, fh):
    """Bounding box of non-transparent pixels in one RGBA frame, or None."""
    min_x, min_y, max_x, max_y = fw, fh, -1, -1
    for y in range(fh):
        for x in range(fw):
            if frame[(y * fw + x) * 4 + 3] != 0:
                min_x = min(min_x, x)
                max_x = max(max_x, x)
                min_y = min(min_y, y)
                max_y = max(max_y, y)
    if max_x < 0:
        return None
    return min_x, min_y, max_x, max_y


def frame_diff_sum(a, b):
    """Sum of per-byte absolute differences between two RGBA frames."""
    return sum(abs(x - y) for x, y in zip(a, b))


class ClawdAssetsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.manifest_paths = sorted(CLAWD_DIR.glob("*/manifest.json"))
        cls.manifests = {
            p.parent.name: json.loads(p.read_text(encoding="utf-8"))
            for p in cls.manifest_paths
        }

    def test_exactly_12_manifests(self):
        self.assertEqual(len(self.manifest_paths), 12)
        self.assertEqual(set(self.manifests), EXPECTED_STEMS)

    def test_manifest_required_fields(self):
        for stem, manifest in self.manifests.items():
            for field in REQUIRED_FIELDS:
                self.assertIn(field, manifest, f"{stem}: missing {field}")
            self.assertIsInstance(manifest["loop"], bool, stem)
            self.assertIn("width", manifest["atlas"], stem)
            self.assertIn("height", manifest["atlas"], stem)
            for rect_name in ("crop", "viewBox", "body"):
                rect = manifest[rect_name]
                for field in RECT_FIELDS:
                    self.assertIn(field, rect, f"{stem}: {rect_name} missing {field}")
                    self.assertIsInstance(rect[field], (int, float), f"{stem}: {rect_name}.{field}")

    def test_scale_is_integer_pixels_per_svg_unit(self):
        """G3: whole pixels per SVG unit; crop snapped to that unit grid."""
        for stem, manifest in self.manifests.items():
            scale = manifest["scale"]
            self.assertIsInstance(scale, int, f"{stem}: scale must be an integer")
            self.assertGreaterEqual(scale, 1, f"{stem}: scale must be >= 1")
            crop = manifest["crop"]
            # frame size in pixels == crop size in SVG units * scale
            self.assertAlmostEqual(
                manifest["frameWidth"], crop["w"] * scale, delta=EPS * scale, msg=stem
            )
            self.assertAlmostEqual(
                manifest["frameHeight"], crop["h"] * scale, delta=EPS * scale, msg=stem
            )
            # crop origin snapped to whole SVG units (viewBox origins are integral)
            vb = manifest["viewBox"]
            self.assertEqual(crop["x"], int(round(crop["x"])), f"{stem}: crop.x not whole units")
            self.assertEqual(crop["y"], int(round(crop["y"])), f"{stem}: crop.y not whole units")
            self.assertEqual(vb["x"], int(vb["x"]), stem)
            self.assertEqual(vb["y"], int(vb["y"]), stem)

    def test_body_bounds_within_frame_and_nonempty(self):
        """G6: torso bounds in frame pixels: non-empty and inside the cell."""
        for stem, manifest in self.manifests.items():
            body = manifest["body"]
            for field in RECT_FIELDS:
                self.assertIsInstance(body[field], int, f"{stem}: body.{field} must be int")
            self.assertGreater(body["w"], 0, f"{stem}: body width empty")
            self.assertGreater(body["h"], 0, f"{stem}: body height empty")
            self.assertGreaterEqual(body["x"], 0, stem)
            self.assertGreaterEqual(body["y"], 0, stem)
            self.assertLessEqual(body["x"] + body["w"], manifest["frameWidth"], stem)
            self.assertLessEqual(body["y"] + body["h"], manifest["frameHeight"], stem)

    def test_anchor_is_torso_centre_from_crop(self):
        """G11/G20: anchor == canonical torso centre (7.5, 9.5) in frame px."""
        for stem, manifest in self.manifests.items():
            anchor = manifest["anchor"]
            self.assertIn("x", anchor, stem)
            self.assertIn("y", anchor, stem)
            self.assertIsInstance(anchor["x"], (int, float), f"{stem}: anchor.x")
            self.assertIsInstance(anchor["y"], (int, float), f"{stem}: anchor.y")
            crop = manifest["crop"]
            scale = manifest["scale"]
            self.assertAlmostEqual(
                anchor["x"], (7.5 - crop["x"]) * scale, delta=EPS, msg=stem
            )
            self.assertAlmostEqual(
                anchor["y"], (9.5 - crop["y"]) * scale, delta=EPS, msg=stem
            )

    def test_same_scale_in_every_manifest(self):
        """G11: one pixels-per-unit for every animation."""
        scales = {m["scale"] for m in self.manifests.values()}
        self.assertEqual(len(scales), 1, f"mixed scale values: {scales}")

    def test_crop_inside_view_box(self):
        for stem, manifest in self.manifests.items():
            crop = manifest["crop"]
            vb = manifest["viewBox"]
            self.assertGreater(crop["w"], 0, stem)
            self.assertGreater(crop["h"], 0, stem)
            self.assertGreater(vb["w"], 0, stem)
            self.assertGreater(vb["h"], 0, stem)
            self.assertGreaterEqual(crop["x"], vb["x"] - EPS, stem)
            self.assertGreaterEqual(crop["y"], vb["y"] - EPS, stem)
            self.assertLessEqual(crop["x"] + crop["w"], vb["x"] + vb["w"] + EPS, stem)
            self.assertLessEqual(crop["y"] + crop["h"], vb["y"] + vb["h"] + EPS, stem)

    def test_frame_bounds_reasonable(self):
        for stem, manifest in self.manifests.items():
            fw = manifest["frameWidth"]
            fh = manifest["frameHeight"]
            fps = manifest["fps"]
            count = manifest["frameCount"]
            columns = manifest["columns"]
            self.assertIsInstance(fw, int, stem)
            self.assertIsInstance(fh, int, stem)
            self.assertGreater(fw, 0, stem)
            self.assertGreater(fh, 0, stem)
            self.assertLessEqual(fw, 512, stem)
            self.assertLessEqual(fh, 512, stem)
            self.assertGreater(fps, 0, stem)
            self.assertLessEqual(fps, 120, stem)
            self.assertGreaterEqual(count, 1, stem)
            self.assertLessEqual(count, 4096, stem)
            self.assertGreaterEqual(columns, 1, stem)
            self.assertLessEqual(columns, count, stem)
            rows = -(-count // columns)
            self.assertEqual(manifest["atlas"]["width"], columns * fw, stem)
            self.assertEqual(manifest["atlas"]["height"], rows * fh, stem)
            self.assertLessEqual(manifest["atlas"]["width"], MAX_ATLAS, stem)
            self.assertLessEqual(manifest["atlas"]["height"], MAX_ATLAS, stem)

    def test_atlas_matches_frame_cells(self):
        """frames.png dimensions must equal the manifest atlas (= cells * frame size)."""
        for stem, manifest in sorted(self.manifests.items()):
            png = CLAWD_DIR / stem / "frames.png"
            width, height, _ = decode_png(png.read_bytes())
            self.assertEqual(width, manifest["atlas"]["width"], stem)
            self.assertEqual(height, manifest["atlas"]["height"], stem)
            fw = manifest["frameWidth"]
            fh = manifest["frameHeight"]
            self.assertEqual(width % fw, 0, f"{stem}: atlas width not a whole number of cells")
            self.assertEqual(height % fh, 0, f"{stem}: atlas height not a whole number of cells")
            self.assertEqual(width // fw, manifest["columns"], stem)

    def test_cells_not_fully_transparent(self):
        """Every cropped cell must carry some visible content."""
        for stem, manifest in sorted(self.manifests.items()):
            png = CLAWD_DIR / stem / "frames.png"
            width, height, pixels = decode_png(png.read_bytes())
            fw = manifest["frameWidth"]
            fh = manifest["frameHeight"]
            columns = manifest["columns"]
            count = manifest["frameCount"]
            for i in range(count):
                frame = slice_frame(pixels, width, fw, fh, i % columns, i // columns)
                self.assertIsNotNone(
                    frame_alpha_extent(frame, fw, fh),
                    f"{stem}: frame {i} is fully transparent",
                )

    def test_frames_actually_change(self):
        for stem, manifest in sorted(self.manifests.items()):
            png = CLAWD_DIR / stem / "frames.png"
            width, height, pixels = decode_png(png.read_bytes())
            fw = manifest["frameWidth"]
            fh = manifest["frameHeight"]
            columns = manifest["columns"]
            count = manifest["frameCount"]
            frames = set()
            for i in range(count):
                col = i % columns
                row = i // columns
                frames.add(slice_frame(pixels, width, fw, fh, col, row))
            self.assertGreaterEqual(
                len(frames), 2, f"{stem}: only {len(frames)} distinct frame(s)"
            )

    def test_loop_seam_sane(self):
        """Frame n-1 -> frame 0 wrap must not jump more than the biggest inner step."""
        for stem, manifest in sorted(self.manifests.items()):
            self.assertTrue(manifest["loop"], f"{stem}: expected a looping animation")
            png = CLAWD_DIR / stem / "frames.png"
            width, height, pixels = decode_png(png.read_bytes())
            fw = manifest["frameWidth"]
            fh = manifest["frameHeight"]
            columns = manifest["columns"]
            count = manifest["frameCount"]
            self.assertGreaterEqual(count, 2, stem)
            frames = [
                slice_frame(pixels, width, fw, fh, i % columns, i // columns)
                for i in range(count)
            ]
            steps = [
                frame_diff_sum(frames[i], frames[i + 1]) for i in range(count - 1)
            ]
            wrap = frame_diff_sum(frames[-1], frames[0])
            self.assertLessEqual(
                wrap, max(steps), f"{stem}: loop seam jumps {wrap} > max inner step {max(steps)}"
            )

    def test_frames_png_exists_and_nonempty(self):
        for stem in EXPECTED_STEMS:
            png = CLAWD_DIR / stem / "frames.png"
            self.assertTrue(png.is_file(), f"{stem}: frames.png missing")
            data = png.read_bytes()
            self.assertGreater(len(data), 0, f"{stem}: frames.png empty")
            self.assertEqual(data[:8], b"\x89PNG\r\n\x1a\n", f"{stem}: not a PNG")

    def test_license_byte_identical(self):
        source = SOURCE_LICENSE.read_bytes()
        shipped = (CLAWD_DIR / "LICENSE.txt").read_bytes()
        self.assertEqual(shipped, source)


if __name__ == "__main__":
    unittest.main()
