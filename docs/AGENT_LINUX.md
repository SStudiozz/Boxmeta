# Agent Linux workspace

## Overview

Boxmeta Agent Linux is an Alpine ARM64 userspace launched through PRoot. It is
not a virtual machine or a kernel isolation boundary: guest processes still run
under Boxmeta's Android app UID.

## Install and use

Open Agent → Linux → Install Alpine. The first-time setup verifies the Alpine
minirootfs SHA-256, then installs Python 3, pip, BeautifulSoup, lxml, requests, aiohttp, pytest, FFmpeg, Git, curl, wget, jq,
Bash, coreutils, findutils, grep, sed, gawk, tar, gzip, xz, zip, unzip, nano,
less, file, tree, procps, htop, OpenSSL, CA certificates, w3m and util-linux
taskset. Use Update / repair Linux tools after an app update to refresh packages
inside an existing rootfs. Agent commands require explicit user approval.

## Workspace, README and memory

The persistent working directory is /workspace. Boxmeta creates README.md,
AGENT_MEMORY.md, TOOLS.md, projects/, notes/ and .boxmeta/snapshots/ without
overwriting existing files. The Agent must read the README, memory and tool
guide before Linux tasks and update memory with durable project decisions and
progress. Secrets must never be stored in memory.

The optional Android folder picker requests persistent read/write access. A
selected Storage Access Framework folder is mirrored before and after commands;
it is not a direct filesystem mount.

## Resource controls

The Linux panel exposes Android-allowed CPU IDs, a configurable base RAM cap
(32–2048 MiB; default 150 MiB), and a base swap cap (0–4096 MiB; default
1,200 MiB). The optional Chromium Headless Shell has separate extra budgets:
50 MiB RAM, 30 MiB swap and 1,024 MiB storage by default. Its extra RAM/swap
allowance is added to the shared Linux sandbox cap only while Chromium is
running; it is not a separate browser-only cgroup. Storage accounting includes
the installed browser package footprint, private profile/cache, screenshots and
browser exports. Values persist and diagnostics are written to
/workspace/.boxmeta/resource-limits.

A persistent foreground service with an ongoing notification keeps an approved
session running when the app is swiped from Recents. Android/OEM process
termination, battery-management policies and Force stop can still terminate it.
A partial wake lock is held during an active session for up to four hours.

- CPU: Boxmeta launches PRoot under Android's /system/bin/taskset with a
  single-CPU mask where that Android applet is available. Guest processes
  inherit the affinity. If the host applet is absent, Alpine util-linux-misc
  taskset pins the guest shell and its descendants.
- RAM and swap: Boxmeta detects cgroup v2 and attempts to create a per-session
  child cgroup only when Android already delegates the memory controller. It
  writes memory.max and memory.swap.max before launching PRoot. Chromium inherits
  the same cgroup; its extra RAM/swap allowance is applied while it runs. If
  Android does not delegate memory, Boxmeta reports that and falls back to
  RLIMIT_AS plus 250 ms process-tree PSS/RSS monitoring for RAM before the
  browser is installed. Chromium uses cgroup memory.max when delegated, or
  process-tree PSS/RSS monitoring without RLIMIT_AS because Chromium reserves
  large virtual address ranges. Per-sandbox swap is unavailable in the fallback.
  Diagnostics are written to /workspace/.boxmeta/resource-limits.
- CPU time: guest processes inherit a 300-second RLIMIT_CPU limit.
- Workspace imports are preflighted and streamed under a 5 GiB / 5,000-entry
  budget. Above the limit, the terminal accepts only simple `rm` cleanup commands
  rooted at `/workspace`. If a command crosses the limit, its output remains
  in the app-private mirror and is not exported to the selected folder. This is
  an application-level admission/export guard, not an OS filesystem quota: one
  running command can temporarily exceed 5 GiB before the post-command check.
- File descriptors and single-file size have per-process limits; core dumps are
  disabled.

Per-sandbox swap enforcement therefore depends on Android cgroup delegation;
the Android host continues to manage system-wide swap. The browser storage
budget uses preflight and runtime size checks, not a kernel filesystem quota.

## Recovery

- boxmeta status
- boxmeta snapshot create [NAME]
- boxmeta snapshot list
- boxmeta snapshot restore NAME

Snapshots live in /workspace/.boxmeta/snapshots.

## Headless JavaScript browser

The optional browser is installed separately from Agent → Linux. It uses the
ARM64 Alpine community package Chromium Headless Shell and the Python
`websockets` package. No desktop or visible browser window is required. Its
Chrome DevTools Protocol endpoint binds to 127.0.0.1 inside the app sandbox.

Commands:

- `boxmeta browser status`, `start`, `stop`
- `boxmeta browser open https://example.com`
- `boxmeta browser goto https://example.com --wait 3`
- `boxmeta browser screenshot` or `boxmeta browser screenshot --full`
- `boxmeta browser console` and `boxmeta browser errors`
- `boxmeta browser performance`
- `boxmeta browser html page.html`
- `boxmeta browser evaluate 'document.title'`
- `boxmeta browser gpu` — report the active WebGL vendor and renderer.
- `boxmeta browser flags list`
- `boxmeta browser flags add --value=--disable-background-timer-throttling`
- `boxmeta browser flags remove --value=--disable-background-timer-throttling`
- `boxmeta browser flags reset`

Chromium starts with SwiftShader software rendering enabled
(`--use-gl=angle --use-angle=swiftshader --enable-unsafe-swiftshader`) and
WebGL enabled. SwiftShader runs entirely on the CPU; it does not use the phone's
GPU. The Linux launcher applies taskset before PRoot starts, so Chromium and its
child processes inherit the selected single logical CPU core. `browser status`
reports the selected core and the browser process's allowed CPU list;
`browser gpu` checks the actual WebGL renderer. This is CPU rendering, not
hardware acceleration, and complex WebGL pages can be slow. Chromium documents
the unsafe SwiftShader opt-in as having lower security guarantees and not being
intended for untrusted content; use this development browser with trusted pages.
Custom flags persist in `/workspace/.boxmeta/browser/flags.txt`; list, add,
remove and reset them with the commands above. Changes apply on the next browser
start/restart. Boxmeta reserves the DevTools endpoint, private profile path,
headless mode and no-sandbox switches so the managed browser remains reachable.

It supports JavaScript execution, DOM/HTML inspection, console messages, uncaught
page errors and unhandled rejections, navigation/resource timing metrics, paint
metrics, long-task counts, layout-shift observations, and viewport/full-page PNG
screenshots. Browser profile/cache data is kept in app-private storage; screenshots,
HTML exports and console logs are in `/workspace/.boxmeta/browser/`. Custom
screenshot and HTML filenames are relative to this browser output directory,
keeping them inside the browser storage budget.

No Android SDK, NDK, Gradle or APK build toolchains are included. The Linux shell
is a persistent command interface rather than a full interactive PTY. w3m remains
available as a lightweight text browser.


## Complex task execution and audit trail

The Agent should not decline a task merely because it is large or spans multiple
files. It decomposes substantial work into independently verifiable steps and
creates an auditable checklist at /workspace/.boxmeta/tasks/<task-slug>.md.
The checklist records the objective, constraints, acceptance criteria, each
step's status, changed files, checks and actual results. The Agent works one
step at a time, updates the checklist after each step, fixes failures and
continues until acceptance criteria are met or a concrete blocker remains.
It updates AGENT_MEMORY.md with durable decisions and progress. Before risky
multi-file edits it creates a named snapshot. It must not mark edits as done
without running a relevant check, and must run the appropriate final tests.

This workflow does not bypass the app's command-approval dialog: every exact
Linux command still requires explicit user approval. Unsafe actions, missing
permissions, unavailable tools and genuinely missing inputs remain valid
blockers; task size alone is not.

## Workspace syntax checker

Run boxmeta check [PATH ...] before tests or attaching code deliverables.
With no paths it scans the current workspace, excluding .git, virtual
environments, caches and dependency/build output directories. It checks Python
syntax with Python's parser (and Ruff when installed), JSON with the standard
JSON parser, shell scripts with sh -n (and ShellCheck when installed), and
JavaScript with node --check when Node.js is installed. Missing optional
validators and unsupported languages are reported as skipped, never as passes.
The command exits non-zero when a supported file has a syntax error or when no
supported source files were found.
