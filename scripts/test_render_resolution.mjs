import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const html = fs.readFileSync("Android/src/app/src/main/assets/tinygarden/index.html", "utf8");
const match = html.match(/<script>\s*([\s\S]*?)<\/script>/);
assert.ok(match, "renderScale bootstrap script must exist in index.html");
const bootstrap = match[1];

class Mock2DContext {
  transform = null;
  lastDrawImage = null;

  setTransform(...values) {
    this.transform = values;
  }

  drawImage(...values) {
    this.lastDrawImage = values;
  }
}

class MockOffscreenCanvas {
  constructor(width, height) {
    this.width = width;
    this.height = height;
    this.context2d = new Mock2DContext();
  }

  getContext(type) {
    if (type === "2d") return this.context2d;
    return null;
  }
}

function makeRuntime(search) {
  // Each VM needs its own HTMLCanvasElement constructor. The bootstrap patches
  // its prototype, so sharing one constructor across runtimes stacks the patch
  // repeatedly and makes later tests scale the same canvas more than once.
  class RuntimeHtmlCanvas {
    constructor(width, height) {
      this.width = width;
      this.height = height;
      this.context2d = new Mock2DContext();
      this.lastContextType = null;
    }

    getContext(type) {
      this.lastContextType = type;
      if (type === "2d") return this.context2d;
      if (type === "webgl" || type === "webgl2" || type === "experimental-webgl") {
        return { drawingBufferWidth: this.width, drawingBufferHeight: this.height };
      }
      return null;
    }
  }

  const window = { OffscreenCanvas: MockOffscreenCanvas };
  const context = vm.createContext({
    window,
    HTMLCanvasElement: RuntimeHtmlCanvas,
    URLSearchParams,
    location: { search },
    WeakMap,
    WeakSet,
    Math,
    Number,
    Reflect,
  });
  vm.runInContext(bootstrap, context, { filename: "tiny-garden-render-scale.js" });
  return { window, HTMLCanvas: RuntimeHtmlCanvas };
}

{
  const { window, HTMLCanvas } = makeRuntime("?renderScale=0.5");
  const canvas = new HTMLCanvas(256, 256);
  const ctx = canvas.getContext("2d");
  assert.equal(canvas.width, 128);
  assert.equal(canvas.height, 128);
  assert.deepEqual(Array.from(ctx.transform), [0.5, 0, 0, 0.5, 0, 0]);

  const offscreen = new window.OffscreenCanvas(256, 256);
  const offscreenContext = offscreen.getContext("2d");
  assert.equal(offscreen.width, 128);
  assert.equal(offscreen.height, 128);
  assert.deepEqual(Array.from(offscreenContext.transform), [0.5, 0, 0, 0.5, 0, 0]);

  ctx.drawImage(offscreen, 0, 0);
  assert.equal(ctx.lastDrawImage[0], offscreen);
  assert.deepEqual(Array.from(ctx.lastDrawImage.slice(1)), [0, 0, 256, 256]);
}

for (const type of ["webgl", "webgl2", "experimental-webgl"]) {
  const { HTMLCanvas } = makeRuntime("?renderScale=0.5");
  const canvas = new HTMLCanvas(256, 256);
  const gl = canvas.getContext(type);
  assert.equal(canvas.width, 128, type + " canvas width");
  assert.equal(canvas.height, 128, type + " canvas height");
  assert.equal(gl.drawingBufferWidth, 128, type + " drawing buffer width");
  assert.equal(gl.drawingBufferHeight, 128, type + " drawing buffer height");
}

{
  const { HTMLCanvas } = makeRuntime("?renderScale=0.75");
  const canvas = new HTMLCanvas(256, 128);
  canvas.getContext("webgl2");
  assert.equal(canvas.width, 192);
  assert.equal(canvas.height, 96);
}

{
  const { HTMLCanvas } = makeRuntime("?renderScale=1");
  const canvas = new HTMLCanvas(256, 256);
  const ctx = canvas.getContext("2d");
  assert.equal(canvas.width, 256);
  assert.equal(canvas.height, 256);
  assert.equal(ctx.transform, null, "native preset must not install a scale transform");
}

console.log("Canvas2D, OffscreenCanvas, WebGL, WebGL2, 75%, and native-resolution checks passed.");
