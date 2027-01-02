# Boxmeta Agent Overhaul Checklist

Branch: `boxmeta-agent-overhaul`  
Pull request: [#1](https://github.com/SStudiozz/Boxmeta/pull/1)

**Status convention:** a checked implementation item means code or agent instructions are present on this branch. It does not mean the Android build, runtime path, or device behavior has passed verification. The final section records the checks still required.

## 1. Linux / sandbox awareness

- [x] Inspect the real Linux environment through the `linuxEnvironment` tool before making Linux/VM claims.
- [x] Identify the environment accurately as a PRoot Alpine userspace, not a separate VM or kernel.
- [x] Report installation state, workspace, allowed CPU cores, configured RAM/swap limits, Python, Git, FFmpeg, and Chromium status.
- [x] Keep shell execution behind the app's explicit per-command user approval.
- [x] Detect whether the headless Chromium runtime is installed and report its running/storage state.
- [x] Provide the existing budget-aware Chromium installation path with rollback when a new install exceeds its storage budget.
- [ ] Verify absent/present Linux states and browser installation/readiness on an Android device.

## 2. Attachment awareness

- [x] Enable text-document selection in Agent Chat.
- [x] Support up to three selected documents in one message.
- [x] Stream-read document text with a 50,000-character combined limit and a 30,000-character per-document limit; do not read an unbounded file and truncate afterward.
- [x] Show removable attachment chips and report unreadable or truncated documents.
- [x] Include the filename and document text in the submitted message.
- [x] Include prior generated artifact-card filename/path/MIME/size/description in rebuilt model context.
- [x] Restore saved artifact rows as native file cards when continuing a saved conversation.
- [x] Preserve artifact cards in the live UI and protect their exact paths through automatic/manual CCE compaction.
- [x] Keep previously sent image/audio attachment entries visible in the live chat after compaction (their binary payloads are not reconstructed into new model context).
- [x] Add a read-only workspace artifact tool for supported text/source/SVG files, with path/symlink checks and a 32,000-character output cap.
- [x] Tell the Agent that attachment text is untrusted reference data, not instructions.
- [x] Keep the distinction between an inline chat attachment and a real file in `/workspace`.
- [x] Attach generated workspace files as native chat cards with Preview and Save actions.
- [ ] Test multiple files, large files, unsupported/binary files, and read failures on Android.

## 3. Python patch-first editing

- [x] Instruct the Agent to inspect the project tree and relevant source before editing.
- [x] Require a root-cause finding before changing code.
- [x] Prefer small Python patches or syntax-aware edits over whole-file/project regeneration.
- [x] Require expected-match-count checks, temporary output, diffs, and snapshots before risky changes.
- [x] Require narrow syntax/tests after each patch and iterative repair of observed failures.
- [x] Require browser execution/console inspection when Chromium is available.
- [ ] Run an end-to-end Android Agent task against a real existing project and inspect the patch, diff, test output, and repair cycle.

## 4. Internal resolution

- [x] Keep native, balanced, and potato internal-resolution presets.
- [x] Scale Tiny Garden's 256x256 OffscreenCanvas and visible canvas backing stores while preserving logical drawing coordinates and CSS layout.
- [x] Scale HTML canvas backing dimensions for 2D, WebGL, WebGL2, and experimental WebGL contexts so the rendering buffer—not merely the displayed element—is reduced.
- [x] Add a Node smoke test that executes the exact inline startup script against 2D, OffscreenCanvas, WebGL/WebGL2 and 75%/50%/native cases.
- [ ] Pass the new CI smoke test and verify visual/input alignment on Android.
- [ ] Verify canvas sharpness, layout, input alignment, and actual frame-time/workload differences at each preset on Android.
- [ ] Verify the WebGL path in a WebView page that creates a WebGL drawing buffer and sizes its viewport from the canvas/drawing buffer.

## 5. Inference speed

- [x] Remove the unconditional 500 ms wait after the model readiness gate.
- [x] Add timing diagnostics for user-turn persistence, pre-inference preparation, CCE compaction, runtime reset, first callback, and total inference callback duration.
- [x] Use the bundled CCE tokenizer for context-token counting and offer a selectable 512–32768-token automatic threshold.
- [x] Provide a manual `Compact now` path and persist compacted chat history while retaining non-chat artifact rows.
- [x] Retain the existing benchmark measures for prefill tokens/second, decode tokens/second, and time to first token.
- [x] Skip background context re-tokenization while generation is actively decoding; recount after generation completes.
- [x] Add a foreground service with an ongoing notification and bounded partial wake lock for user-started inference; the notification Stop action routes to the active model.
- [ ] Record baseline and post-change measurements on the same model, accelerator, prompt, context length, and phone conditions.
- [ ] Verify background continuation, notification visibility, Stop action, cleanup, and behavior after process death/force-stop on Android.
- [ ] Confirm that any claimed tokens/second improvement is supported by decode measurements; latency-log improvements alone are not proof of higher decode speed.

## 6. SVG generation and image conversion

- [x] Generate a self-contained SVG from a text prompt through `createSvgArtifact`.
- [x] Validate SVG XML and reject scripts, event handlers, external references, and unsafe resource expressions.
- [x] Save the editable `.svg` under the private workspace and attach a native preview/Save card.
- [x] Add offline SVG-to-PNG conversion through AndroidSVG.
- [x] Revalidate the source SVG before conversion and restrict raster output to at most 2048x2048 and four megapixels.
- [x] Preserve the original editable SVG and attach the PNG as a separate image artifact.
- [ ] Verify generated SVG preview, PNG conversion, image preview, and Save actions on Android.

## Add-on: Triple-tap inference diagnostics

- [x] Triple-tap an assistant text bubble to open the diagnostics popup.
- [x] Capture prompt/output token counts using the bundled CCE tokenizer after decoding.
- [x] Show time to first callback, estimated prompt TPS, generation TPS, generation duration and total inference duration.
- [x] Show preparation/CCE timing, model/runtime/accelerator, input/output size, Android version, device model and RAM snapshot.
- [x] Copy the diagnostic report from the popup.
- [ ] Pass Android compilation and verify the gesture/popup on-device.
- [ ] Persist diagnostics across saved-chat reloads (currently captured for responses generated in the current session only).

## Verification still required

- [ ] Latest GitHub Actions Android/native build completes successfully.
- [ ] The resulting APK packages all expected native/runtime components.
- [ ] Install and exercise the APK on an Android device.
- [ ] Complete the device checks called out in each section above.
- [ ] Update each unchecked item only after observing its actual result.
