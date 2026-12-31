# Agent Linux workspace

## Overview

Boxmeta Agent Linux is an Alpine ARM64 userspace launched through PRoot. It is
not a virtual machine or a kernel isolation boundary: guest processes still run
under Boxmeta's Android app UID.

## Install and use

Open Agent → Linux → Install Alpine. The first-time setup verifies the Alpine
minirootfs SHA-256, then installs Python 3, pip, BeautifulSoup, lxml, FFmpeg, Git, curl, wget, jq,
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

The Linux panel exposes Android-allowed CPU IDs, a configurable RAM cap
(32–2048 MiB; default 150 MiB), and a configurable swap cap (0–4096 MiB;
default 1,200 MiB). Settings persist and are applied when the next shell session
starts. A persistent foreground service with an ongoing notification keeps an
approved session running when the app is swiped from Recents. Android/OEM process
termination, battery-management policies and Force stop can still terminate it.
A partial wake lock is held during an active session for up to four hours. Current values are written to
/workspace/.boxmeta/resource-limits.

- CPU: Boxmeta launches PRoot under Android's /system/bin/taskset with a
  single-CPU mask where that Android applet is available. Guest processes
  inherit the affinity. If the host applet is absent, Alpine util-linux-misc
  taskset pins the guest shell and its descendants.
- RAM and swap: Boxmeta detects the current cgroup v2 path and controller
  delegation. If Android already delegates the memory controller to the app cgroup (or allows Boxmeta to enable it in an empty delegated parent),
  it creates a per-session child cgroup, writes memory.max and memory.swap.max,
  then moves a gated launcher into that cgroup before PRoot starts. Descendants
  inherit membership. The kernel enforces both hard limits. If Android does not
  delegate memory to the app, Boxmeta reports the reason and falls back to
  RLIMIT_AS plus 250 ms process-tree PSS/RSS monitoring for RAM; per-sandbox
  swap is then unavailable. It never silently treats the fallback as cgroup
  enforcement. Diagnostics are written to /workspace/.boxmeta/resource-limits.
- CPU time: guest processes inherit a 300-second RLIMIT_CPU limit.
- Workspace: commands are refused when the current workspace is already above
  5 GiB. A post-command warning is emitted if a command crosses the budget;
  one command can temporarily exceed it.
- File descriptors and single-file size have per-process limits; core dumps are
  disabled.

Android PRoot cannot create a private swap pool or enforce a separate 1,200 MiB
swap limit. Android host manages device system memory and swap. PRoot also
cannot create a strict filesystem quota.

## Recovery

- boxmeta status
- boxmeta snapshot create [NAME]
- boxmeta snapshot list
- boxmeta snapshot restore NAME

Snapshots live in /workspace/.boxmeta/snapshots.

## Scope

No Android SDK, NDK, Gradle or APK build toolchains are included. The shell is a
persistent command interface rather than a full interactive PTY. w3m is a text
browser, not graphical Chromium; browser screenshots and DevTools console
capture are not included.
