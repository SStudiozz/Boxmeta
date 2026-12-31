# Agent Linux workspace

## What it is

Boxmeta's Agent screen includes an optional Alpine Linux ARM64 userspace, bootstrapped
from Alpine's minirootfs. It runs through a PRoot executable built from pinned
upstream sources in the Android ARM64 APK. It is intended for ordinary file and
shell work in the Agent, not APK builds or Android SDK/NDK work.

This is **not a virtual machine and not a kernel security boundary**. Linux
processes still run with Boxmeta's Android app UID. The guest root filesystem and
working files are private to Boxmeta; Android shared storage, host `/proc`, and
host `/sys` are not bind-mounted into it. Do not treat PRoot as protection
against hostile code or as equivalent to a hardware-backed VM.

## Use

1. Open **Agent** and tap **Linux**.
2. Tap **Install Alpine**. The app downloads the ARM64 minirootfs and verifies
   its SHA-256 digest before safely extracting it to app-private storage.
3. Use the command field, or ask the Agent to use its `linuxShell` tool.
4. Every Agent-requested command is shown in an approval dialog. Approve or deny
   that exact command before it executes.

The guest's persistent working directory is `/workspace`. By default it is
stored in Boxmeta's private app data. In the Linux dialog, **Choose workspace
folder** opens Android's system folder picker and requests persistent read/write
permission for the selected directory. The selected folder is imported into the
Linux workspace before each command and synchronized back when the command
finishes, including file and directory deletions. This SAF-backed mirror is
used because Android's folder permission is a content-provider grant, not a raw
filesystem path that PRoot can bind directly. Use a dedicated folder; Boxmeta
can read and write its contents. If no folder is selected, the private
app-storage workspace remains active.

The shell process preserves its current directory, exported variables, and
shell functions while the Android app process remains alive. The current
directory is also recorded and restored after an app-process restart. Workspace
files survive normal app restarts and are removed only when the app's private
data is cleared or the workspace folder is changed.

Alpine uses `apk` for package management. For example, a user-approved
`apk add git` installs Git in the guest rootfs.

## Limits

- ARM64 Android only; the app's current minimum SDK remains Android 15 (API 35).
- Initial Alpine archive download is capped at 16 MiB; extracted bootstrap rootfs
  is capped at 96 MiB.
- One approved command at a time; 120-second execution timeout.
- Returned output is capped at 32 KiB.
- This is a persistent non-PTY shell command interface, not a full terminal
  emulator. Commands that require an interactive TTY are not supported.
- The Agent's system prompt directs it not to use this workspace to build APKs.
