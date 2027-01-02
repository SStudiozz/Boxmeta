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

# The embedded libreplace Waf script declares its test subsystem even when
# libreplace is only a dependency of Talloc. That test suite contains
# os2_delete.c, which calls telldir()/seekdir(); Android exposes those APIs
# only from API 23, while this PRoot runtime targets API 21. The tests are
# not part of the production Talloc/PRoot libraries, so retain them only for
# standalone libreplace builds (matching the existing test executable guard).
python3 - "$WORK_DIR/build/talloc-2.1.14/lib/replace/wscript" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
start_token = "    bld.SAMBA_SUBSYSTEM('replace-test',"
start = source.find(start_token)
if start < 0 or source.find(start_token, start + 1) >= 0:
    raise SystemExit("Could not uniquely locate the libreplace test subsystem.")

# The pinned Samba/Talloc wscript has varied whitespace around the final
# deps argument. Bound this subsystem by the following existing standalone
# test-binary guard instead of matching a fragile exact indentation string.
end = source.find(chr(10) + "    if bld.env.standalone_replace:", start)
if end < 0:
    raise SystemExit("Could not find the boundary after the libreplace test subsystem.")
block = source[start:end].rstrip(chr(10))
if "test/os2_delete.c" not in block or not any(token in block for token in ("deps='replace',", "deps='replace')")):
    raise SystemExit("The located libreplace test subsystem does not match the expected source block.")
if "if bld.env.standalone_replace:" in source[max(0, start - 80):start]:
    raise SystemExit("The libreplace test subsystem is already guarded.")
guarded = "    if bld.env.standalone_replace:" + chr(10) + "".join(
    "    " + line if line.strip() else line
    for line in block.splitlines(keepends=True)
)
path.write_text(source[:start] + guarded + source[end:])
print("Kept libreplace tests for standalone builds; skipped them in embedded Android Talloc builds.")
PY

# talloc 2.1.14 bundles a Python-2-era Waf. Convert its syntax, then normalize
# two Python-2 runtime assumptions that lib2to3 does not handle.
TALLOC_DIR="$WORK_DIR/build/talloc-2.1.14"
# Convert both Waf itself and talloc's legacy Samba build helpers. The latter
# are Python-2-era too (for example, wafsamba.py contains 0755 literals).
mapfile -d '' LEGACY_PY_FILES < <(
    # Include the Talloc source root as well: lib/replace/wscript and the
    # top-level wscript are Python modules too, but are outside buildtools/.
    find "$TALLOC_DIR" -type f \( -name '*.py' -o -name 'wscript' -o -name 'wscript_*' \) -print0
)
python3 -m lib2to3 -x import -w -n "$TALLOC_DIR/buildtools/bin/waf" "${LEGACY_PY_FILES[@]}"

# lib2to3 rewrites the legacy "import cPickle" in Waf's Build module to
# "import pickle", but samba_optimisation still accesses Build.cPickle.
# Update that stale module attribute reference to the converted name.
python3 - "$TALLOC_DIR/buildtools/wafsamba/samba_optimisation.py" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
old = "Build.cPickle"
count = source.count(old)
if count < 1:
    raise SystemExit("Expected Build.cPickle reference was not found in samba_optimisation.py.")
path.write_text(source.replace(old, "Build.pickle"))
print("Updated legacy Build.cPickle references:", count)
PY

# Python 3.8 removed time.clock(). On Unix, Python 2's implementation
# measured process CPU time, so time.process_time() is the compatible API.
# Talloc 2.1.14 still uses this in its legacy Samba Waf build helpers.
python3 - "$TALLOC_DIR" <<'PY'
from pathlib import Path
import re
import sys

root = Path(sys.argv[1])
pattern = re.compile(r"\btime\.clock\s*\(\s*\)")
changed = []
for path in root.rglob("*"):
    if not path.is_file() or not (path.suffix == ".py" or path.name == "wscript" or path.name.startswith("wscript_")):
        continue
    try:
        source = path.read_text()
    except (UnicodeDecodeError, OSError):
        continue
    updated, count = pattern.subn("time.process_time()", source)
    if count:
        path.write_text(updated)
        changed.append((str(path), count))

total = sum(count for _, count in changed)
if total < 1:
    raise SystemExit("Expected Python-2 time.clock() calls were not found; refusing an unverified compatibility patch.")
for filename, count in changed:
    print("Replaced removed time.clock() API:", filename, "count=", count)
print("Total time.clock() replacements:", total)
PY

# Some extensionless Samba wscript files retain Python-2 dictionary iterators
# after lib2to3 conversion. Normalize these remaining calls explicitly.
python3 - "$TALLOC_DIR" <<'PY'
from pathlib import Path
import sys

root = Path(sys.argv[1])
changed = []
for path in root.rglob("*"):
    if not path.is_file() or not (path.suffix == ".py" or path.name == "wscript" or path.name.startswith("wscript_")):
        continue
    try:
        source = path.read_text()
    except (UnicodeDecodeError, OSError):
        continue
    updated = source.replace(".iteritems()", ".items()")
    updated = updated.replace(".iterkeys()", ".keys()")
    updated = updated.replace(".itervalues()", ".values()")
    if updated != source:
        path.write_text(updated)
        changed.append(str(path))
if changed:
    print("Normalized legacy dictionary iterators in", len(changed), "files:", *changed, sep="\\n  ")
else:
    # lib2to3 already converts these iterator methods in the supported
    # Talloc source snapshot. No additional rewrite is necessary.
    print("No remaining Python-2 dictionary iterator calls; lib2to3 already normalized them.")
PY

# Preserve the original Python traceback for failures inside Waf task execution.
# Utils.ex_stack() intentionally hides the traceback unless Waf runs with -vv;
# configure invokes Waf without that flag, leaving only the generic TypeError.
python3 - "$TALLOC_DIR/third_party/waf/wafadmin/Runner.py" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
needle = "tsk.err_msg = Utils.ex_stack()"
count = source.count(needle)
if count < 1:
    raise SystemExit("Could not find the Waf Runner task-exception capture point.")
source = source.replace(needle, "tsk.err_msg = traceback.format_exc()")
path.write_text(source)
print("Enabled original task traceback capture at", count, "Waf exception sites.")
PY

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

python3 - "$TALLOC_DIR/third_party/waf/wafadmin/Tools/ccroot.py" "$TALLOC_DIR/third_party/waf/wafadmin/Utils.py" "$TALLOC_DIR/third_party/waf/wafadmin/Task.py" "$TALLOC_DIR/buildtools/wafsamba/samba_conftests.py" "$WORK_DIR/make-talloc-static.sh" <<'PY'
from pathlib import Path
import re
import sys

ccroot_path, utils_path, task_path, samba_conftests_path, make_talloc_path = map(Path, sys.argv[1:])
ccroot = ccroot_path.read_text()

# Waf 1.5.19's compiler-version probe writes a Python 2 text string to stdin.
# On Python 3, Utils.pproc is the stdlib subprocess module (not bundled
# pproc.py), so its default PIPE is binary and this write raises TypeError.
# Make this exact probe use text pipes; get_cc_version otherwise hides the
# TypeError as "could not determine the compiler version".
ccroot, count = re.subn(
    r"(?m)^([ \t]*)p = Utils\.pproc\.Popen\(cmd, stdin=Utils\.pproc\.PIPE, stdout=Utils\.pproc\.PIPE, stderr=Utils\.pproc\.PIPE\)$",
    lambda m: m.group(1) + "p = Utils.pproc.Popen(cmd, stdin=Utils.pproc.PIPE, stdout=Utils.pproc.PIPE, stderr=Utils.pproc.PIPE, universal_newlines=True)",
    ccroot,
    count=1,
)
if count != 1:
    raise SystemExit("Could not enable text-mode pipes for the exact Waf compiler-version probe.")

# Talloc 2.1.14's Samba CHECK_STANDARD_LIBPATH() splits command output with a
# text delimiter. Other Waf subprocess helpers still return bytes, so decode
# that result before splitting.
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

# Decode compiler macro output before Waf parses it. The text-mode probe above
# returns str; retain compatibility if a caller explicitly requests bytes.
decode_needle = "out = str(out)"
if ccroot.count(decode_needle) != 1:
    raise SystemExit("Could not find the exact Waf compiler output conversion.")
ccroot = ccroot.replace(
    decode_needle,
    "out = out.decode('utf-8', errors='replace') if isinstance(out, bytes) else str(out)",
)
ccroot_path.write_text(ccroot)

# Python 2 treated text strings as byte strings. Python 3's hashlib rejects
# str in update(). Waf 1.5.19 still hashes environment lists and task IDs
# directly as text, which makes every configure compile task fail before the
# compiler result can be trusted.
utils = utils_path.read_text()
old_hash_list = "m.update(str(lst))"
if utils.count(old_hash_list) != 1:
    raise SystemExit("Could not find the exact legacy Waf h_list text hash.")
utils = utils.replace(old_hash_list, "m.update(str(lst).encode('utf-8'))", 1)

# The actual compiler tasks go through BuildContext.exec_command ->
# Utils.exec_command, not ccroot.get_cc_version. Force that central task
# subprocess boundary into text mode as well. It returns only the process
# status, so decoding stdout/stderr here cannot break callers.
exec_pattern = re.compile(r"(?m)^([ \t]*)proc = pproc\.Popen\(s, \*\*kw\)$")
utils, exec_count = exec_pattern.subn(
    lambda match: (
        match.group(1) + "kw.setdefault('universal_newlines', True)\n" +
        match.group(1) + "proc = pproc.Popen(s, **kw)"
    ),
    utils,
    count=1,
)
if exec_count != 1:
    raise SystemExit("Could not find the exact Waf task subprocess boundary.")
utils_path.write_text(utils)

task = task_path.read_text()
helper = """\ndef _waf_hash_update(digest, value):\n\tif isinstance(value, str):\n\t\tvalue = value.encode('utf-8')\n\tdigest.update(value)\n\n"""
import_needle = "from Utils import md5"
if task.count(import_needle) != 1:
    raise SystemExit("Could not find the exact Task.py md5 import.")
task = task.replace(import_needle, import_needle + helper, 1)
for old, new in (
    ("up = m.update", "up = lambda value: _waf_hash_update(m, value)"),
    ("up = self.m.update", "up = lambda value: _waf_hash_update(self.m, value)"),
):
    if task.count(old) != 1:
        raise SystemExit("Could not find the exact Task.py hash update site: %r" % old)
    task = task.replace(old, new, 1)
task_path.write_text(task)

# Exercise the same text/bytes boundary used by Waf's hash functions.
import hashlib
probe = hashlib.md5()
_waf_probe = lambda value: probe.update(value.encode('utf-8') if isinstance(value, str) else value)
_waf_probe("legacy-waf-text")
_waf_probe(b"binary-digest")
assert len(probe.digest()) == 16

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
                "__import__('binascii').hexlify((" + match.group("receiver") + ").encode('utf-8') if isinstance(" + match.group("receiver") + ", str) else " + match.group("receiver") + ").decode('ascii')"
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


# Talloc's CHECK_LARGEFILE uses execute=True, which attempts to run an
# Android ARM64 test binary on the Linux x86-64 GitHub runner. That makes a
# valid compile/link probe appear to fail. Check off_t at compile time instead:
# a negative array bound fails compilation if the target's off_t is < 8 bytes.
python3 - "$TALLOC_DIR/buildtools/wafsamba/samba_conftests.py" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
start = source.find("def CHECK_LARGEFILE(")
end = source.find("\n@conf", start)
if start < 0 or end < 0:
    raise SystemExit("Could not isolate the exact CHECK_LARGEFILE implementation.")
block = source[start:end]

# Samba/Talloc revisions use either spelling for the same off_t check.
old_tests = (
    "if (sizeof(off_t) < 8) return 1",
    "return !(sizeof(off_t) >= 8)",
)
counts = [block.count(test) for test in old_tests]
total = sum(counts)
if total != 4 or block.count("execute=True") != 4:
    raise SystemExit(
        "Unexpected CHECK_LARGEFILE layout: "
        f"test_counts={counts}, execute_true={block.count('execute=True')}; refusing an unverified patch."
    )

new_test = "typedef char boxmeta_off_t_must_be_64bit[(sizeof(off_t) >= 8) ? 1 : -1]; return 0"
for old_test in old_tests:
    block = block.replace(old_test, new_test)
block = block.replace("execute=True", "execute=False")
path.write_text(source[:start] + block + source[end:])
print("Patched Talloc large-file detection to compile-time target validation.")
PY


# The upstream Talloc archive command only includes bin/default/talloc*.o.
# Talloc itself references libreplace wrappers, so add the production
# lib/replace objects that provide rep_fprintf/rep_vsnprintf to the same
# static archive. The embedded build has already excluded replace-test.
python3 - "$WORK_DIR/make-talloc-static.sh" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
old = '"$AR" rcs "$STATIC_ROOT/lib/libtalloc.a" bin/default/talloc*.o'
new = '''REPLACE_OBJECTS=(bin/default/lib/replace/*.o)
if [ "${#REPLACE_OBJECTS[@]}" -eq 0 ]; then
    echo "No libreplace production objects were built; refusing to create an incomplete libtalloc.a." >&2
    exit 1
fi
"$AR" rcs "$STATIC_ROOT/lib/libtalloc.a" bin/default/talloc*.o "${REPLACE_OBJECTS[@]}"'''
if source.count(old) != 1:
    raise SystemExit("Could not uniquely locate the upstream Talloc archive command.")
path.write_text(source.replace(old, new, 1))
print("Included libreplace production objects in libtalloc.a.")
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
