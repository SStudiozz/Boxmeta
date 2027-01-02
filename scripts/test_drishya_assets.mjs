import { readFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import path from "node:path";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const runtimePath = path.join(root, "Android/src/app/src/main/assets/videogen/drishya-web.js");
const htmlPath = path.join(root, "Android/src/app/src/main/assets/videogen/index.html");
const runtime = readFileSync(runtimePath, "utf8");
const html = readFileSync(htmlPath, "utf8");
const inlineMatch = html.match(/<script type="module">([\s\S]*?)<\/script>/i);

if (!inlineMatch) throw new Error("Drishya generator HTML is missing its module script.");

function syntaxCheck(label, source) {
  const result = spawnSync(process.execPath, ["--input-type=module", "--check"], {
    input: source,
    encoding: "utf8",
  });
  if (result.status !== 0) {
    process.stderr.write(result.stderr || result.stdout || "Unknown Node syntax error.\n");
    throw new Error(label + " failed JavaScript syntax validation.");
  }
  console.log(label + ": syntax OK");
}

syntaxCheck("Drishya ONNX runtime", runtime);
syntaxCheck("Drishya generator page", inlineMatch[1]);

const requiredRuntime = [
  "ort.webgpu.min.mjs",
  "drishya_tiny_dit_cond.onnx",
  "navigator.gpu.requestAdapter",
  "switchToWasmFallback",
  "generateSequenceWebM",
  "track.requestFrame()",
  "this.tok(text, { truncation: false })",
];
for (const token of requiredRuntime) {
  if (!runtime.includes(token)) throw new Error("Runtime is missing required contract: " + token);
}

const requiredPage = [
  "window.setScenePlan",
  "generateSequenceWebM(runtime,scenes",
  "BoxmetaExport.appendBase64",
  "window.BoxmetaExport.setKeepScreenOn(true)",
];
for (const token of requiredPage) {
  if (!inlineMatch[1].includes(token)) throw new Error("Generator page is missing required contract: " + token);
}

console.log("Drishya browser integration contract: OK");
