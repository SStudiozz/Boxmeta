// Drishya Tiny in the browser: Flan-T5-Base encoder -> 212M video transformer (25 Euler steps, CFG 5) -> TAEW2.2 decoder.
// Everything runs on the device with onnxruntime-web (WebGPU, WASM fallback). Model files are fetched once and kept in
// the browser's Cache Storage. The sampler mirrors drishya/pipeline.py `sample_latents`, for text-to-video and for
// image-to-video (a photo as the first frame: TAEW2.2's encoder gives its latent, loaded only when a photo is added).
import * as ort from "https://cdn.jsdelivr.net/npm/onnxruntime-web@1.30.0/dist/ort.webgpu.min.mjs";
import { AutoTokenizer, env as tjsEnv } from "https://cdn.jsdelivr.net/npm/@huggingface/transformers@4.3.0/dist/transformers.min.js";

export const ORT_VERSION = "1.30.0";
export const DEFAULT_BASE = "https://huggingface.co/udgamlabs/Drishya-Tiny/resolve/main/onnx/";
export const TOKENIZER = { repo: "Xenova/flan-t5-base", revision: "c6a1b98a4a35e1063d88edaceef4dc52cf3b2784" };
// Weights are stored as fp16 and cast to fp32 inside each graph: half the download, fp32 maths (full fp16 compute gave
// NaNs on WebGPU). bytes are shown before the download starts; the real Content-Length is used once it arrives.
export const FILES = {
  text: { name: "flan_t5_base_encoder.onnx", bytes: 219487367 },
  // the generator with a `cond` input (0 text-to-video, 1 image-to-video); with cond 0 its output is identical to
  // drishya_tiny_dit.onnx (no cond input), which it replaces
  dit: { name: "drishya_tiny_dit_cond.onnx", bytes: 425712830 },
  dec: { name: "taew2_2_decoder.onnx", bytes: 19903284 },
  enc: { name: "taew2_2_encoder.onnx", bytes: 3039523 },  // image-to-video only, fetched on the first photo
};
export const MARK = "AI-generated · Drishya Tiny";
const CACHE = "drishya-tiny-onnx-v2";
const C = 48, T = 5, S = 16, N = C * T * S * S, L = 77, D = 768, FRAMES = 17, H = 256, W = 256, SS = S * S;

ort.env.wasm.wasmPaths = `https://cdn.jsdelivr.net/npm/onnxruntime-web@${ORT_VERSION}/dist/`;
ort.env.wasm.numThreads = self.crossOriginIsolated ? Math.min(8, navigator.hardwareConcurrency || 4) : 1;

// ---- seeded noise: mulberry32 uniforms -> Box-Muller pairs (tools/onnx_pipeline.py does the same in Python) ----
export function mulberry32(a) {
  return function () {
    a |= 0; a = (a + 0x6D2B79F5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}
export function gaussianNoise(seed, n = N) {
  const r = mulberry32(seed >>> 0), out = new Float32Array(n);
  for (let i = 0; i < n; i += 2) {
    const u1 = 1 - r(), u2 = r(), rad = Math.sqrt(-2 * Math.log(u1));
    out[i] = rad * Math.cos(2 * Math.PI * u2); out[i + 1] = rad * Math.sin(2 * Math.PI * u2);
  }
  return out;
}
export function timesteps(steps, shift = 5) {
  const ts = [];
  for (let i = 0; i <= steps; i++) { const t = 1 - i / steps; ts.push(shift * t / (1 + (shift - 1) * t)); }
  return ts;
}

// ---- downloads with progress, kept in Cache Storage ----
// Files are stored in 64 MB parts: Chrome refused one 425 MB Cache entry ("Unexpected internal error") but takes parts.
// No big Blobs: headless Chrome could not read back a 425 MB Blob (NotReadableError), so bytes go into one Uint8Array.
const PART = 64 * 1024 * 1024;
async function cacheRead(cache, url) {
  const meta = await cache.match(`${url}?parts`);
  if (!meta) return null;
  const { n, size } = await meta.json(), out = new Uint8Array(size);
  let off = 0;
  for (let i = 0; i < n; i++) {
    const r = await cache.match(`${url}?part=${i}`);
    if (!r) return null;
    const part = new Uint8Array(await r.arrayBuffer());
    if (off + part.byteLength > size) return null;
    out.set(part, off); off += part.byteLength;
  }
  return off === size ? out : null;
}
async function cacheWrite(cache, url, bytes) {
  const n = Math.ceil(bytes.byteLength / PART);
  for (let i = 0; i < n; i++) await cache.put(`${url}?part=${i}`, new Response(bytes.slice(i * PART, (i + 1) * PART)));
  await cache.put(`${url}?parts`, new Response(JSON.stringify({ n, size: bytes.byteLength }), { headers: { "content-type": "application/json" } }));
}

async function fetchCached(url, onProgress) {
  let cache = null;
  try { cache = await caches.open(CACHE); } catch { /* no Cache API (private mode): download every time */ }
  let hit = null;
  try { hit = cache && (await cacheRead(cache, url)); } catch (e) { console.warn("cache read failed", e); }
  if (hit) { onProgress(hit.byteLength, hit.byteLength, true); return hit; }
  const res = await fetch(url, { mode: "cors" });
  if (!res.ok) throw new Error(`${res.status} for ${url}`);
  const total = Number(res.headers.get("content-length")) || 0;
  const reader = res.body.getReader();
  let buf = new Uint8Array(total || PART), got = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    if (got + value.byteLength > buf.byteLength) { const nb = new Uint8Array(Math.max(buf.byteLength * 2, got + value.byteLength)); nb.set(buf.subarray(0, got)); buf = nb; }
    buf.set(value, got); got += value.byteLength; onProgress(got, total || got, false);
  }
  const bytes = got === buf.byteLength ? buf : buf.slice(0, got);
  if (cache) { try { await cacheWrite(cache, url, bytes); } catch (e) { console.warn("cache put failed", e); } }
  return bytes;
}

// ---- photo -> 256x256 RGB, as pipeline.py encode_image: centre square crop, then Pillow's BICUBIC resize ----
// Pillow's resampling (Resample.c) re-done: separable bicubic (a = -0.5) with the kernel widened by the scale factor
// (antialiasing), 22-bit fixed-point weights, a horizontal pass to 8-bit, then a vertical pass to 8-bit.
const PB = 22;
function bicubic(x) {
  const a = -0.5; x = Math.abs(x);
  if (x < 1) return ((a + 2) * x - (a + 3)) * x * x + 1;
  if (x < 2) return (((x - 5) * x + 8) * x - 4) * a;
  return 0;
}
function coeffs(inSize, outSize) {
  const scale = inSize / outSize, fs = Math.max(scale, 1), support = 2 * fs, ss = 1 / fs, out = [];
  for (let xx = 0; xx < outSize; xx++) {
    const center = (xx + 0.5) * scale;
    let xmin = Math.trunc(center - support + 0.5); if (xmin < 0) xmin = 0;
    let xmax = Math.trunc(center + support + 0.5); if (xmax > inSize) xmax = inSize;
    xmax -= xmin;
    const k = new Float64Array(xmax); let ww = 0;
    for (let x = 0; x < xmax; x++) { const w = bicubic((x + xmin - center + 0.5) * ss); k[x] = w; ww += w; }
    const ki = new Int32Array(xmax);
    for (let x = 0; x < xmax; x++) {
      const v = ww !== 0 ? k[x] / ww : k[x];
      ki[x] = v < 0 ? Math.trunc(-0.5 + v * (1 << PB)) : Math.trunc(0.5 + v * (1 << PB));
    }
    out.push({ xmin, k: ki });
  }
  return out;
}
const clip8 = (v) => (v >= 255 * (1 << PB) + (1 << PB) ? 255 : v <= 0 ? 0 : Math.min(255, Math.floor(v / (1 << PB))));
// rgba: Uint8ClampedArray (w*h*4) -> Uint8Array (ow*oh*3)
function pilResize(rgba, w, h, ow, oh) {
  let src = rgba, sw = w, sc = 4;
  if (ow !== w) {
    const cs = coeffs(w, ow), tmp = new Uint8Array(ow * h * 3);
    for (let y = 0; y < h; y++) for (let xx = 0; xx < ow; xx++) {
      const { xmin, k } = cs[xx];
      for (let ch = 0; ch < 3; ch++) {
        let acc = 1 << (PB - 1);
        for (let x = 0; x < k.length; x++) acc += src[(y * sw + xmin + x) * sc + ch] * k[x];
        tmp[(y * ow + xx) * 3 + ch] = clip8(acc);
      }
    }
    src = tmp; sw = ow; sc = 3;
  }
  const out = new Uint8Array(ow * oh * 3);
  if (oh !== h) {
    const cs = coeffs(h, oh);
    for (let yy = 0; yy < oh; yy++) {
      const { xmin: ymin, k } = cs[yy];
      for (let x = 0; x < ow; x++) for (let ch = 0; ch < 3; ch++) {
        let acc = 1 << (PB - 1);
        for (let y = 0; y < k.length; y++) acc += src[((ymin + y) * sw + x) * sc + ch] * k[y];
        out[(yy * ow + x) * 3 + ch] = clip8(acc);
      }
    }
  } else {
    for (let p = 0; p < ow * oh; p++) for (let ch = 0; ch < 3; ch++) out[p * 3 + ch] = src[p * sc + ch];
  }
  return out;
}

// File/Blob/ImageBitmap -> { rgb: Uint8Array(256*256*3) } prepared exactly like the Python package (no colour-profile
// conversion, like Pillow). Runs locally; the photo is never uploaded.
export async function prepareImage(source) {
  const bmp = source instanceof ImageBitmap ? source
    : await createImageBitmap(source, { colorSpaceConversion: "none", premultiplyAlpha: "none" });
  const w = bmp.width, h = bmp.height, s = Math.min(w, h), x0 = Math.floor((w - s) / 2), y0 = Math.floor((h - s) / 2);
  const cv = document.createElement("canvas"); cv.width = s; cv.height = s;
  const g = cv.getContext("2d", { willReadFrequently: true });
  g.imageSmoothingEnabled = false; g.drawImage(bmp, x0, y0, s, s, 0, 0, s, s);
  const px = g.getImageData(0, 0, s, s).data;
  // Pillow's convert("RGB") drops alpha without compositing; canvas keeps the colour of opaque pixels unchanged
  return { rgb: pilResize(px, s, s, W, H), size: [w, h] };
}

function tagWebGpuExecutionError(error) {
  const tagged = new Error(error?.message || String(error));
  tagged.name = error?.name || "WebGpuExecutionError";
  tagged.cause = error;
  tagged.drishyaWebGpuError = true;
  return tagged;
}

export class DrishyaWeb {
  constructor(base = DEFAULT_BASE, { forceWasm = false } = {}) {
    this.base = base.endsWith("/") ? base : base + "/"; this.stats = {}; this.forceWasm = forceWasm;
  }

  async plan() {
    this.webgpu = !this.forceWasm && !!navigator.gpu && !!(await navigator.gpu.requestAdapter().catch(() => null));
    this.files = [FILES.text, FILES.dit, FILES.dec];
    this.totalBytes = this.files.reduce((s, f) => s + f.bytes, 0);
    return { webgpu: this.webgpu, totalBytes: this.totalBytes };
  }

  async load(onProgress) {
    if (!this.files) await this.plan();
    const t0 = performance.now();
    let fromCache = true;
    // Load each ONNX file sequentially. Keeping all three 665 MB buffers alive at once
    // caused avoidable peak memory pressure on phones.
    const total = this.files.reduce((sum, f) => sum + f.bytes, 0);
    let completed = 0;
    this.stats.bytes = 0;
    for (const [i, f] of this.files.entries()) {
      let buffer = await fetchCached(this.base + f.name, (g, t, cached) => {
        fromCache = fromCache && cached;
        onProgress?.(completed + g, total || completed + t);
      });
      this.stats.bytes += buffer.byteLength;
      completed += buffer.byteLength;
      // Don't keep download buffers for models which have already been handed to ORT.
      if (i === 0) this.text = await ort.InferenceSession.create(buffer, { executionProviders: ["wasm"], graphOptimizationLevel: "all" });
      if (i === 1) this.ditBuffer = buffer;
      if (i === 2) this.decBuffer = buffer;
      buffer = null;
    }
    this.stats.downloadMs = performance.now() - t0; this.stats.fromCache = fromCache;
    tjsEnv.allowLocalModels = false;
    this.tok = await AutoTokenizer.from_pretrained(TOKENIZER.repo, { revision: TOKENIZER.revision });
    const opts = (eps) => ({ executionProviders: eps, graphOptimizationLevel: "all" });
    const t1 = performance.now();
    const ditBytes = this.ditBuffer, decBytes = this.decBuffer;
    this.ditBuffer = null; this.decBuffer = null;
    try {
      const providers = this.webgpu ? ["webgpu", "wasm"] : ["wasm"];
      this.dit = await ort.InferenceSession.create(ditBytes, opts(providers));
      this.dec = await ort.InferenceSession.create(decBytes, opts(providers));
      this.stats.backend = this.webgpu ? "WebGPU" : "WebAssembly";
    } catch (gpuError) {
      if (!this.webgpu) throw gpuError;
      try { await this.dit?.release(); } catch {}
      try { await this.dec?.release(); } catch {}
      this.dit = await ort.InferenceSession.create(ditBytes, opts(["wasm"]));
      this.dec = await ort.InferenceSession.create(decBytes, opts(["wasm"]));
      this.webgpu = false;
      this.stats.backend = "WebAssembly (WebGPU fallback)";
      this.stats.webgpuFallbackReason = String(gpuError?.message || gpuError);
    }
    this.stats.sessionMs = performance.now() - t1;
    this.null = null;
    return this.stats;
  }

  // Recreate the large generator and decoder on WASM if WebGPU fails during inference.
  async switchToWasmFallback() {
    if (!this.webgpu) return;
    try { await this.dit?.release(); } catch {}
    try { await this.dec?.release(); } catch {}
    try { await this.enc?.release(); } catch {}
    this.enc = null;
    this.encP = null;
    const opts = { executionProviders: ["wasm"], graphOptimizationLevel: "all" };
    let bytes = await fetchCached(this.base + FILES.dit.name, () => {});
    this.dit = await ort.InferenceSession.create(bytes, opts);
    bytes = null;
    let decoderBytes = await fetchCached(this.base + FILES.dec.name, () => {});
    this.dec = await ort.InferenceSession.create(decoderBytes, opts);
    decoderBytes = null;
    this.webgpu = false;
    this.stats.backend = "WebAssembly (runtime fallback)";
  }

  // the photo encoder (image-to-video), fetched and cached only when a photo is first used
  loadEncoder(onProgress) {
    if (!this.encP) {
      this.encP = (async () => {
        if (this.webgpu === undefined) await this.plan();
        const t0 = performance.now();
        const buf = await fetchCached(this.base + FILES.enc.name, (g, t) => onProgress?.(g, t));
        try {
          this.enc = await ort.InferenceSession.create(buf, {
            executionProviders: this.webgpu ? ["webgpu", "wasm"] : ["wasm"], graphOptimizationLevel: "all" });
        } catch (error) {
          if (this.webgpu) throw tagWebGpuExecutionError(error);
          throw error;
        }
        this.stats.encoderBytes = buf.byteLength; this.stats.encoderLoadMs = performance.now() - t0;
        return this.enc;
      })().catch((e) => { this.encP = null; throw e; });
    }
    return this.encP;
  }

  // 256x256 RGB (Uint8Array) -> first-frame latent (48*1*16*16 floats, Drishya's normalised space)
  async encodeImage(rgb) {
    await this.loadEncoder();
    let out;
    try {
      out = await this.enc.run({ image: new ort.Tensor("float32", Float32Array.from(rgb), [H, W, 3]) });
    } catch (error) {
      if (this.webgpu) throw tagWebGpuExecutionError(error);
      throw error;
    }
    const f = out.first.data;
    return f instanceof Float32Array ? f : Float32Array.from(f);
  }

  async encode(text) {
    const untruncated = this.tok(text, { truncation: false });
    const tokenCount = untruncated.input_ids.data.length;
    if (tokenCount > L) throw new Error("Prompt is " + tokenCount + " tokens; Drishya Tiny accepts at most " + L + ". Shorten this scene prompt.");
    const e = this.tok(text, { padding: "max_length", max_length: L, truncation: true });
    const ids = BigInt64Array.from(e.input_ids.data, (v) => BigInt(v));
    const am = BigInt64Array.from(e.attention_mask.data, (v) => BigInt(v));
    const out = await this.text.run({
      input_ids: new ort.Tensor("int64", ids, [1, L]), attention_mask: new ort.Tensor("int64", am, [1, L]),
    });
    const h = out.last_hidden_state.data;
    return { h: h instanceof Float32Array ? h : Float32Array.from(h), mask: Uint8Array.from(am, (v) => Number(v)), ids: Array.from(ids, Number) };
  }

  // image: optional 256x256 RGB Uint8Array from prepareImage (image-to-video). returns { frames: Uint8Array RGB, timings }
  async generate(prompt, { steps = 25, cfg = 5, shift = 5, seed = 42, onStep, image = null } = {}) {
    const t0 = performance.now();
    let first = null, imageMs = 0;
    if (image) { const i0 = performance.now(); first = await this.encodeImage(image); imageMs = performance.now() - i0; }
    // x[:, :, :1] = first  (layout 1 x 48 x 5 x 16 x 16: the first 256 values of each channel)
    const pin = (x) => { if (first) for (let c = 0; c < C; c++) x.set(first.subarray(c * SS, (c + 1) * SS), c * T * SS); };
    const condT = new ort.Tensor("float32", Float32Array.of(first ? 1 : 0), [1]);
    const c = await this.encode(prompt);
    if (!this.null) this.null = await this.encode("");
    const txt = new Float32Array(2 * L * D); txt.set(c.h, 0); txt.set(this.null.h, L * D);
    const mask = new Uint8Array(2 * L); mask.set(c.mask, 0); mask.set(this.null.mask, L);
    const txtT = new ort.Tensor("float32", txt, [2, L, D]), maskT = new ort.Tensor("bool", mask, [2, L]);
    const cfgT = new ort.Tensor("float32", Float32Array.of(cfg), [1]);
    const tText = performance.now() - t0 - imageMs;
    const x = gaussianNoise(seed), ts = timesteps(steps, shift), stepMs = [];
    for (let i = 0; i < steps; i++) {
      const s0 = performance.now();
      pin(x);
      let out;
      try {
        out = await this.dit.run({
          x: new ort.Tensor("float32", x, [1, C, T, S, S]), t: new ort.Tensor("float32", Float32Array.of(ts[i]), [1]),
          txt: txtT, mask: maskT, cfg: cfgT, cond: condT,
        });
      } catch (error) {
        if (this.webgpu) throw tagWebGpuExecutionError(error);
        throw error;
      }
      const v = out.v.data, dt = ts[i + 1] - ts[i];
      for (let j = 0; j < N; j++) x[j] = x[j] + dt * v[j];
      stepMs.push(performance.now() - s0);
      onStep?.(i + 1, steps, stepMs[i]);
    }
    pin(x);
    const d0 = performance.now();
    let decoded;
    try {
      decoded = await this.dec.run({ z: new ort.Tensor("float32", x, [1, C, T, S, S]) });
    } catch (error) {
      if (this.webgpu) throw tagWebGpuExecutionError(error);
      throw error;
    }
    const fr = decoded.frames.data;
    const frames = new Uint8Array(fr.length);
    for (let j = 0; j < fr.length; j++) frames[j] = Math.min(255, Math.max(0, Math.round(fr[j])));
    const decodeMs = performance.now() - d0;
    const timings = { textMs: tText, imageMs, stepMs, decodeMs, totalMs: performance.now() - t0, steps, seed, ids: c.ids,
      mode: first ? "image-to-video" : "text-to-video" };
    return { frames, latents: x, timings };
  }
}

// Burn the visible label into each frame (same placement as add_mark in drishya/pipeline.py); returns ImageData[]
export function markedFrames(rgb, text = MARK) {
  const cv = document.createElement("canvas"); cv.width = W; cv.height = H;
  const g = cv.getContext("2d", { willReadFrequently: true }), out = [];
  for (let f = 0; f < FRAMES; f++) {
    const img = g.createImageData(W, H), o = f * H * W * 3;
    for (let p = 0; p < H * W; p++) {
      img.data[4 * p] = rgb[o + 3 * p]; img.data[4 * p + 1] = rgb[o + 3 * p + 1];
      img.data[4 * p + 2] = rgb[o + 3 * p + 2]; img.data[4 * p + 3] = 255;
    }
    g.putImageData(img, 0, 0);
    g.font = "11px system-ui, -apple-system, 'Segoe UI', sans-serif"; g.textBaseline = "alphabetic";
    const m = g.measureText(text), tw = Math.ceil(m.width), th = Math.ceil(m.actualBoundingBoxAscent + m.actualBoundingBoxDescent);
    g.fillStyle = "rgba(0,0,0,0.59)"; g.fillRect(4, H - th - 12, tw + 8, th + 8);
    g.fillStyle = "rgba(255,255,255,0.9)"; g.fillText(text, 8, H - 8 - Math.ceil(m.actualBoundingBoxDescent));
    out.push(g.getImageData(0, 0, W, H));
  }
  return out;
}

// Record the clip once to WebM at 8 fps with MediaRecorder; resolves to a Blob
export function recordWebM(frames, fps = 8) {
  return new Promise((resolve, reject) => {
    const cv = document.createElement("canvas"); cv.width = W; cv.height = H;
    const g = cv.getContext("2d"), stream = cv.captureStream(0), track = stream.getVideoTracks()[0];
    const type = ["video/webm;codecs=vp9", "video/webm;codecs=vp8", "video/webm"].find((t) => MediaRecorder.isTypeSupported(t));
    if (!type) return reject(new Error("This browser cannot record WebM."));
    const rec = new MediaRecorder(stream, { mimeType: type, videoBitsPerSecond: 4e6 }), chunks = [];
    rec.ondataavailable = (e) => e.data.size && chunks.push(e.data);
    rec.onstop = () => resolve(new Blob(chunks, { type: "video/webm" }));
    rec.start();
    let i = 0;
    const tick = () => {
      if (i === frames.length) { setTimeout(() => rec.stop(), 1000 / fps); return; }
      g.putImageData(frames[i++], 0, 0); track.requestFrame?.(); setTimeout(tick, 1000 / fps);
    };
    tick();
  });
}


// Generate the planned two-second scenes as one streamed WebM. Later scenes use the
// previous segment's final RGB frame as Drishya's image-to-video conditioning frame.
// Store each generated frame as a small WebP blob, then encode the final timeline.
// This keeps model inference time out of the video timestamps and avoids retaining
// hundreds of full-resolution ImageData objects for long videos.
async function frameToWebp(imageData, canvas, context) {
  context.putImageData(imageData, 0, 0);
  const webp = await new Promise((resolve) => canvas.toBlob(resolve, "image/webp", 0.82));
  if (webp) return webp;
  const png = await new Promise((resolve) => canvas.toBlob(resolve, "image/png"));
  if (!png) throw new Error("The browser could not encode a generated frame.");
  return png;
}

export async function recordWebMFromBlobs(frameBlobs, fps = 8, { signal = null, onProgress = () => {} } = {}) {
  if (!Array.isArray(frameBlobs) || frameBlobs.length === 0) throw new Error("There are no generated frames to assemble.");
  const canvas = document.createElement("canvas");
  canvas.width = W; canvas.height = H;
  const context = canvas.getContext("2d");
  if (!context) throw new Error("Could not create the video assembly canvas.");
  const stream = canvas.captureStream(0);
  const track = stream.getVideoTracks()[0];
  if (!track || typeof track.requestFrame !== "function") {
    throw new Error("This WebView cannot timestamp assembled video frames; update Android System WebView.");
  }
  const mimeType = ["video/webm;codecs=vp9", "video/webm;codecs=vp8", "video/webm"]
    .find((type) => MediaRecorder.isTypeSupported(type));
  if (!mimeType) throw new Error("This WebView cannot encode WebM video.");
  const recorder = new MediaRecorder(stream, { mimeType, videoBitsPerSecond: 2_000_000 });
  const chunks = [];
  const stopped = new Promise((resolve, reject) => {
    recorder.ondataavailable = (event) => { if (event.data?.size) chunks.push(event.data); };
    recorder.onerror = (event) => reject(event.error || new Error("WebM recording failed."));
    recorder.onstop = () => resolve(new Blob(chunks, { type: mimeType }));
  });
  const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
  try {
    recorder.start(1000);
    for (let index = 0; index < frameBlobs.length; index++) {
      if (signal?.aborted) throw new DOMException("Generation cancelled.", "AbortError");
      const bitmap = await createImageBitmap(frameBlobs[index]);
      try {
        context.drawImage(bitmap, 0, 0, W, H);
      } finally {
        bitmap.close?.();
      }
      track.requestFrame();
      onProgress(index + 1, frameBlobs.length);
      await wait(1000 / fps);
    }
    recorder.stop();
    return { blob: await stopped, mimeType };
  } catch (error) {
    if (recorder.state !== "inactive") recorder.stop();
    try { await stopped; } catch {}
    throw error;
  } finally {
    for (const item of stream.getTracks()) item.stop();
  }
}

// Generate sequential two-second scenes. The previous segment's final RGB frame
// conditions the next segment, while the final WebM is assembled on a clean
// fixed-rate timeline after inference has finished (no multi-minute gaps).
function openFrameDatabase() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open("boxmeta-drishya-frame-cache", 1);
    request.onupgradeneeded = () => {
      const db = request.result;
      if (!db.objectStoreNames.contains("frames")) db.createObjectStore("frames");
    };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error || new Error("Could not open the temporary frame store."));
  });
}

function frameStoreRequest(db, mode, operation) {
  return new Promise((resolve, reject) => {
    const tx = db.transaction("frames", mode);
    const store = tx.objectStore("frames");
    let request;
    try { request = operation(store); } catch (error) { reject(error); return; }
    tx.oncomplete = () => resolve(request?.result);
    tx.onerror = () => reject(tx.error || request?.error || new Error("Frame storage failed."));
    tx.onabort = () => reject(tx.error || new Error("Frame storage was aborted."));
  });
}

function imageDataToBlob(canvas, context, imageData) {
  return new Promise((resolve, reject) => {
    context.putImageData(imageData, 0, 0);
    canvas.toBlob((blob) => {
      if (blob) resolve(blob);
      else reject(new Error("Could not compress a generated frame for temporary storage."));
    }, "image/webp", 0.9);
  });
}

/**
 * Generate each segment first, persisting compressed frames as they finish. Then encode the final
 * WebM in a separate real-time pass. This prevents slow inference from inserting frozen gaps into
 * the exported clip, while keeping only one decoded frame resident during final assembly.
 */
export async function generateSequenceWebM(drishya, scenes, {
  steps = 10, seed = 42, signal = null, onProgress = () => {}, onScene = () => {},
  onStep = () => {}, onAssemble = () => {}, fps = 8,
} = {}) {
  if (!Array.isArray(scenes) || scenes.length === 0) throw new Error("No planned scenes were supplied.");
  if (typeof MediaRecorder === "undefined") throw new Error("MediaRecorder is unavailable in this WebView.");
  if (typeof indexedDB === "undefined") throw new Error("This WebView does not support temporary frame storage.");

  const frameCounts = scenes.map((scene) => Math.min(FRAMES, Math.ceil(Number(scene.durationSeconds || 2) * fps) + 1));
  const totalFrames = frameCounts.reduce((sum, count, index) => sum + count - (index > 0 ? 1 : 0), 0);
  const db = await openFrameDatabase();
  const canvas = document.createElement("canvas");
  canvas.width = W; canvas.height = H;
  const context = canvas.getContext("2d", { willReadFrequently: true });
  if (!context) { db.close(); throw new Error("Could not create the video frame canvas."); }

  const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
  let previousFrame = null;
  let generatedMs = 0;
  let storedFrames = 0;
  let recorder = null;
  let stream = null;

  try {
    await frameStoreRequest(db, "readwrite", (store) => store.clear());

    // Phase 1: expensive inference, saving each segment's frames into IndexedDB.
    for (let index = 0; index < scenes.length; index++) {
      if (signal?.aborted) throw new DOMException("Generation cancelled.", "AbortError");
      const scene = scenes[index];
      onScene(index + 1, scenes.length, { status: "Generating scene" }, drishya.stats.backend);
      const started = performance.now();
      const generationOptions = {
        steps, seed: (seed + index) >>> 0, image: previousFrame,
        onStep: (step, count, stepMs) => {
          if (signal?.aborted) throw new DOMException("Generation cancelled.", "AbortError");
          onStep(index, step, count, stepMs);
        },
      };
      let result;
      try {
        result = await drishya.generate(String(scene.prompt || ""), generationOptions);
      } catch (error) {
        if (!drishya.webgpu || !error?.drishyaWebGpuError || signal?.aborted) throw error;
        onScene(index + 1, scenes.length, { status: "Retrying on WASM", error: String(error?.message || error) }, "Switching to WASM fallback");
        await drishya.switchToWasmFallback();
        result = await drishya.generate(String(scene.prompt || ""), generationOptions);
      }
      generatedMs += performance.now() - started;

      const rgb = result.frames;
      const frameCount = frameCounts[index];
      const lastFrameOffset = (frameCount - 1) * H * W * 3;
      previousFrame = rgb.slice(lastFrameOffset, lastFrameOffset + H * W * 3);
      const marked = markedFrames(rgb);
      for (let frame = index === 0 ? 0 : 1; frame < frameCount; frame++) {
        if (signal?.aborted) throw new DOMException("Generation cancelled.", "AbortError");
        const blob = await imageDataToBlob(canvas, context, marked[frame]);
        await frameStoreRequest(db, "readwrite", (store) => store.put(blob, index * FRAMES + frame));
        storedFrames++;
        onProgress(storedFrames, totalFrames * 2, index, "prepare");
      }
      onScene(index + 1, scenes.length, result.timings, drishya.stats.backend);
      // Drop references to the scene's decoded frames before starting the next inference pass.
      result = null;
    }

    if (signal?.aborted) throw new DOMException("Generation cancelled.", "AbortError");
    onAssemble(totalFrames);
    // Phase 2: encode the final video at a steady frame cadence after all inference is finished.
    stream = canvas.captureStream(0);
    let track = stream.getVideoTracks()[0];
    const manualFrameCapture = typeof track?.requestFrame === "function";
    if (!manualFrameCapture) {
      for (const item of stream.getTracks()) item.stop();
      stream = canvas.captureStream(fps);
      track = stream.getVideoTracks()[0];
    }
    if (!track) throw new Error("This WebView could not create a video capture track.");
    const mimeType = ["video/webm;codecs=vp9", "video/webm;codecs=vp8", "video/webm"]
      .find((type) => MediaRecorder.isTypeSupported(type));
    if (!mimeType) throw new Error("This WebView cannot encode WebM video.");
    recorder = new MediaRecorder(stream, { mimeType, videoBitsPerSecond: 2_000_000 });
    const chunks = [];
    const stopped = new Promise((resolve, reject) => {
      recorder.ondataavailable = (event) => { if (event.data?.size) chunks.push(event.data); };
      recorder.onerror = (event) => reject(event.error || new Error("WebM recording failed."));
      recorder.onstop = () => resolve(new Blob(chunks, { type: mimeType }));
    });
    recorder.start(1000);

    let encodedFrames = 0;
    for (let index = 0; index < scenes.length; index++) {
      const frameCount = frameCounts[index];
      const firstFrame = index === 0 ? 0 : 1;
      for (let frame = firstFrame; frame < frameCount; frame++) {
        if (signal?.aborted) throw new DOMException("Generation cancelled.", "AbortError");
        const key = index * FRAMES + frame;
        const blob = await frameStoreRequest(db, "readonly", (store) => store.get(key));
        if (!(blob instanceof Blob)) throw new Error("A generated frame is missing from temporary storage.");
        const bitmap = await createImageBitmap(blob);
        context.clearRect(0, 0, W, H);
        context.drawImage(bitmap, 0, 0, W, H);
        bitmap.close();
        if (manualFrameCapture) track.requestFrame();
        encodedFrames++;
        onProgress(totalFrames + encodedFrames, totalFrames * 2, index, "assemble");
        await wait(1000 / fps);
      }
    }
    recorder.stop();
    const blob = await stopped;
    onScene(scenes.length, scenes.length, { status: "Video encoding complete", totalMs: generatedMs }, drishya.stats.backend);
    return { blob, backend: drishya.stats.backend, generatedMs, frames: encodedFrames, mimeType };
  } catch (error) {
    if (recorder && recorder.state !== "inactive") recorder.stop();
    throw error;
  } finally {
    if (stream) for (const track of stream.getTracks()) track.stop();
    try { await frameStoreRequest(db, "readwrite", (store) => store.clear()); } catch {}
    db.close();
  }
}
