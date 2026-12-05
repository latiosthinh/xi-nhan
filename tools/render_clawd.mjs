#!/usr/bin/env node
// Render Clawd CSS-animated SVGs -> transparent PNG frame atlases + manifest.json.
// Usage: node tools/render_clawd.mjs
import { readFileSync, writeFileSync, mkdirSync, readdirSync, rmSync, existsSync, copyFileSync } from 'node:fs';
import { spawn } from 'node:child_process';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';
import { fileURLToPath, pathToFileURL } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const SRC_DIR = path.join(ROOT, 'tools', 'clawd');
const OUT_DIR = path.join(ROOT, 'app', 'src', 'main', 'assets', 'clawd');
// G3: INTEGER pixels per SVG unit (2 -> the crab is ~30 px wide). A fractional
// scale (the old 64/45 ~= 1.42) lands every art pixel on 1-2 soft device
// pixels; at an integer scale every art pixel is an exact pixel block and the
// phone's nearest-neighbour upscale stays hard-edged. 3 px/unit was tested
// first in budget terms but 2 already gives hard pixels at ~half the atlas
// bytes, so 2 ships.
const PX_PER_UNIT = 2;
const FPS = 20;
const MAX_ATLAS = 4096; // Android bitmap limit

const BROWSERS = [
  'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
  'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
];

function findBrowser() {
  for (const p of BROWSERS) if (existsSync(p)) return p;
  throw new Error('No Edge/Chrome executable found');
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const T0 = Date.now();
const dbg = (msg) => console.log(`[+${((Date.now() - T0) / 1000).toFixed(1)}s] ${msg}`);

// ---------- minimal PNG codec (8-bit RGB/RGBA, non-interlaced) ----------
const CRC_TABLE = (() => {
  const t = new Uint32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    t[n] = c >>> 0;
  }
  return t;
})();

function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

function pngChunk(type, data) {
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length);
  const t = Buffer.from(type, 'ascii');
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(Buffer.concat([t, data])));
  return Buffer.concat([len, t, data, crc]);
}

function encodePng(w, h, rgba) {
  const stride = w * 4;
  const raw = Buffer.alloc((stride + 1) * h);
  for (let y = 0; y < h; y++) {
    raw[y * (stride + 1)] = 0; // filter: none (deterministic output)
    rgba.copy(raw, y * (stride + 1) + 1, y * stride, (y + 1) * stride);
  }
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(w, 0);
  ihdr.writeUInt32BE(h, 4);
  ihdr[8] = 8; // bit depth
  ihdr[9] = 6; // RGBA
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    pngChunk('IHDR', ihdr),
    pngChunk('IDAT', zlib.deflateSync(raw, { level: 9 })),
    pngChunk('IEND', Buffer.alloc(0)),
  ]);
}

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

// ---------- CDP ----------
class Cdp {
  constructor(ws) {
    this.ws = ws;
    this.id = 0;
    this.pending = new Map();
    ws.addEventListener('message', (ev) => {
      const m = JSON.parse(ev.data);
      if (m.id && this.pending.has(m.id)) {
        const { resolve, reject } = this.pending.get(m.id);
        this.pending.delete(m.id);
        if (m.error) reject(new Error(`${m.error.message}${m.error.data ? ' ' + m.error.data : ''}`));
        else resolve(m.result);
      }
    });
  }
  static async connect(url) {
    const ws = new WebSocket(url);
    await new Promise((resolve, reject) => {
      ws.addEventListener('open', resolve, { once: true });
      ws.addEventListener('error', reject, { once: true });
    });
    return new Cdp(ws);
  }
  send(method, params = {}, sessionId) {
    const id = ++this.id;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`CDP timeout: ${method}`));
      }, 30000);
      this.pending.set(id, {
        resolve: (v) => {
          clearTimeout(timer);
          resolve(v);
        },
        reject: (e) => {
          clearTimeout(timer);
          reject(e);
        },
      });
      this.ws.send(JSON.stringify({ id, method, params, ...(sessionId ? { sessionId } : {}) }));
    });
  }
}

async function launchBrowser() {
  const exe = findBrowser();
  const port = 9300 + Math.floor(Math.random() * 500);
  const userData = path.join(os.tmpdir(), `clawd-render-${process.pid}`);
  const child = spawn(
    exe,
    [
      '--headless=new',
      `--remote-debugging-port=${port}`,
      `--user-data-dir=${userData}`,
      '--no-first-run',
      '--no-default-browser-check',
      '--disable-extensions',
      '--disable-gpu',
      '--hide-scrollbars',
      '--force-device-scale-factor=1',
      '--window-size=800,800',
      // NOTE: do NOT pass --default-background-color here — it crashes the
      // renderer on Edge 158. Transparency comes from
      // Emulation.setDefaultBackgroundColorOverride instead.
      'about:blank',
    ],
    { stdio: 'ignore', windowsHide: true },
  );
  const deadline = Date.now() + 20000;
  let version = null;
  while (Date.now() < deadline) {
    try {
      const res = await fetch(`http://127.0.0.1:${port}/json/version`);
      if (res.ok) {
        version = await res.json();
        break;
      }
    } catch {
      /* retry */
    }
    await sleep(250);
  }
  if (!version) throw new Error('browser did not expose DevTools endpoint');
  const cdp = await Cdp.connect(version.webSocketDebuggerUrl);
  return { cdp, child, userData };
}

async function evaluate(cdp, sessionId, expression) {
  const r = await cdp.send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true }, sessionId);
  if (r.exceptionDetails) throw new Error(r.exceptionDetails.text || 'evaluate failed');
  return r.result.value;
}

async function waitForAnimations(cdp, sessionId) {
  for (let i = 0; i < 100; i++) {
    const n = await evaluate(cdp, sessionId, 'document.getAnimations().length');
    if (n > 0) return n;
    await sleep(50);
  }
  throw new Error('CSS animations never appeared');
}

// Derive cycle: LCM of per-animation periods (alternate doubles), delays -> warm-up.
function setupExpression(w, h) {
  return `(() => {
    const svg = document.documentElement;
    svg.setAttribute('width', ${w});
    svg.setAttribute('height', ${h});
    // G3: no anti-aliasing on shapes, no image smoothing before capture.
    svg.setAttribute('shape-rendering', 'crispEdges');
    svg.style.width = '${w}px';
    svg.style.height = '${h}px';
    svg.style.shapeRendering = 'crispEdges';
    svg.style.imageRendering = 'pixelated';
    const anims = document.getAnimations();
    for (const a of anims) a.pause();
    let maxDelay = 0;
    let allInfinite = true;
    const periods = [];
    const gcd = (x, y) => { x = Math.abs(x); y = Math.abs(y); while (y) { const t = y; y = x % y; x = t; } return x || 1; };
    for (const a of anims) {
      const t = a.effect.getTiming();
      const delay = (t.delay || 0) + (t.endDelay || 0);
      if (delay > maxDelay) maxDelay = delay;
      const dur = typeof t.duration === 'number' ? t.duration : 0;
      const mult = String(t.direction || 'normal').includes('alternate') ? 2 : 1;
      if (t.iterations === Infinity) periods.push(dur * mult);
      else { allInfinite = false; periods.push(delay + dur * t.iterations); }
    }
    let cycle = 1;
    for (const p of periods) {
      const pm = Math.max(1, Math.round(p));
      cycle = (cycle / gcd(cycle, pm)) * pm;
    }
    svg.getBoundingClientRect();
    return { cycle, maxDelay, count: anims.length, allInfinite };
  })()`;
}

function seekExpression(t) {
  // Seek, flush layout, then wait two animation frames so the compositor
  // commits the new state before Page.captureScreenshot (otherwise the
  // capture races the commit and grabs a stale frame -> nondeterministic PNGs).
  return `(() => {
    const t = ${t};
    for (const a of document.getAnimations()) { a.pause(); a.currentTime = t; }
    document.documentElement.getBoundingClientRect();
    return new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => resolve(true))));
  })()`;
}

async function captureFrame(cdp, sessionId, w, h) {
  // Capture until two consecutive screenshots are byte-identical: animations are
  // paused, so once a capture repeats, the compositor state is stable and the
  // output is deterministic across runs.
  let prev = null;
  let lastErr = null;
  for (let attempt = 0; attempt < 6; attempt++) {
    try {
      const shot = await cdp.send(
        'Page.captureScreenshot',
        {
          format: 'png',
          fromSurface: true,
          captureBeyondViewport: true,
          clip: { x: 0, y: 0, width: w, height: h, scale: 1 },
        },
        sessionId,
      );
      if (prev && prev === shot.data) return shot;
      prev = shot.data;
    } catch (e) {
      lastErr = e;
      await sleep(150); // compositor surface not ready yet right after target creation
    }
  }
  if (prev) {
    // Could not confirm stability; fall back to the last capture.
    return { data: prev };
  }
  throw lastErr || new Error('capture failed');
}

async function renderSvg(cdp, sessionId, file) {
  const stem = file.replace(/\.svg$/, '');
  const text = readFileSync(path.join(SRC_DIR, file), 'utf8');
  const vbMatch = text.match(/viewBox="([^"]+)"/);
  if (!vbMatch) throw new Error(`${file}: no viewBox`);
  const vb = vbMatch[1].split(/[\s,]+/).map(Number);
  // Integer viewBox dims only: one SVG unit = one art pixel = PX_PER_UNIT
  // render pixels, so art pixels land on exact pixel blocks (G3).
  if (!vb.every((v) => Number.isInteger(v))) throw new Error(`${file}: viewBox must be integral: ${vbMatch[1]}`);
  const srcW = vb[2] * PX_PER_UNIT;
  const srcH = vb[3] * PX_PER_UNIT;

  // Target is created directly at the file URL: navigating about:blank -> file://
  // detaches the flattened CDP session on some Chrome/Edge builds.
  await waitForAnimations(cdp, sessionId);
  const info = await evaluate(cdp, sessionId, setupExpression(srcW, srcH));
  dbg(`${stem}: setup cycle=${info.cycle} maxDelay=${info.maxDelay} anims=${info.count}`);
  if (!(info.cycle > 0) || !Number.isFinite(info.cycle)) throw new Error(`${file}: bad cycle ${info.cycle}`);

  const n = Math.max(1, Math.round(info.cycle / (1000 / FPS)));
  if (!Number.isFinite(n) || n > 4096) throw new Error(`${file}: bad frame count ${n}`);
  const step = info.cycle / n;
  // Cycle-aligned warm-up so delayed effects are past their delay before sampling.
  const warmup = Math.ceil(info.maxDelay / step) * step;

  // Pass 1: capture every frame at source size as RGBA.
  const frames = [];
  for (let i = 0; i < n; i++) {
    const t = warmup + i * step;
    await evaluate(cdp, sessionId, seekExpression(t));
    const shot = await captureFrame(cdp, sessionId, srcW, srcH);
    const frame = decodePng(Buffer.from(shot.data, 'base64'));
    if (frame.w !== srcW || frame.h !== srcH) {
      throw new Error(`${file}: frame ${i} is ${frame.w}x${frame.h}, expected ${srcW}x${srcH}`);
    }
    const rgba = Buffer.alloc(srcW * srcH * 4);
    if (frame.channels === 4) {
      frame.data.copy(rgba);
    } else {
      for (let p = 0; p < srcW * srcH; p++) {
        rgba[p * 4] = frame.data[p * 3];
        rgba[p * 4 + 1] = frame.data[p * 3 + 1];
        rgba[p * 4 + 2] = frame.data[p * 3 + 2];
        rgba[p * 4 + 3] = 255;
      }
    }
    frames.push(rgba);
    if ((i + 1) % 100 === 0 || i === n - 1) dbg(`${stem}: frame ${i + 1}/${n}`);
  }

  // Pass 2: crop to the union of non-transparent pixel bounds across ALL
  // frames, snapped to whole SVG units so every art pixel lands on an exact
  // pixel block (G3).
  let minX = srcW;
  let minY = srcH;
  let maxX = -1;
  let maxY = -1;
  for (const rgba of frames) {
    for (let y = 0; y < srcH; y++) {
      for (let x = 0; x < srcW; x++) {
        if (rgba[(y * srcW + x) * 4 + 3] !== 0) {
          if (x < minX) minX = x;
          if (x > maxX) maxX = x;
          if (y < minY) minY = y;
          if (y > maxY) maxY = y;
        }
      }
    }
  }
  if (maxX < 0) {
    // Fully transparent animation: keep the whole source frame.
    minX = 0;
    minY = 0;
    maxX = srcW - 1;
    maxY = srcH - 1;
  }
  const x0 = Math.floor(minX / PX_PER_UNIT) * PX_PER_UNIT;
  const y0 = Math.floor(minY / PX_PER_UNIT) * PX_PER_UNIT;
  const x1 = Math.min(srcW, Math.ceil((maxX + 1) / PX_PER_UNIT) * PX_PER_UNIT); // exclusive
  const y1 = Math.min(srcH, Math.ceil((maxY + 1) / PX_PER_UNIT) * PX_PER_UNIT);
  const frameWidth = x1 - x0;
  const frameHeight = y1 - y0;

  // G6: body (torso) bounds, in FRAME PIXELS (crop-relative).
  //
  // Method: per frame take the bounding box of the torso-coloured pixels
  // (the dominant fully-opaque colour across the animation is the crab's
  // body fill; transient effects like Z's, the thought bubble, waves and
  // tools use other colours or fade), then take the median of those box
  // edges across frames. The median keeps the torso stable for animations
  // that jump/bob (happy, notification: a plain pixel intersection there is
  // degenerate), and equals the intersection for the stationary ones.
  //
  // Fallbacks (documented): if no stable torso colour is found or the
  // result is degenerate, use the intersection of the per-frame
  // non-transparent bounds; if that is empty too, the full frame.
  const pxCount = srcW * srcH;
  const hist = new Map();
  for (const rgba of frames) {
    for (let p = 0; p < pxCount; p++) {
      if (rgba[p * 4 + 3] === 255) {
        const key = (rgba[p * 4] << 16) | (rgba[p * 4 + 1] << 8) | rgba[p * 4 + 2];
        hist.set(key, (hist.get(key) || 0) + 1);
      }
    }
  }
  let mode = -1;
  let modeCount = 0;
  for (const [key, count] of hist) {
    if (count > modeCount) {
      mode = key;
      modeCount = count;
    }
  }
  const COLOR_TOL = 48; // Manhattan RGB distance: torso fill + its shading
  const median = (arr) => {
    const s = [...arr].sort((a, b) => a - b);
    return s[Math.floor(s.length / 2)];
  };
  let body = null;
  if (mode >= 0) {
    const mr = (mode >> 16) & 255;
    const mg = (mode >> 8) & 255;
    const mb = mode & 255;
    const edges = [];
    for (const rgba of frames) {
      let fx0 = srcW;
      let fy0 = srcH;
      let fx1 = -1;
      let fy1 = -1;
      for (let y = 0; y < srcH; y++) {
        for (let x = 0; x < srcW; x++) {
          const p = (y * srcW + x) * 4;
          if (rgba[p + 3] < 128) continue;
          if (
            Math.abs(rgba[p] - mr) + Math.abs(rgba[p + 1] - mg) + Math.abs(rgba[p + 2] - mb) <=
            COLOR_TOL
          ) {
            if (x < fx0) fx0 = x;
            if (x > fx1) fx1 = x;
            if (y < fy0) fy0 = y;
            if (y > fy1) fy1 = y;
          }
        }
      }
      if (fx1 >= 0) edges.push([fx0, fy0, fx1, fy1]);
    }
    if (edges.length > 0) {
      const bx0 = median(edges.map((e) => e[0]));
      const by0 = median(edges.map((e) => e[1]));
      const bx1 = median(edges.map((e) => e[2]));
      const by1 = median(edges.map((e) => e[3]));
      const w = bx1 - bx0 + 1;
      const h = by1 - by0 + 1;
      if (w >= 3 * PX_PER_UNIT && h >= 3 * PX_PER_UNIT) {
        body = { x: bx0 - x0, y: by0 - y0, w, h };
      }
    }
  }
  if (!body) {
    // Fallback 1: intersection of per-frame non-transparent bounds.
    let ix0 = 0;
    let iy0 = 0;
    let ix1 = srcW - 1;
    let iy1 = srcH - 1;
    for (const rgba of frames) {
      let fx0 = srcW;
      let fy0 = srcH;
      let fx1 = -1;
      let fy1 = -1;
      for (let y = 0; y < srcH; y++) {
        for (let x = 0; x < srcW; x++) {
          if (rgba[(y * srcW + x) * 4 + 3] !== 0) {
            if (x < fx0) fx0 = x;
            if (x > fx1) fx1 = x;
            if (y < fy0) fy0 = y;
            if (y > fy1) fy1 = y;
          }
        }
      }
      if (fx1 >= 0) {
        ix0 = Math.max(ix0, fx0);
        iy0 = Math.max(iy0, fy0);
        ix1 = Math.min(ix1, fx1);
        iy1 = Math.min(iy1, fy1);
      }
    }
    if (ix1 - ix0 + 1 >= 3 * PX_PER_UNIT && iy1 - iy0 + 1 >= 3 * PX_PER_UNIT) {
      body = { x: ix0 - x0, y: iy0 - y0, w: ix1 - ix0 + 1, h: iy1 - iy0 + 1 };
      dbg(`${stem}: torso-colour body degenerate, used bounds intersection`);
    } else {
      // Fallback 2: full frame.
      body = { x: 0, y: 0, w: frameWidth, h: frameHeight };
      dbg(`${stem}: no stable body bounds, using full frame`);
    }
  }

  const maxCols = Math.floor(MAX_ATLAS / frameWidth);
  const maxRows = Math.floor(MAX_ATLAS / frameHeight);
  let columns = Math.min(n, maxCols);
  if (Math.ceil(n / columns) > maxRows) columns = Math.min(n, Math.ceil(n / maxRows));
  const rows = Math.ceil(n / columns);
  const atlasW = columns * frameWidth;
  const atlasH = rows * frameHeight;
  const atlas = Buffer.alloc(atlasW * atlasH * 4);

  for (let i = 0; i < n; i++) {
    const src = frames[i];
    const col = i % columns;
    const row = Math.floor(i / columns);
    for (let y = 0; y < frameHeight; y++) {
      const srcOff = ((y0 + y) * srcW + x0) * 4;
      const dstOff = (row * frameHeight + y) * atlasW * 4 + col * frameWidth * 4;
      src.copy(atlas, dstOff, srcOff, srcOff + frameWidth * 4);
    }
  }

  const fps = Math.round((n / info.cycle) * 100000) / 100;
  const r2 = (v) => Math.round(v * 100) / 100;
  const crop = {
    // SVG units; the crop is snapped to the whole-unit grid.
    x: r2(vb[0] + x0 / PX_PER_UNIT),
    y: r2(vb[1] + y0 / PX_PER_UNIT),
    w: r2(frameWidth / PX_PER_UNIT),
    h: r2(frameHeight / PX_PER_UNIT),
  };
  const manifest = {
    frameWidth,
    frameHeight,
    fps,
    frameCount: n,
    columns,
    loop: info.allInfinite,
    scale: PX_PER_UNIT,
    atlas: { width: atlasW, height: atlasH },
    crop,
    // G6: torso bounds in FRAME PIXELS (crop-relative), see above.
    body: { x: body.x, y: body.y, w: body.w, h: body.h },
    // G11/G20: canonical torso centre (SVG 7.5, 9.5 — torso rect x 2..13,
    // y 6..13, same in every SVG) in FRAME PIXELS (crop-relative), floats
    // allowed. Same formula as ClawdManifest's derived anchor.
    anchor: { x: r2((7.5 - crop.x) * PX_PER_UNIT), y: r2((9.5 - crop.y) * PX_PER_UNIT) },
    viewBox: { x: r2(vb[0]), y: r2(vb[1]), w: r2(vb[2]), h: r2(vb[3]) },
  };

  const outDir = path.join(OUT_DIR, stem);
  mkdirSync(outDir, { recursive: true });
  writeFileSync(path.join(outDir, 'frames.png'), encodePng(atlasW, atlasH, atlas));
  writeFileSync(path.join(outDir, 'manifest.json'), JSON.stringify(manifest, null, 2) + '\n');

  return {
    stem,
    frameWidth,
    frameHeight,
    frameCount: n,
    fps,
    columns,
    atlasW,
    atlasH,
    crop: manifest.crop,
    body: manifest.body,
    scale: PX_PER_UNIT,
    cycle: info.cycle,
    animations: info.count,
  };
}

async function main() {
  const files = readdirSync(SRC_DIR).filter((f) => f.endsWith('.svg')).sort();
  if (files.length === 0) throw new Error(`no SVGs in ${SRC_DIR}`);
  rmSync(OUT_DIR, { recursive: true, force: true });
  mkdirSync(OUT_DIR, { recursive: true });
  copyFileSync(path.join(SRC_DIR, 'LICENSE.txt'), path.join(OUT_DIR, 'LICENSE.txt'));

  const { cdp, child, userData } = await launchBrowser();
  dbg(`browser launched (${path.basename(findBrowser())})`);
  const results = [];
  try {
    for (const file of files) {
      const { targetId } = await cdp.send('Target.createTarget', {
        url: pathToFileURL(path.join(SRC_DIR, file)).href,
      });
      const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true });
      await cdp.send(
        'Emulation.setDeviceMetricsOverride',
        { width: 800, height: 800, deviceScaleFactor: 1, mobile: false },
        sessionId,
      );
      await cdp.send(
        'Emulation.setDefaultBackgroundColorOverride',
        { color: { r: 0, g: 0, b: 0, a: 0 } },
        sessionId,
      );
      const r = await renderSvg(cdp, sessionId, file);
      results.push(r);
      await cdp.send('Target.closeTarget', { targetId }).catch(() => {});
      dbg(
        `${r.stem}: done ${r.frameWidth}x${r.frameHeight} ${r.scale}px/unit crop=(${r.crop.x},${r.crop.y},${r.crop.w},${r.crop.h}) body=(${r.body.x},${r.body.y},${r.body.w},${r.body.h}) ${r.frameCount}f cycle=${r.cycle}ms anims=${r.animations} atlas=${r.atlasW}x${r.atlasH}`,
      );
    }
  } finally {
    try {
      await cdp.send('Browser.close');
    } catch {
      /* ignore */
    }
    try {
      child.kill();
    } catch {
      /* ignore */
    }
    try {
      rmSync(userData, { recursive: true, force: true });
    } catch {
      /* ignore */
    }
  }
  console.log(`rendered ${results.length} animations -> ${path.relative(ROOT, OUT_DIR)}`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
