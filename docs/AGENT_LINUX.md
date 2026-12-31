# Agent Linux workspace

## Overview

Boxmeta Agent Linux is an Alpine ARM64 userspace launched through PRoot. It is
not a virtual machine or a kernel isolation boundary: guest processes still run
under Boxmeta's Android app UID.

## Install and use

Open Agent → Linux → Install Alpine. The first-time setup verifies the Alpine
minirootfs SHA-256, then installs Python 3, pip, FFmpeg, Git, curl, wget, jq,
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

The Linux panel exposes the Android-allowed CPU IDs and a configurable RAM cap
in MiB (32–2048 MiB; default 150 MiB). Settings persist and are applied when
the next shell session starts. Current values are written to
/workspace/.boxmeta/resource-limits.

- CPU: Boxmeta launches PRoot under Android's /system/bin/taskset with a
  single-CPU mask where that Android applet is available. Guest processes
  inherit the affinity. If the host applet is absent, Alpine util-linux-misc
  taskset pins the guest shell and its descendants.
- RAM: the guest shell applies RLIMIT_AS (ulimit -v) to child processes. Boxmeta
  continuously samples process-tree PSS (falling back to RSS when needed) every
  250 ms, including while the shell is idle, and forcibly stops the Linux session
  if aggregate guest memory exceeds the configured cap. This is sampled
  enforcement, not a cgroup limit; brief overshoot between samples is possible.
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
