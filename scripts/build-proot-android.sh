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
import re
import sys

path = Path(sys.argv[1])
source = path.read_text()
source, count = re.subn(
    r'(?m)^([ \t]*)self\.node_class\.__name__ = "Nodu"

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
ccroot = ccroot.replace(needle, "p.stdin.write(b'\\n')")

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
ccroot, count = re.subn(
    r"(?m)^([ \t]*)cmd = cc \+ \['-dM', '-E', '-'\]$",
    lambda m: m.group(0) + "\n" + m.group(1) + "print('BOXMETA_WAF_CC_PROBE_ARGV=%r' % (cmd,), flush=True)",
    ccroot,
    count=1,
)
if count != 1:
    raise SystemExit("Could not instrument the exact Waf compiler-probe command.")
ccroot_path.write_text(ccroot)

make_talloc = make_talloc_path.read_text()
needle = "set-arch $ARCH\n"
diagnostic = r'''set-arch $ARCH
echo "BOXMETA_NDK_CC=$CC"
echo "BOXMETA_NDK_TOOLCHAIN=$TOOLCHAIN"
echo "BOXMETA_COMPILER_ENV_BEGIN"
env | grep -E '^(CC|CFLAGS|CPPFLAGS|CCC_OVERRIDE_OPTIONS|CLANG_CONFIG_FILE|CLANG_CONFIG_FILE_SYSTEM_DIR|CLANG_CONFIG_FILE_USER_DIR)=' || true
echo "BOXMETA_COMPILER_ENV_END"
file "$CC" || true
echo "BOXMETA_COMPILER_WRAPPER_BEGIN"
sed -n '1,16p' "$CC" 2>/dev/null || true
echo "BOXMETA_COMPILER_WRAPPER_END"
echo "BOXMETA_DIRECT_CC_PROBE_BEGIN"
"$CC" -dM -E - </dev/null >/dev/null
echo "BOXMETA_DIRECT_CC_PROBE_PASSED"
# Trace the actual compiler argv, exit status, stdout, and stderr. Waf captures
# subprocess output, so persist it to a file and print it if configuration fails.
export BOXMETA_REAL_CC="$CC"
export BOXMETA_CC_TRACE_LOG="$WORK_DIR/compiler-probe.log"
: > "$BOXMETA_CC_TRACE_LOG"
cat > "$WORK_DIR/cc-argv-trace" <<'CC_TRACE'
#!/usr/bin/env bash
set +e
{
  printf 'BOXMETA_ACTUAL_CLANG_ARGV_BEGIN'
  printf ' <%q>' "$@"
  printf '\\n'
} >> "$BOXMETA_CC_TRACE_LOG"
"$BOXMETA_REAL_CC" "$@" > "$WORK_DIR/compiler-probe.stdout" 2> "$WORK_DIR/compiler-probe.stderr"
status=$?
{
  printf 'BOXMETA_ACTUAL_CLANG_EXIT=%s\\n' "$status"
  printf '%s\\n' '--- compiler stderr ---'
  cat "$WORK_DIR/compiler-probe.stderr"
  printf '%s\\n' '--- compiler stdout ---'
  cat "$WORK_DIR/compiler-probe.stdout"
  printf '%s\\n' '--- end compiler probe ---'
} >> "$BOXMETA_CC_TRACE_LOG"
cat "$WORK_DIR/compiler-probe.stdout"
cat "$WORK_DIR/compiler-probe.stderr" >&2
exit "$status"
CC_TRACE
chmod +x "$WORK_DIR/cc-argv-trace"
export CC="$WORK_DIR/cc-argv-trace"
echo "BOXMETA_CC_TRACE_WRAPPER=$CC"
'''
if make_talloc.count(needle) != 1:
    raise SystemExit("Could not insert the direct compiler probe after set-arch.")
make_talloc_path.write_text(make_talloc.replace(needle, diagnostic, 1))
PY

# Do not rewrite Samba's exception handler: its source is transformed by
# lib2to3, making exact-text instrumentation brittle. Keep Waf's native error
# output and the compiler argv trace above for diagnosis.
# Capture the Python caller stack for the malformed compiler invocation.
# sitecustomize is auto-loaded by the Python interpreter used by legacy Waf.
TRACE_PY_DIR="$WORK_DIR/trace-python"
mkdir -p "$TRACE_PY_DIR"
cat > "$TRACE_PY_DIR/sitecustomize.py" <<'PYTRACE'
import subprocess
import sys
import traceback

_original_popen = subprocess.Popen

def _contains_flags(value):
    if isinstance(value, str):
        return value == "-flags"
    if isinstance(value, (list, tuple)):
        return any(_contains_flags(item) for item in value)
    return False

class _TracePopen(_original_popen):
    def __init__(self, args, *pargs, **kwargs):
        if _contains_flags(args):
            print("BOXMETA_PYTHON_POPEN_FLAGS_ARGV=%r" % (args,), file=sys.stderr, flush=True)
            traceback.print_stack(file=sys.stderr)
        super().__init__(args, *pargs, **kwargs)

subprocess.Popen = _TracePopen
PYTRACE
export PYTHONPATH="$TRACE_PY_DIR${PYTHONPATH:+:$PYTHONPATH}"
export WORK_DIR
if ! ./make-talloc-static.sh; then
    echo "BOXMETA_COMPILER_PROBE_LOG_BEGIN"
    cat "$WORK_DIR/compiler-probe.log" 2>/dev/null || true
    echo "BOXMETA_COMPILER_PROBE_LOG_END"
    exit 1
fi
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
,
    lambda m: m.group(0) + "\n" + m.group(1) + 'self.node_class.__qualname__ = "Nodu"',
    source,
    count=1,
)
if count != 1:
    raise SystemExit("Could not make the legacy Waf node class pickleable on Python 3.")
path.write_text(source)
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
ccroot = ccroot.replace(needle, "p.stdin.write(b'\\n')")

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
ccroot, count = re.subn(
    r"(?m)^([ \t]*)cmd = cc \+ \['-dM', '-E', '-'\]$",
    lambda m: m.group(0) + "\n" + m.group(1) + "print('BOXMETA_WAF_CC_PROBE_ARGV=%r' % (cmd,), flush=True)",
    ccroot,
    count=1,
)
if count != 1:
    raise SystemExit("Could not instrument the exact Waf compiler-probe command.")
ccroot_path.write_text(ccroot)

make_talloc = make_talloc_path.read_text()
needle = "set-arch $ARCH\n"
diagnostic = r'''set-arch $ARCH
echo "BOXMETA_NDK_CC=$CC"
echo "BOXMETA_NDK_TOOLCHAIN=$TOOLCHAIN"
echo "BOXMETA_COMPILER_ENV_BEGIN"
env | grep -E '^(CC|CFLAGS|CPPFLAGS|CCC_OVERRIDE_OPTIONS|CLANG_CONFIG_FILE|CLANG_CONFIG_FILE_SYSTEM_DIR|CLANG_CONFIG_FILE_USER_DIR)=' || true
echo "BOXMETA_COMPILER_ENV_END"
file "$CC" || true
echo "BOXMETA_COMPILER_WRAPPER_BEGIN"
sed -n '1,16p' "$CC" 2>/dev/null || true
echo "BOXMETA_COMPILER_WRAPPER_END"
echo "BOXMETA_DIRECT_CC_PROBE_BEGIN"
"$CC" -dM -E - </dev/null >/dev/null
echo "BOXMETA_DIRECT_CC_PROBE_PASSED"
# Trace the actual compiler argv, exit status, stdout, and stderr. Waf captures
# subprocess output, so persist it to a file and print it if configuration fails.
export BOXMETA_REAL_CC="$CC"
export BOXMETA_CC_TRACE_LOG="$WORK_DIR/compiler-probe.log"
: > "$BOXMETA_CC_TRACE_LOG"
cat > "$WORK_DIR/cc-argv-trace" <<'CC_TRACE'
#!/usr/bin/env bash
set +e
{
  printf 'BOXMETA_ACTUAL_CLANG_ARGV_BEGIN'
  printf ' <%q>' "$@"
  printf '\\n'
} >> "$BOXMETA_CC_TRACE_LOG"
"$BOXMETA_REAL_CC" "$@" > "$WORK_DIR/compiler-probe.stdout" 2> "$WORK_DIR/compiler-probe.stderr"
status=$?
{
  printf 'BOXMETA_ACTUAL_CLANG_EXIT=%s\\n' "$status"
  printf '%s\\n' '--- compiler stderr ---'
  cat "$WORK_DIR/compiler-probe.stderr"
  printf '%s\\n' '--- compiler stdout ---'
  cat "$WORK_DIR/compiler-probe.stdout"
  printf '%s\\n' '--- end compiler probe ---'
} >> "$BOXMETA_CC_TRACE_LOG"
cat "$WORK_DIR/compiler-probe.stdout"
cat "$WORK_DIR/compiler-probe.stderr" >&2
exit "$status"
CC_TRACE
chmod +x "$WORK_DIR/cc-argv-trace"
export CC="$WORK_DIR/cc-argv-trace"
echo "BOXMETA_CC_TRACE_WRAPPER=$CC"
'''
if make_talloc.count(needle) != 1:
    raise SystemExit("Could not insert the direct compiler probe after set-arch.")
make_talloc_path.write_text(make_talloc.replace(needle, diagnostic, 1))
PY

# Do not rewrite Samba's exception handler: its source is transformed by
# lib2to3, making exact-text instrumentation brittle. Keep Waf's native error
# output and the compiler argv trace above for diagnosis.
# Capture the Python caller stack for the malformed compiler invocation.
# sitecustomize is auto-loaded by the Python interpreter used by legacy Waf.
TRACE_PY_DIR="$WORK_DIR/trace-python"
mkdir -p "$TRACE_PY_DIR"
cat > "$TRACE_PY_DIR/sitecustomize.py" <<'PYTRACE'
import subprocess
import sys
import traceback

_original_popen = subprocess.Popen

def _contains_flags(value):
    if isinstance(value, str):
        return value == "-flags"
    if isinstance(value, (list, tuple)):
        return any(_contains_flags(item) for item in value)
    return False

class _TracePopen(_original_popen):
    def __init__(self, args, *pargs, **kwargs):
        if _contains_flags(args):
            print("BOXMETA_PYTHON_POPEN_FLAGS_ARGV=%r" % (args,), file=sys.stderr, flush=True)
            traceback.print_stack(file=sys.stderr)
        super().__init__(args, *pargs, **kwargs)

subprocess.Popen = _TracePopen
PYTRACE
export PYTHONPATH="$TRACE_PY_DIR${PYTHONPATH:+:$PYTHONPATH}"
export WORK_DIR
if ! ./make-talloc-static.sh; then
    echo "BOXMETA_COMPILER_PROBE_LOG_BEGIN"
    cat "$WORK_DIR/compiler-probe.log" 2>/dev/null || true
    echo "BOXMETA_COMPILER_PROBE_LOG_END"
    exit 1
fi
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
