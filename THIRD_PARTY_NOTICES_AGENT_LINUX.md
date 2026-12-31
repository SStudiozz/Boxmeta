# Agent Linux workspace: third-party notices

The Agent-only Linux workspace uses these upstream components:

- **Alpine Linux ARM64 minirootfs 3.25.1**. The archive is downloaded only after
  the user taps Install. The installer verifies the downloaded archive against
  the SHA-256 file published by Alpine beside that archive.
  Source: https://alpinelinux.org/
- **PRoot 0.15**. The Android runtime is built from source at CI time and is
  distributed under its upstream GPL-2.0 license.
  Source: https://github.com/green-green-avk/proot/tree/v0.15_release
  License text: https://github.com/green-green-avk/proot/blob/v0.15_release/COPYING
- **talloc 2.1.14**. The statically linked allocator library used by the PRoot
  Android build is LGPL-3.0-or-later.
  Source archive: https://www.samba.org/ftp/talloc/talloc-2.1.14.tar.gz
  License information: https://talloc.samba.org/talloc/doc/html/talloc_8h_source.html
- **build-proot-android**. Its build scripts are MIT-licensed and are pinned to
  revision `01f83b8841358450c78333d1b33ab30d4943bec4`.
  Source: https://github.com/green-green-avk/build-proot-android/tree/01f83b8841358450c78333d1b33ab30d4943bec4

The app builds PRoot from its upstream sources during CI; no PRoot binary is
downloaded at runtime. The Alpine root filesystem stays in Boxmeta's private
app data. This is a PRoot userspace, not a virtual machine or a separate kernel.

- **Chromium Headless Shell**. Optional ARM64 package `chromium-headless-shell`
  is installed on user request from Alpine Linux 3.25 community. Alpine package
  metadata identifies it as BSD-3-Clause. The package and its dependencies are
  installed into the private Alpine root filesystem, not bundled in the APK.
  Package metadata: https://pkgs.alpinelinux.org/package/v3.25/community/aarch64/chromium-headless-shell
- **Python websockets**. Optional `py3-websockets` package 17.4-r0 is installed
  on user request from Alpine Linux 3.25 community and is BSD-3-Clause.
  Package metadata: https://pkgs.alpinelinux.org/package/v3.25/community/aarch64/py3-websockets
