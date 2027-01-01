#!/usr/bin/env bash
set -euo pipefail

: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must point to the installed Android NDK}"

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK_DIR="${RUNNER_TEMP:-/tmp}/boxmeta-proot-build"
REPO_URL="https://github.com/green-green-avk/build-proot-android.git"
PINNED_COMMIT="01f83b8841358450c78333d1b33ab30d4943bec4"
DEST_DIR="$ROOT_DIR/Android/src/app/src/main/jniLibs/arm64-v8a"

rm -rf "$WORK_DIR"
git clone --quiet "$REPO_URL" "$WORK_DIR"
git -C "$WORK_DIR" checkout --quiet --detach "$PINNED_COMMIT"

python3 - "$WORK_DIR/config" "$ANDROID_NDK_HOME" <<'PY'
from pathlib import Path
import re
import sys

config = Path(sys.argv[1])
ndk = sys.argv[2]
text = config.read_text()
text, arch_count = re.subn(r"(?m)^ARCHS=.*$", "ARCHS='aarch64'", text, count=1)
text, ndk_count = re.subn(r"(?m)^NDK=.*$", f'NDK="{ndk}"', text, count=1)
if arch_count != 1 or ndk_count != 1:
    raise SystemExit("Could not configure the pinned PRoot Android builder.")
config.write_text(text)
PY

cd "$WORK_DIR"
chmod +x ./*.sh
./get-talloc.sh
./get-proot.sh

# talloc 2.1.14 bundles a Python-2-era Waf. Convert its syntax, then normalize
# two Python-2 runtime assumptions that lib2to3 does not handle.
TALLOC_DIR="$WORK_DIR/build/talloc-2.1.14"
# Convert both Waf itself and talloc's legacy Samba build helpers. The latter
# are Python-2-era too (for example, wafsamba.py contains 0755 literals).
mapfile -d '' LEGACY_PY_FILES < <(
    find "$TALLOC_DIR/third_party/waf" "$TALLOC_DIR/buildtools" -type f \( -name '*.py' -o -name 'wscript' -o -name 'wscript_*' \) -print0
)
python3 -m lib2to3 -x import -w -n "$TALLOC_DIR/buildtools/bin/waf" "${LEGACY_PY_FILES[@]}"

python3 - "$TALLOC_DIR/third_party/waf/wafadmin/Build.py" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
needle = 'self.node_class.__name__ = "Nodu"'
if source.count(needle) != 1:
    raise SystemExit("Could not find the legacy Waf node-class rename.")
lines = source.splitlines()
for index, line in enumerate(lines):
    if line.strip() == needle:
        indent = line[:len(line) - len(line.lstrip())]
        lines.insert(index + 1, indent + 'self.node_class.__qualname__ = "Nodu"')
        break
path.write_text("\n".join(lines) + "\n")
PY



# The bundled Waf 1.x compiler autodetector tries Sun Studio before Clang.
# Its Sun detector runs the Sun-only "-flags" option against the Android NDK
# compiler. Make that detector reject the compiler without launching it; Waf's
# compiler_cc autodetector will then continue to its normal Clang/GCC checks.
python3 - "$TALLOC_DIR/third_party/waf/wafadmin/Tools/suncc.py" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
needle = "if not Utils.cmd_output(cc + ['-flags']):"
if source.count(needle) != 1:
    raise SystemExit("Could not find the exact Sun-only -flags probe in suncc.py.")
source = source.replace(needle, "if True:  # Android NDK Clang is not Sun Studio.")
path.write_text(source)
PY

# Waf loads extensionless wscript files as Python modules. Normalize their
# indentation after conversion so legacy tabs cannot trigger TabError.
python3 - "$TALLOC_DIR/third_party/waf" "$TALLOC_DIR/buildtools" <<'PY'
from pathlib import Path
import sys

for root in map(Path, sys.argv[1:]):
    for path in root.rglob("*"):
        if path.is_file() and (path.suffix == ".py" or path.name == "wscript" or path.name.startswith("wscript_")):
            try:
                source = path.read_text()
            except UnicodeDecodeError:
                continue
            normalized = source.expandtabs(8)
            if normalized != source:
                path.write_text(normalized)
PY

# Waf also synthesizes Python source strings for compiler tasks. Normalize
# those generated strings immediately before compilation; source-file
# indentation cleanup alone cannot affect this runtime-generated code.
python3 - "$TALLOC_DIR/third_party/waf/wafadmin/Task.py" <<'PY'
from pathlib import Path
import re
import sys

path = Path(sys.argv[1])
source = path.read_text()
source, count = re.subn(
    r"(?m)^([ \t]*)exec\(c, dc\)$",
    lambda m: m.group(1) + "exec(compile(c.expandtabs(8), '<waf-task>', 'exec'), dc)",
    source,
    count=1,
)
if count != 1:
    raise SystemExit("Could not patch generated Waf task indentation.")
path.write_text(source)
PY

python3 - "$TALLOC_DIR/third_party/waf/wafadmin/Utils.py" "$TALLOC_DIR/third_party/waf/wafadmin/Options.py" <<'PY'
from pathlib import Path
import re
import sys

utils_path, options_path = map(Path, sys.argv[1:])
utils = utils_path.read_text()
utils, utils_count = re.subn(
    r"(?m)^([ \t]*)f = open\(fname, m\)$",
    lambda m: m.group(1) + "m = m.replace('U', '')\n" + m.group(1) + "f = open(fname, m)",
    utils,
    count=1,
)
if utils_count != 1:
    raise SystemExit("Could not patch legacy Waf universal-newline file mode.")
utils_path.write_text(utils)

options = options_path.read_text()
options, options_count = re.subn(
    r"(?m)^([ \t]*)if default_jobs < 1:",
    lambda m: m.group(1) + "default_jobs = int(default_jobs or 0)\n" + m.group(0),
    options,
    count=1,
)
if options_count != 1:
    raise SystemExit("Could not patch legacy Waf JOBS environment value.")
options, guard_count = re.subn(
    r"(?m)^([ \t]*)Utils\.python_24_guard\(\)$",
    lambda m: m.group(1) + "# Python-2-only Waf runtime guard; sources were converted for Python 3.11.\n" + m.group(1) + "pass",
    options,
    count=1,
)
if guard_count != 1:
    raise SystemExit("Could not disable the obsolete Python 2 Waf runtime guard.")
options_path.write_text(options)
PY

python3 - "$TALLOC_DIR/third_party/waf/wafadmin/Tools/ccroot.py" "$TALLOC_DIR/third_party/waf/wafadmin/pproc.py" "$TALLOC_DIR/buildtools/wafsamba/samba_conftests.py" "$WORK_DIR/make-talloc-static.sh" <<'PY'
from pathlib import Path
import re
import sys

ccroot_path, pproc_path, samba_conftests_path, make_talloc_path = map(Path, sys.argv[1:])
ccroot = ccroot_path.read_text()
# Waf 1.x assumes Python 2 text pipes. Under Python 3.11, Popen(stdin=PIPE)
# is binary, so the str write raises TypeError before the compiler is checked.
needle = "p.stdin.write('\\n')"
if ccroot.count(needle) != 1:
    raise SystemExit("Could not find the Python-2 text write in Waf get_cc_version.")
ccroot = ccroot.replace(needle, "p.stdin.write('\\n')")

# Waf's bundled Python-2.5 subprocess clone compares os.read() byte strings
# with text strings. Under Python 3 an empty exec-error pipe is b'', so the
# old test mistakes a successful exec for a launch failure and unpickles EOF.
# Its stdout/stderr pipes have the same bytes-vs-text issue at EOF and join.
pproc = pproc_path.read_text()
for old, new, expected in (
    ('if data != "":', 'if data:', 1),
    ('if data == "":', 'if not data:', 2),
    ("stdout = ''.join(stdout)", "stdout = b''.join(stdout)", 1),
    ("stderr = ''.join(stderr)", "stderr = b''.join(stderr)", 1),
):
    if pproc.count(old) != expected:
        raise SystemExit("Unexpected legacy Waf pproc.py source: %r count was %d, expected %d." % (old, pproc.count(old), expected))
    pproc = pproc.replace(old, new)
pproc_path.write_text(pproc)

# Talloc 2.1.14's Samba CHECK_STANDARD_LIBPATH() splits the command output
# with a text delimiter. Waf's Python 3 subprocess path returns bytes, so
# decode it before splitting; otherwise TypeError is hidden as a generic
# "Unexpected error running" compiler-probe failure.
samba_conftests = samba_conftests_path.read_text()
samba_conftests, count = re.subn(
    r"(?m)^([ \t]*)out = Utils\.cmd_output\(cmd\)\.split\('\\n'\)$",
    lambda m: (
        m.group(1) + "output = Utils.cmd_output(cmd)\n" +
        m.group(1) + "if isinstance(output, bytes):\n" +
        m.group(1) + "    output = output.decode('utf-8', errors='replace')\n" +
        m.group(1) + "out = output.split('\\n')"
    ),
    samba_conftests,
    count=1,
)
if count != 1:
    raise SystemExit("Could not patch the Python-2 bytes/text split in CHECK_STANDARD_LIBPATH.")
samba_conftests_path.write_text(samba_conftests)

# Decode compiler macro output before Waf parses it. Its original str(bytes)
# conversion produces a repr with escaped newlines on Python 3.
decode_needle = "out = str(out)"
if ccroot.count(decode_needle) != 1:
    raise SystemExit("Could not find the exact Waf compiler output conversion.")
ccroot = ccroot.replace(
    decode_needle,
    "out = out.decode('utf-8', errors='replace') if isinstance(out, bytes) else str(out)",
)
ccroot_path.write_text(ccroot)

make_talloc = make_talloc_path.read_text()
needle = '''export CFLAGS="$DEF_CFLAGS"
fi
'''
sysroot_flags = '''export CFLAGS="$DEF_CFLAGS"
fi

# The NDK target-prefixed Clang wrapper sets --target but omits --sysroot.
export CFLAGS="${CFLAGS:+$CFLAGS }--sysroot=$TOOLCHAIN/sysroot"
'''
if make_talloc.count(needle) != 1:
    raise SystemExit("Could not find the exact Talloc CFLAGS setup.")
make_talloc_path.write_text(make_talloc.replace(needle, sysroot_flags, 1))
PY


# Python 2 exposed the "hex" codec through str.encode()/bytes.decode().
# Python 3 deliberately rejects it for text operations. The bundled Waf
# subprocess helper still uses that Python-2 API, which causes compiler
# probes to fail before Clang's result is inspected. Rewrite every such call
# in the converted legacy tree to the equivalent binascii operation.
python3 - "$TALLOC_DIR/third_party/waf" "$TALLOC_DIR/buildtools" <<'PY'
from pathlib import Path
import re
import sys

roots = [Path(value) for value in sys.argv[1:]]
# Match the simple receiver forms used by this legacy Waf tree, including
# dotted attributes and indexed byte buffers.
pattern = re.compile(
    r"(?P<receiver>[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)\.(?P<method>encode|decode)\(\s*(?P<quote>['\"])hex(?P=quote)\s*\)"
)
changed = []
for root in roots:
    for path in root.rglob("*"):
        if not path.is_file() or not (path.suffix == ".py" or path.name == "wscript" or path.name.startswith("wscript_")):
            continue
        try:
            source = path.read_text()
        except (UnicodeDecodeError, OSError):
            continue
        updated, count = pattern.subn(
            lambda match: (
                "__import__('binascii').hexlify(" + match.group("receiver") + ")"
                if match.group("method") == "encode"
                else "__import__('binascii').unhexlify(" + match.group("receiver") + ")"
            ),
            source,
        )
        if count:
            path.write_text(updated)
            changed.append((str(path), count))

if not changed:
    raise SystemExit("No legacy Python-2 hex codec calls were found; refusing to continue with an unverified compatibility patch.")
for path, count in changed:
    print("Patched Python-2 hex codec calls:", path, "count=", count)

# The 2to3 output also loses the percent operator on this diagnostic-only
# Samba line. Repair it so the warning cannot conceal future failures.
samba_path = roots[1] / "wafsamba" / "samba_utils.py"
samba = samba_path.read_text()
bad = 'Logs.error("Unknown exit reason %d for command: %s" (status, cmd))'
good = 'Logs.error("Unknown exit reason %d for command: %s" % (status, cmd))'
if bad in samba:
    samba_path.write_text(samba.replace(bad, good, 1))
elif good not in samba:
    raise SystemExit("Could not validate the converted samba_utils.py error-formatting line.")

# Exercise the same byte conversions used by the rewritten Waf calls.
import binascii
assert binascii.hexlify(b"\x00\xff") == b"00ff"
assert binascii.unhexlify(b"00ff") == b"\x00\xff"
PY


# Waf 1.5.19 expects Python 2's text-stream behavior from pproc.Popen.
# Python 3's subprocess defaults to binary pipes, so restore the legacy API
# by enabling universal_newlines unless a caller explicitly requests binary.
python3 - "$TALLOC_DIR/third_party/waf/wafadmin/pproc.py" <<'PY'
from pathlib import Path
import importlib.util
import sys

path = Path(sys.argv[1])
path.write_text(
    '"""Text-compatible Python 3 subprocess shim for legacy Waf."""\\n'
    'from subprocess import *  # noqa: F401,F403 - preserve Waf pproc API\\n'
    'import subprocess as _subprocess\\n'
    '\\n'
    'class Popen(_subprocess.Popen):\\n'
    '    def __init__(self, *args, **kwargs):\\n'
    '        if "text" not in kwargs and "universal_newlines" not in kwargs:\\n'
    '            kwargs["universal_newlines"] = True\\n'
    '        super().__init__(*args, **kwargs)\\n'
)

# Import and exercise the exact shim Waf will load.
spec = importlib.util.spec_from_file_location("_boxmeta_waf_pproc", path)
if spec is None or spec.loader is None:
    raise SystemExit("Could not import the generated Waf subprocess shim.")
pproc = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pproc)
proc = pproc.Popen(
    [sys.executable, "-c", "import sys; data=sys.stdin.read(); sys.stdout.write(data + '|ok')"],
    stdin=pproc.PIPE,
    stdout=pproc.PIPE,
    stderr=pproc.PIPE,
)
out, err = proc.communicate(input="waf-probe")
if proc.returncode != 0 or out != "waf-probe|ok" or err != "":
    raise SystemExit("Waf text-mode subprocess compatibility self-test failed.")
print("Installed text-compatible Waf subprocess shim; text-pipe self-test passed.")
PY
./make-talloc-static.sh
./make-proot-for-apk.sh

OUTPUT_DIR="$WORK_DIR/build/root-aarch64/root-apk/bin"
test -s "$OUTPUT_DIR/libproot-userland.so"
test -s "$OUTPUT_DIR/libproot-loader.so"

mkdir -p "$DEST_DIR"
rm -f "$DEST_DIR"/libproot-*.so
cp -v "$OUTPUT_DIR"/libproot-*.so "$DEST_DIR"/

test -s "$DEST_DIR/libproot-userland.so"
test -s "$DEST_DIR/libproot-loader.so"
file "$DEST_DIR"/libproot-*.so
