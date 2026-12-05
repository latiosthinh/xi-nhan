#!/usr/bin/env node
// Offline pixel-exact G20 clip check (no device needed).
//
// For EVERY frame of the 11 tile animations (all stems except
// clawd-disconnected): decode that cell of frames.png, place it with the
// TILE rule (5 device px per art unit, torso centre at (viewW/2,
// viewH/2 + 13dp), density 3) inside a 60 dp wide clip box, and assert that
// no non-transparent pixel touches the clip edge.
//
// Two tile heights are checked:
//   - 192 px (64 dp, projects-home tile): any violation exits non-zero.
//   - 171 px (57 dp, in-project session tile): top/bottom overflow is
//     INFORMATIONAL only (the 64 dp fit math may clip tall effects at 57 dp;
//     reported honestly).
//
// Also prints each animation's max content extents relative to the torso
// centre in art units, for citing in gate evidence.
//
// Usage: node tools/check_clawd_clip.mjs
import { readFileSync, readdirSync, existsSync } from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const CLAWD_DIR = path.join(ROOT, 'app', 'src', 'main', 'assets', 'clawd');

// G20 placement constants (mirror ClawdPlacement.kt / ClawdManifest.kt).
const DENSITY = 3;
const BOX_W_PX = Math.round(60 * DENSITY); // 60 dp creature area
const TILE_PX_PER_UNIT = 5; // device px per art unit
const TORSO_X = 7.5; // canonical torso centre, art units
const TORSO_Y = 9.5;
const ANCHOR_BELOW_DP = 13; // torso centre below view centre, dp
const HEIGHTS = [
  { px: Math.round(64 * DENSITY), label: '64dp', hard: true },
  { px: Math.round(57 * DENSITY), label: '57dp', hard: false },
];
const SKIP = new Set(['clawd-disconnected']); // banner-only stem
const EPS = 1e-9;

// ---------- minimal PNG decode crib (from tools/render_clawd.mjs) ----------
function decodePng(buf) {
  if (buf.readUInt32BE(0) !== 0x89504e47) throw new Error('not a PNG');
  let pos = 8;
  let w = 0;
  let h = 0;
  let ct = 0;
  let bd = 0;
  const idat = [];
  while (pos + 8 <= buf.length) {
    const len = buf.readUInt32BE(pos);
    const type = buf.toString('ascii', pos + 4, pos + 8);
    const data = buf.subarray(pos + 8, pos + 8 + len);
    pos += 12 + len;
    if (type === 'IHDR') {
      w = data.readUInt32BE(0);
      h = data.readUInt32BE(4);
      bd = data[8];
      ct = data[9];
      if (data[12] !== 0) throw new Error('interlaced PNG unsupported');
    } else if (type === 'IDAT') idat.push(data);
    else if (type === 'IEND') break;
  }
  if (bd !== 8 || (ct !== 6 && ct !== 2)) throw new Error(`unsupported PNG (depth=${bd} color=${ct})`);
  const bpp = ct === 6 ? 4 : 3;
  const stride = w * bpp;
  const raw = zlib.inflateSync(Buffer.concat(idat));
  const out = Buffer.alloc(stride * h);
  let prev = Buffer.alloc(stride);
  let p = 0;
  for (let y = 0; y < h; y++) {
    const filter = raw[p++];
    const line = Buffer.from(raw.subarray(p, p + stride));
    p += stride;
    if (filter === 1) {
      for (let i = bpp; i < stride; i++) line[i] = (line[i] + line[i - bpp]) & 0xff;
    } else if (filter === 2) {
      for (let i = 0; i < stride; i++) line[i] = (line[i] + prev[i]) & 0xff;
    } else if (filter === 3) {
      for (let i = 0; i < stride; i++) {
        const a = i >= bpp ? line[i - bpp] : 0;
        line[i] = (line[i] + ((a + prev[i]) >> 1)) & 0xff;
      }
    } else if (filter === 4) {
      for (let i = 0; i < stride; i++) {
        const a = i >= bpp ? line[i - bpp] : 0;
        const b = prev[i];
        const c = i >= bpp ? prev[i - bpp] : 0;
        const pa = Math.abs(b - c);
        const pb = Math.abs(a - c);
        const pc = Math.abs(a + b - 2 * c);
        const pr = pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
        line[i] = (line[i] + pr) & 0xff;
      }
    } else if (filter !== 0) throw new Error(`bad PNG filter ${filter}`);
    line.copy(out, y * stride);
    prev = line;
  }
  return { w, h, channels: bpp, data: out };
}

// ---------- helpers ----------
const r2 = (v) => Math.round(v * 100) / 100;

/** Alpha bounding box of one atlas cell (row-major), or null when empty. */
function cellExtent(png, frameW, frameH, col, row) {
  let minX = frameW;
  let minY = frameH;
  let maxX = -1;
  let maxY = -1;
  const { w, channels, data } = png;
  for (let y = 0; y < frameH; y++) {
    const base = ((row * frameH + y) * w + col * frameW) * channels;
    for (let x = 0; x < frameW; x++) {
      if (data[base + x * channels + 3] !== 0) {
        if (x < minX) minX = x;
        if (x > maxX) maxX = x;
        if (y < minY) minY = y;
        if (y > maxY) maxY = y;
      }
    }
  }
  return maxX < 0 ? null : { minX, minY, maxX, maxY };
}

/**
 * Dest pixels painted by source pixel [sx, sx+1) under nearest-neighbour
 * scaling by `factor` with integer origin `left`: dest centre c+0.5 samples
 * source floor((c+0.5-left)/factor), so c spans [v0, v1).
 */
function paintedRange(sx, left, factor) {
  const v0 = sx * factor + left - 0.5;
  const v1 = (sx + 1) * factor + left - 0.5;
  return [Math.ceil(v0 - EPS), Math.ceil(v1 - EPS) - 1];
}

function anchorOf(m) {
  if (m.anchor) return { x: m.anchor.x, y: m.anchor.y };
  if (!m.crop) throw new Error('manifest has neither anchor nor crop');
  return { x: (TORSO_X - m.crop.x) * m.scale, y: (TORSO_Y - m.crop.y) * m.scale };
}

// ---------- run ----------
const stems = readdirSync(CLAWD_DIR)
  .filter((s) => existsSync(path.join(CLAWD_DIR, s, 'manifest.json')) && !SKIP.has(s))
  .sort();

console.log(`clawd clip check: TILE rule in a 60dp (${BOX_W_PX}px) clip box at density ${DENSITY}`);
let hardViolations = 0;

for (const stem of stems) {
  const m = JSON.parse(readFileSync(path.join(CLAWD_DIR, stem, 'manifest.json'), 'utf8'));
  const anchor = anchorOf(m);
  const factor = TILE_PX_PER_UNIT / m.scale;
  if ((m.frameWidth * TILE_PX_PER_UNIT) % m.scale !== 0 || (m.frameHeight * TILE_PX_PER_UNIT) % m.scale !== 0) {
    throw new Error(`${stem}: G20 tile dest not whole pixels (frame ${m.frameWidth}x${m.frameHeight} scale ${m.scale})`);
  }
  const png = decodePng(readFileSync(path.join(CLAWD_DIR, stem, 'frames.png')));

  // Union alpha bbox over EVERY frame of the animation.
  let minX = m.frameWidth;
  let minY = m.frameHeight;
  let maxX = -1;
  let maxY = -1;
  let emptyFrames = 0;
  for (let i = 0; i < m.frameCount; i++) {
    const e = cellExtent(png, m.frameWidth, m.frameHeight, i % m.columns, Math.floor(i / m.columns));
    if (!e) {
      emptyFrames++;
      continue;
    }
    if (e.minX < minX) minX = e.minX;
    if (e.minY < minY) minY = e.minY;
    if (e.maxX > maxX) maxX = e.maxX;
    if (e.maxY > maxY) maxY = e.maxY;
  }
  if (maxX < 0) throw new Error(`${stem}: every frame is transparent`);

  // Max content extents relative to the torso centre, art units.
  const ex0 = r2((minX - anchor.x) / m.scale);
  const ex1 = r2((maxX + 1 - anchor.x) / m.scale);
  const ey0 = r2((minY - anchor.y) / m.scale);
  const ey1 = r2((maxY + 1 - anchor.y) / m.scale);
  console.log(`${stem}: extents x [${ex0}, ${ex1}] y [${ey0}, ${ey1}] art units rel torso centre` +
    (emptyFrames ? ` (${emptyFrames} empty frames)` : ''));

  for (const { px: boxH, label, hard } of HEIGHTS) {
    const left = Math.round(BOX_W_PX / 2 - anchor.x * factor);
    const top = Math.round(boxH / 2 + ANCHOR_BELOW_DP * DENSITY - anchor.y * factor);
    // Painted dest ranges are monotone in source px: extremes at the bbox.
    const [c0] = paintedRange(minX, left, factor);
    const [, c1] = paintedRange(maxX, left, factor);
    const [r0] = paintedRange(minY, top, factor);
    const [, r1] = paintedRange(maxY, top, factor);

    if (hard) {
      const touch = [];
      if (c0 <= 0) touch.push(`left (${c0}px past edge)`);
      if (c1 >= BOX_W_PX - 1) touch.push(`right (${c1 - BOX_W_PX + 1}px past edge)`);
      if (r0 <= 0) touch.push(`top (${r0}px past edge)`);
      if (r1 >= boxH - 1) touch.push(`bottom (${r1 - boxH + 1}px past edge)`);
      if (touch.length) {
        hardViolations++;
        console.log(`  ${label} ${boxH}px: VIOLATION touches ${touch.join(', ')}`);
      } else {
        console.log(`  ${label} ${boxH}px: OK, edge margins L${c0}px R${BOX_W_PX - 1 - c1}px T${r0}px B${boxH - 1 - r1}px`);
      }
    } else {
      const topOver = Math.max(0, -(top + minY * factor));
      const bottomOver = Math.max(0, top + (maxY + 1) * factor - boxH);
      console.log(
        `  ${label} ${boxH}px: INFORMATIONAL overflow top ${r2(topOver / DENSITY)}dp (${r2(topOver)}px)` +
          ` bottom ${r2(bottomOver / DENSITY)}dp (${r2(bottomOver)}px)`,
      );
    }
  }
}

console.log('');
if (hardViolations) {
  console.log(`64dp clip check FAILED: ${hardViolations} animation(s) touch the clip edge`);
  process.exitCode = 1;
} else {
  console.log(`64dp clip check passed for all ${stems.length} tile animations (57dp overflow is informational)`);
}
