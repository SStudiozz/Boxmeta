# Agent Linux workspace

## Overview

Boxmeta's Agent screen includes an Alpine Linux ARM64 userspace, bootstrapped from
Alpine's minirootfs and run through a pinned PRoot build. It is a lightweight
file-and-shell environment for Agent tasks, not a virtual machine or kernel
security boundary. Processes still run under Boxmeta's Android app UID.

## Install and use

1. Open **Agent** and tap **Linux**.
2. Tap **Install Alpine**. Boxmeta verifies the Alpine minirootfs SHA-256 before
   extraction, then installs the common command-line toolset.
3. The first-time toolset includes Python 3, pip, FFmpeg, Git, curl, wget, jq,
   Bash, coreutils, findutils, grep, sed, gawk, tar, gzip, xz, zip, unzip, nano,
   less, file, tree, procps, htop, OpenSSL, CA certificates and w3m.
4. Use the command field or ask the Agent to use linuxShell. Every Agent command
   is displayed for explicit approval before execution.
5. The persistent working directory is /workspace.

If package setup fails because the device is offline, connect to a network and run
apk add --no-cache python3 py3-pip ffmpeg git curl wget jq bash coreutils findutils grep sed gawk tar gzip xz zip unzip nano less file tree procps htop openssl ca-certificates w3m
from the Linux terminal. Package installation remains subject to command approval.

## Workspace, README and memory

By default, /workspace is in Boxmeta's private app data. Choose workspace folder
opens Android's system folder picker and requests persistent read/write permission.
The selected SAF tree is mirrored into Linux before each command and synchronized
back afterward, including deletions. It is a mirror, not a direct mount: Android
SAF grants a content-provider URI, not a raw filesystem path PRoot can bind.

On first setup, Boxmeta creates these files without overwriting existing copies:

- /workspace/README.md — workspace guide and folder layout.
- /workspace/AGENT_MEMORY.md — durable project state, decisions and next steps.
- /workspace/TOOLS.md — installed tools and command examples.
- /workspace/projects/ — project files.
- /workspace/notes/ — notes.
- /workspace/.boxmeta/ — Boxmeta metadata and recovery snapshots.

The Agent is instructed to read the README, memory and tool guide at the start of
Linux tasks, and to update the memory with durable project decisions and progress.
It must not store passwords, API keys or authentication tokens there.

## Tools and recovery

Common tools are installed into the Alpine root filesystem, not the workspace:
Python 3, pip, FFmpeg, Git, curl, wget, jq, Bash, coreutils, findutils, grep, sed,
gawk, tar, gzip, xz, zip, unzip, nano, less, file, tree, procps, htop, OpenSSL,
CA certificates and w3m text browser.

Examples: python3 script.py; ffmpeg -i input.mp4 output.mp3; git status;
curl -L URL -o file; jq . data.json; tar/gzip/xz/zip/unzip; nano/less/tree/ps/top/htop;
w3m https://example.com.

The boxmeta helper provides recovery snapshots:
- boxmeta status
- boxmeta snapshot create [NAME]
- boxmeta snapshot list
- boxmeta snapshot restore NAME

Snapshots are stored in /workspace/.boxmeta/snapshots and count toward the
workspace storage budget. Restore overlays the snapshot onto the current workspace;
it does not delete files created after the snapshot.

## Resource profile and honest limitations

The requested targets are one CPU core, 150 MiB RAM, 1,200 MiB swap and 5 GiB
workspace storage. Android PRoot has no private cgroup or VM resource controller,
so it cannot truthfully enforce all four as whole-environment hard quotas.

Implemented controls:
- 5 GiB workspace admission budget: commands are refused when the mirrored
  workspace is already over budget; a post-command warning is returned if a
  command grows it beyond the budget.
- 150 MiB virtual-address-space limit inherited by guest child processes where
  RLIMIT_AS is supported. This is per process, not a 150 MiB total for all processes.
- 300 CPU-second per-process limit where RLIMIT_CPU is supported.
- 512 MiB maximum individual file size where RLIMIT_FSIZE is supported.
- Core dumps disabled and file descriptors capped at 256.
- Commands have a 300-second wall-clock watchdog; timed-out shell processes are
  forcibly stopped and the persistent shell is restarted.

Not enforceable from this PRoot setup:
- A whole-guest 150 MiB RAM cap.
- A 1,200 MiB swap cap or isolated swap pool. PRoot cannot create/configure Android
  swap or cgroups.
- A guaranteed one-core CPU affinity/quota.
- A strict filesystem quota that can stop a write at exactly 5 GiB. The 5 GiB
  workspace budget is checked before commands and reported after commands; a
  command can temporarily exceed it.

Do not treat PRoot as protection against hostile code. The guest root filesystem
and working files are private to Boxmeta; Android shared storage, host /proc and
host /sys are not bind-mounted. The selected workspace is deliberately shared
with the user through the granted folder permission.

## Scope exclusions

This environment is for Agent file work, scripts, media processing and ordinary
Linux commands. It does not include Android SDK/NDK, Gradle or APK build
toolchains. It is not a full interactive PTY. w3m is a text browser, not a
graphical Chromium automation runtime; screenshots and DevTools console capture
are not provided.
