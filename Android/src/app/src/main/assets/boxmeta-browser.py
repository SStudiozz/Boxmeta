#!/usr/bin/env python3
"""Boxmeta headless Chromium controller using the Chrome DevTools Protocol."""
import argparse
import base64
import json
import os
import shutil
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

try:
    from websockets.sync.client import connect
except Exception as exc:
    print("Missing Python package py3-websockets. Reinstall the Boxmeta browser tools.", file=sys.stderr)
    raise SystemExit(2) from exc

WORKSPACE = Path("/workspace").resolve()
META = WORKSPACE / ".boxmeta"
BROWSER = META / "browser"
PROFILE = Path("/var/lib/boxmeta-browser/profile")
SCREENSHOTS = BROWSER / "screenshots"
LOG_FILE = BROWSER / "chromium.log"
PID_FILE = BROWSER / "chromium.pid"
TARGET_FILE = BROWSER / "target.json"
CONSOLE_FILE = BROWSER / "console.json"
REMOTE = "http://127.0.0.1:9222"
MAX_LOGS = 500
MAX_SCREENSHOT_DIMENSION = 16384
FLAGS_FILE = BROWSER / "flags.txt"

# SwiftShader is Chromium's CPU software renderer. The Linux launcher applies
# taskset to the sandbox process before PRoot starts, so Chromium and its
# descendants inherit the selected single-core affinity.
DEFAULT_CHROMIUM_FLAGS = [
    "--enable-webgl",
    "--use-gl=angle",
    "--use-angle=swiftshader",
    "--enable-unsafe-swiftshader",
]
# These switches are controlled by Boxmeta to keep the DevTools endpoint local
# and the browser profile inside the managed private directory.
PROTECTED_FLAG_NAMES = {
    "--headless", "--no-sandbox", "--remote-debugging-address",
    "--remote-debugging-port", "--user-data-dir", "--disable-gpu",
    "--enable-webgl", "--use-gl", "--use-angle", "--enable-unsafe-swiftshader",
}

INSTRUMENTATION = r"""
(() => {
  if (window.__boxmetaConsoleInstalled) return true;
  window.__boxmetaConsoleInstalled = true;
  const records = [];
  const safe = (value) => {
    try {
      if (typeof value === "string") return value;
      if (value instanceof Error) return value.name + ": " + value.message + (value.stack ? "\n" + value.stack : "");
      const json = JSON.stringify(value);
      return json === undefined ? String(value) : json;
    } catch (_) { return String(value); }
  };
  const push = (level, args, source) => {
    records.push({
      time: new Date().toISOString(),
      level,
      message: Array.from(args || []).map(safe).join(" "),
      source: source || location.href
    });
    if (records.length > 500) records.splice(0, records.length - 500);
  };
  ["log", "info", "warn", "error", "debug", "trace"].forEach((level) => {
    const original = console[level] ? console[level].bind(console) : null;
    console[level] = (...args) => {
      push(level, args, "console");
      if (original) original(...args);
    };
  });
  window.addEventListener("error", (event) => {
    push("pageerror", [event.message || "Script error", event.filename || "", event.lineno || 0, event.colno || 0], event.filename || location.href);
  });
  window.addEventListener("unhandledrejection", (event) => {
    push("unhandledrejection", [event.reason], location.href);
  });
  window.__boxmetaConsole = records;
  window.__boxmetaPerf = { longTasks: 0, longTaskDurationMs: 0, cls: 0, lcpMs: null };
  try {
    if ("PerformanceObserver" in window) {
      try {
        new PerformanceObserver((list) => {
          for (const entry of list.getEntries()) {
            window.__boxmetaPerf.longTasks += 1;
            window.__boxmetaPerf.longTaskDurationMs += entry.duration || 0;
          }
        }).observe({type: "longtask", buffered: true});
      } catch (_) {}
      try {
        let clsValue = 0;
        new PerformanceObserver((list) => {
          for (const entry of list.getEntries()) {
            if (!entry.hadRecentInput) clsValue += entry.value || 0;
          }
          window.__boxmetaPerf.cls = clsValue;
        }).observe({type: "layout-shift", buffered: true});
      } catch (_) {}
      try {
        new PerformanceObserver((list) => {
          const entries = list.getEntries();
          if (entries.length) window.__boxmetaPerf.lcpMs = entries[entries.length - 1].startTime;
        }).observe({type: "largest-contentful-paint", buffered: true});
      } catch (_) {}
    }
  } catch (_) {}
  return true;
})()
"""

def read_limits():
    result = {}
    path = META / "resource-limits"
    try:
        for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
            if "=" in line:
                key, value = line.split("=", 1)
                result[key.strip()] = value.strip()
    except OSError:
        pass
    return result

def storage_limit_bytes():
    limits = read_limits()
    try:
        return max(512, min(4096, int(limits.get("browser_storage_limit_mib", "1024")))) * 1024 * 1024
    except ValueError:
        return 1024 * 1024 * 1024

def directory_size(path):
    total = 0
    if not path.exists():
        return 0
    for root, dirs, files in os.walk(path, followlinks=False):
        dirs[:] = [name for name in dirs if not (Path(root) / name).is_symlink()]
        for name in files:
            item = Path(root) / name
            try:
                if not item.is_symlink():
                    total += item.stat().st_size
            except OSError:
                pass
    return total

def installed_bytes():
    try:
        return max(0, int(read_limits().get("browser_install_bytes", "0")))
    except ValueError:
        return 0

def browser_storage_bytes():
    return installed_bytes() + directory_size(BROWSER) + directory_size(PROFILE)

def ensure_storage(projected=0):
    used = browser_storage_bytes()
    limit = storage_limit_bytes()
    if used + max(0, projected) > limit:
        raise RuntimeError(
            "Browser storage budget reached: "
            + f"{used // (1024 * 1024)} MiB used of {limit // (1024 * 1024)} MiB. "
            + "Remove old screenshots or clear the browser cache."
        )

def pid_value():
    try:
        pid = int(PID_FILE.read_text().strip())
        if pid <= 1:
            return None
        cmdline = Path(f"/proc/{pid}/cmdline").read_bytes().replace(b"\x00", b" ").decode("utf-8", "ignore")
        if "chromium-headless-shell" not in cmdline:
            return None
        os.kill(pid, 0)
        return pid
    except (OSError, ValueError):
        return None

def cpu_affinity(pid):
    try:
        for line in Path(f"/proc/{pid}/status").read_text(encoding="utf-8", errors="replace").splitlines():
            if line.startswith("Cpus_allowed_list:"):
                return line.split(":", 1)[1].strip()
    except OSError:
        pass
    return None

def http_json(path, method="GET", timeout=3):
    request = urllib.request.Request(REMOTE + path, method=method)
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.loads(response.read().decode("utf-8"))

def wait_for_devtools(timeout=35):
    deadline = time.monotonic() + timeout
    last_error = None
    while time.monotonic() < deadline:
        try:
            return http_json("/json/version", timeout=1)
        except Exception as exc:
            last_error = exc
            time.sleep(0.2)
    raise RuntimeError(f"Chromium DevTools endpoint did not become ready: {last_error}")

def target_info(create=True):
    try:
        saved = json.loads(TARGET_FILE.read_text())
        if saved.get("webSocketDebuggerUrl"):
            return saved
    except Exception:
        pass
    try:
        targets = http_json("/json/list")
        page = next((item for item in targets if item.get("type") == "page" and item.get("webSocketDebuggerUrl")), None)
        if page:
            TARGET_FILE.write_text(json.dumps(page))
            return page
    except Exception:
        pass
    if create:
        encoded = urllib.parse.quote("about:blank", safe="")
        page = http_json("/json/new?" + encoded, method="PUT")
        TARGET_FILE.write_text(json.dumps(page))
        return page
    raise RuntimeError("No active Chromium page target. Run: boxmeta browser start")

class DevTools:
    def __init__(self):
        self.target = target_info()
        self.ws = connect(
            self.target["webSocketDebuggerUrl"],
            open_timeout=12,
            close_timeout=2,
            max_size=32 * 1024 * 1024,
            proxy=None,
        )
        self.next_id = 0
        self.events = []

    def close(self):
        try:
            self.ws.close()
        except Exception:
            pass

    def send(self, method, params=None, timeout=15):
        self.next_id += 1
        command_id = self.next_id
        self.ws.send(json.dumps({"id": command_id, "method": method, "params": params or {}}))
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            message = json.loads(self.ws.recv(timeout=max(0.1, deadline - time.monotonic())))
            if message.get("id") == command_id:
                if "error" in message:
                    raise RuntimeError(method + ": " + json.dumps(message["error"]))
                return message.get("result", {})
            if "method" in message:
                self.events.append(message)
        raise TimeoutError(method + " timed out")

    def evaluate(self, expression, await_promise=False, timeout=20):
        result = self.send("Runtime.evaluate", {
            "expression": expression,
            "returnByValue": True,
            "awaitPromise": await_promise,
            "userGesture": True
        }, timeout=timeout)
        if "exceptionDetails" in result:
            details = result["exceptionDetails"]
            raise RuntimeError(details.get("text") or json.dumps(details))
        remote = result.get("result", {})
        return remote.get("value")

def read_custom_flags():
    if not FLAGS_FILE.exists():
        return []
    flags = []
    for raw in FLAGS_FILE.read_text(encoding="utf-8").splitlines():
        value = raw.strip()
        if not value or value.startswith("#"):
            continue
        if not value.startswith("--") or any(ch.isspace() for ch in value):
            raise RuntimeError("Invalid Chromium flag in " + str(FLAGS_FILE) + ": " + value)
        name = value.split("=", 1)[0]
        if name in PROTECTED_FLAG_NAMES or name.startswith("--remote-debugging-") or name.startswith("--user-data-dir"):
            raise RuntimeError("This Chromium flag is managed by Boxmeta and cannot be overridden: " + name)
        flags.append(value)
    return flags


def manage_flags(action, value=None):
    BROWSER.mkdir(parents=True, exist_ok=True)
    current = read_custom_flags()
    if action == "list":
        print("Default SwiftShader flags:")
        for flag in DEFAULT_CHROMIUM_FLAGS:
            print("  " + flag)
        print("Custom flags (" + str(FLAGS_FILE) + "):")
        if current:
            for flag in current:
                print("  " + flag)
        else:
            print("  (none)")
        print("Custom flags take effect after restarting Chromium.")
        return
    if action == "reset":
        FLAGS_FILE.unlink(missing_ok=True)
        print("Custom Chromium flags cleared. Default SwiftShader flags remain enabled.")
        print("Restart Chromium to apply.")
        return
    if not value or not value.startswith("--") or any(ch.isspace() for ch in value):
        raise RuntimeError("Provide one Chromium flag, for example: flags add --value=--disable-background-timer-throttling")
    name = value.split("=", 1)[0]
    if name in PROTECTED_FLAG_NAMES or name.startswith("--remote-debugging-") or name.startswith("--user-data-dir"):
        raise RuntimeError("This flag is managed by Boxmeta and cannot be overridden: " + name)
    if action == "add":
        if value not in current:
            current.append(value)
    elif action == "remove":
        current = [flag for flag in current if flag != value]
    FLAGS_FILE.write_text("\n".join(current) + ("\n" if current else ""), encoding="utf-8")
    print(("Added " if action == "add" else "Removed ") + value)
    print("Restart Chromium to apply the updated flags.")


def ensure_browser():
    pid = pid_value()
    if pid:
        return pid
    binary = shutil.which("chromium-headless-shell")
    if not binary:
        raise RuntimeError("Chromium is not installed. Tap Install headless browser in the Linux panel.")
    BROWSER.mkdir(parents=True, exist_ok=True)
    PROFILE.mkdir(parents=True, exist_ok=True)
    SCREENSHOTS.mkdir(parents=True, exist_ok=True)
    ensure_storage(8 * 1024 * 1024)
    try:
        LOG_FILE.parent.mkdir(parents=True, exist_ok=True)
        log = LOG_FILE.open("ab", buffering=0)
        command = [
            binary,
            "--headless",
            "--no-sandbox",
            "--disable-dev-shm-usage",
            "--enable-webgl",
            "--use-gl=angle",
            "--use-angle=swiftshader",
            "--enable-unsafe-swiftshader",
            "--no-first-run",
            "--no-default-browser-check",
            "--disable-background-networking",
            "--disable-component-update",
            "--disable-default-apps",
            "--disable-extensions",
            "--disable-sync",
            "--disable-crash-reporter",
            "--disable-features=Translate,BackForwardCache,MediaRouter",
            "--renderer-process-limit=2",
            "--remote-debugging-address=127.0.0.1",
            "--remote-debugging-port=9222",
            "--user-data-dir=" + str(PROFILE),
            "--disk-cache-size=33554432",
            "--media-cache-size=8388608",
            "--window-size=1280,720",
            "--hide-scrollbars",
        ] + read_custom_flags() + ["about:blank"]
        process = subprocess.Popen(
            command,
            stdin=subprocess.DEVNULL,
            stdout=log,
            stderr=subprocess.STDOUT,
            close_fds=True,
            start_new_session=True,
        )
        PID_FILE.write_text(str(process.pid))
        wait_for_devtools()
        target_info()
        return process.pid
    except Exception:
        pid = pid_value()
        if pid:
            try:
                os.killpg(pid, signal.SIGKILL)
            except OSError:
                pass
        try:
            PID_FILE.unlink()
        except OSError:
            pass
        raise
    finally:
        try:
            log.close()
        except Exception:
            pass

def stop_browser():
    pid = pid_value()
    if not pid:
        try:
            PID_FILE.unlink()
        except OSError:
            pass
        print("Browser is not running.")
        return
    try:
        os.killpg(pid, signal.SIGTERM)
    except OSError:
        try:
            os.kill(pid, signal.SIGTERM)
        except OSError:
            pass
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        try:
            os.kill(pid, 0)
            time.sleep(0.1)
        except OSError:
            break
    else:
        try:
            os.killpg(pid, signal.SIGKILL)
        except OSError:
            pass
    for path in (PID_FILE, TARGET_FILE):
        try:
            path.unlink()
        except OSError:
            pass
    print("Browser stopped.")

def install_instrumentation(devtools):
    devtools.send("Page.enable")
    devtools.send("Runtime.enable")
    devtools.send("Performance.enable")
    devtools.send("Log.enable")
    devtools.send("Page.addScriptToEvaluateOnNewDocument", {"source": INSTRUMENTATION})
    devtools.evaluate(INSTRUMENTATION)

def page_json(devtools, expression):
    return devtools.evaluate("JSON.stringify(" + expression + ")")

def merge_console(records):
    existing = []
    try:
        value = json.loads(CONSOLE_FILE.read_text())
        if isinstance(value, list):
            existing = value
    except Exception:
        pass
    seen = {(item.get("time"), item.get("level"), item.get("message")) for item in existing if isinstance(item, dict)}
    for item in records:
        if not isinstance(item, dict):
            continue
        key = (item.get("time"), item.get("level"), item.get("message"))
        if key not in seen:
            existing.append(item)
            seen.add(key)
    existing = existing[-MAX_LOGS:]
    BROWSER.mkdir(parents=True, exist_ok=True)
    CONSOLE_FILE.write_text(json.dumps(existing, indent=2, ensure_ascii=False))
    return existing

def capture_console(devtools):
    raw = page_json(devtools, "window.__boxmetaConsole || []")
    try:
        records = json.loads(raw) if isinstance(raw, str) else []
    except Exception:
        records = []
    return merge_console(records)

def require_url(value):
    parsed = urllib.parse.urlparse(value)
    if parsed.scheme not in ("http", "https", "file", "data"):
        raise ValueError("Use an http://, https://, file:// or data: URL.")
    return value

def navigate(url, wait_seconds=1.5):
    require_url(url)
    ensure_browser()
    devtools = DevTools()
    try:
        install_instrumentation(devtools)
        devtools.send("Page.navigate", {"url": url})
        deadline = time.monotonic() + max(1.0, min(60.0, wait_seconds + 25.0))
        state = ""
        while time.monotonic() < deadline:
            try:
                state = devtools.evaluate("document.readyState") or ""
            except Exception:
                state = ""
            if state == "complete":
                break
            time.sleep(0.15)
        time.sleep(max(0.0, min(10.0, wait_seconds)))
        capture_console(devtools)
        print(json.dumps({
            "url": devtools.evaluate("location.href"),
            "title": devtools.evaluate("document.title"),
            "readyState": devtools.evaluate("document.readyState"),
            "waitedSeconds": round(wait_seconds, 2)
        }, indent=2))
    finally:
        devtools.close()

def screenshot(filename=None, full_page=False):
    ensure_browser()
    ensure_storage(2 * 1024 * 1024)
    devtools = DevTools()
    try:
        install_instrumentation(devtools)
        if full_page:
            metrics = devtools.send("Page.getLayoutMetrics")
            size = metrics.get("cssContentSize") or metrics.get("contentSize") or {}
            width = int(min(MAX_SCREENSHOT_DIMENSION, max(1, size.get("width", 1280))))
            height = int(min(MAX_SCREENSHOT_DIMENSION, max(1, size.get("height", 720))))
            params = {
                "format": "png",
                "fromSurface": True,
                "captureBeyondViewport": True,
                "clip": {"x": 0, "y": 0, "width": width, "height": height, "scale": 1}
            }
        else:
            params = {"format": "png", "fromSurface": True, "captureBeyondViewport": False}
        data = devtools.send("Page.captureScreenshot", params, timeout=30).get("data")
        if not data:
            raise RuntimeError("Chromium returned an empty screenshot.")
        image_bytes = base64.b64decode(data)
        if filename:
            target = (BROWSER / filename).resolve()
            if not target.is_relative_to(BROWSER):
                raise ValueError("Screenshot path must stay inside the browser storage directory.")
        else:
            target = SCREENSHOTS / ("page-" + time.strftime("%Y%m%d-%H%M%S") + ".png")
        projected = len(image_bytes)
        ensure_storage(projected)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(image_bytes)
        if browser_storage_bytes() > storage_limit_bytes():
            target.unlink(missing_ok=True)
            raise RuntimeError("Screenshot removed because it exceeded the browser storage budget.")
        print(json.dumps({"screenshot": str(target), "bytes": len(image_bytes), "fullPage": full_page}))
    finally:
        devtools.close()

def performance():
    ensure_browser()
    devtools = DevTools()
    try:
        install_instrumentation(devtools)
        metrics = devtools.send("Performance.getMetrics").get("metrics", [])
        metric_map = {item.get("name"): item.get("value") for item in metrics}
        details = devtools.evaluate("""(() => {
          const nav = performance.getEntriesByType('navigation')[0];
          const paints = performance.getEntriesByType('paint');
          const resources = performance.getEntriesByType('resource');
          const perf = window.__boxmetaPerf || {};
          return {
            url: location.href,
            title: document.title,
            readyState: document.readyState,
            navigation: nav ? {
              durationMs: nav.duration,
              dnsMs: nav.domainLookupEnd - nav.domainLookupStart,
              connectMs: nav.connectEnd - nav.connectStart,
              responseMs: nav.responseEnd - nav.requestStart,
              domContentLoadedMs: nav.domContentLoadedEventEnd,
              loadEventMs: nav.loadEventEnd
            } : null,
            paints: Object.fromEntries(paints.map(p => [p.name, p.startTime])),
            resourceCount: resources.length,
            transferBytes: resources.reduce((n, r) => n + (r.transferSize || 0), 0),
            decodedBodyBytes: resources.reduce((n, r) => n + (r.decodedBodySize || 0), 0),
            longTasks: perf.longTasks || 0,
            longTaskDurationMs: perf.longTaskDurationMs || 0,
            cumulativeLayoutShift: perf.cls || 0,
            largestContentfulPaintMs: perf.lcpMs
          };
        })()""")
        print(json.dumps({"page": details, "devtoolsMetrics": metric_map}, indent=2, ensure_ascii=False))
    finally:
        devtools.close()

def get_console(errors_only=False, clear=False):
    ensure_browser()
    devtools = DevTools()
    try:
        install_instrumentation(devtools)
        records = capture_console(devtools)
        if clear:
            devtools.evaluate("window.__boxmetaConsole = []")
            CONSOLE_FILE.write_text("[]")
            records = []
        if errors_only:
            records = [item for item in records if item.get("level") in ("error", "pageerror", "unhandledrejection")]
        print(json.dumps(records[-MAX_LOGS:], indent=2, ensure_ascii=False))
    finally:
        devtools.close()

def html_dump(output=None):
    ensure_browser()
    devtools = DevTools()
    try:
        raw = devtools.evaluate("document.documentElement ? document.documentElement.outerHTML : ''") or ""
        if output:
            target = (BROWSER / output).resolve()
            if not target.is_relative_to(BROWSER):
                raise ValueError("HTML output path must stay inside the browser storage directory.")
            projected = len(raw.encode("utf-8"))
            ensure_storage(projected)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(raw, encoding="utf-8")
            print(f"HTML saved: {target} ({projected} bytes)")
        else:
            print(raw[:60000])
            if len(raw) > 60000:
                print("\n[HTML truncated to 60,000 characters; use: boxmeta browser html FILE]")
    finally:
        devtools.close()

def evaluate(expression):
    ensure_browser()
    devtools = DevTools()
    try:
        install_instrumentation(devtools)
        value = devtools.evaluate(expression, await_promise=True, timeout=30)
        print(json.dumps(value, indent=2, ensure_ascii=False, default=str))
    finally:
        devtools.close()

def gpu_info():
    ensure_browser()
    devtools = DevTools()
    try:
        result = devtools.evaluate("""(() => {
          const canvas = document.createElement('canvas');
          const gl = canvas.getContext('webgl2') || canvas.getContext('webgl');
          if (!gl) return {webgl: false, reason: 'WebGL context unavailable'};
          const ext = gl.getExtension('WEBGL_debug_renderer_info');
          return {
            webgl: true,
            version: gl.getParameter(gl.VERSION),
            shadingLanguage: gl.getParameter(gl.SHADING_LANGUAGE_VERSION),
            vendor: ext ? gl.getParameter(ext.UNMASKED_VENDOR_WEBGL) : gl.getParameter(gl.VENDOR),
            renderer: ext ? gl.getParameter(ext.UNMASKED_RENDERER_WEBGL) : gl.getParameter(gl.RENDERER)
          };
        })()""")
        print(json.dumps(result, indent=2))
    finally:
        devtools.close()

def status():
    pid = pid_value()
    version = None
    if pid:
        try:
            version = http_json("/json/version", timeout=2).get("Browser")
        except Exception:
            pass
    limits = read_limits()
    print(json.dumps({
        "installed": shutil.which("chromium-headless-shell") is not None,
        "running": pid is not None,
        "pid": pid,
        "version": version,
        "devtools": REMOTE if pid else None,
        "browserStorageMiB": round(browser_storage_bytes() / (1024 * 1024), 2),
        "browserStorageLimitMiB": storage_limit_bytes() // (1024 * 1024),
        "extraRamMiB": int(limits.get("browser_ram_extra_mib", "50")),
        "extraSwapMiB": int(limits.get("browser_swap_extra_mib", "30")),
        "selectedCpuCore": int(limits.get("cpu_core", "0")),
        "cpuAffinity": cpu_affinity(pid) if pid else None
    }, indent=2))

def main():
    parser = argparse.ArgumentParser(prog="boxmeta browser", description="Headless Chromium with Chrome DevTools Protocol.")
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("start")
    sub.add_parser("status")
    sub.add_parser("stop")
    p_open = sub.add_parser("open")
    p_open.add_argument("url")
    p_open.add_argument("--wait", type=float, default=1.5)
    p_goto = sub.add_parser("goto")
    p_goto.add_argument("url")
    p_goto.add_argument("--wait", type=float, default=1.5)
    p_shot = sub.add_parser("screenshot")
    p_shot.add_argument("file", nargs="?")
    p_shot.add_argument("--full", action="store_true")
    sub.add_parser("performance")
    p_console = sub.add_parser("console")
    p_console.add_argument("--clear", action="store_true")
    p_errors = sub.add_parser("errors")
    p_errors.add_argument("--clear", action="store_true")
    p_html = sub.add_parser("html")
    p_html.add_argument("file", nargs="?")
    p_eval = sub.add_parser("evaluate")
    p_eval.add_argument("javascript")
    sub.add_parser("gpu")
    p_flags = sub.add_parser("flags")
    flags_sub = p_flags.add_subparsers(dest="flags_action", required=True)
    flags_sub.add_parser("list")
    flags_sub.add_parser("reset")
    p_flag_add = flags_sub.add_parser("add")
    p_flag_add.add_argument("--value", required=True)
    p_flag_remove = flags_sub.add_parser("remove")
    p_flag_remove.add_argument("--value", required=True)
    args = parser.parse_args()

    if args.action == "flags":
        manage_flags(args.flags_action, getattr(args, "value", None))
    elif args.action == "gpu":
        gpu_info()
    elif args.action == "status":
        status()
    elif args.action == "stop":
        stop_browser()
    elif args.action == "start":
        pid = ensure_browser()
        devtools = DevTools()
        try:
            install_instrumentation(devtools)
            print(json.dumps({"started": True, "pid": pid, "url": devtools.evaluate("location.href")}, indent=2))
        finally:
            devtools.close()
    elif args.action in ("open", "goto"):
        navigate(args.url, args.wait)
    elif args.action == "screenshot":
        screenshot(args.file, args.full)
    elif args.action == "performance":
        performance()
    elif args.action == "console":
        get_console(clear=args.clear)
    elif args.action == "errors":
        get_console(errors_only=True, clear=args.clear)
    elif args.action == "html":
        html_dump(args.file)
    elif args.action == "evaluate":
        evaluate(args.javascript)

if __name__ == "__main__":
    try:
        BROWSER.mkdir(parents=True, exist_ok=True)
        main()
    except Exception as exc:
        print("Browser error: " + str(exc), file=sys.stderr)
        raise SystemExit(1)
