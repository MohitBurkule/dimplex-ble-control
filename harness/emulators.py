#!/usr/bin/env python3
"""Android emulator fleet, adb helpers, logcat collection and the debug broadcast client.

Everything here is plain asyncio subprocess work. The pure parts (argument builders, logcat and
trace parsing) are unit-tested without an emulator; the rest needs the Android toolchain that
CONTRACT.md points at:

    JAVA_HOME=$HOME/toolchain/jdk-17.0.21.1+2
    ANDROID_HOME=$HOME/toolchain/sdk
    ANDROID_AVD_HOME=$HOME/toolchain/avd

Ports: emulator-5554 belongs to someone else. The harness uses 5560, 5562, 5564, ...
"""
import asyncio
import contextlib
import json
import os
import re
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FIRST_PORT = 5560          # 5554 is reserved for the other agent; ours start at 5560
PORT_STEP = 2
PACKAGE = "com.mohit.dimplex"
DEBUG_RECEIVER = "com.mohit.dimplex/com.mohit.dimplex.debug.DebugReceiver"
EXTERNAL_FILES = f"/sdcard/Android/data/{PACKAGE}/files"
APK_PATH = ROOT / "android/app/build/outputs/apk/debug/app-debug.apk"
# DIMTRACE/DIMDBG carry the harness evidence; DimplexHub/DimplexRemote carry the app's own
# warnings (bind failures, accept errors, peer problems) that explain a stuck run.
LOG_TAGS = ("DIMTRACE", "DIMDBG", "DimplexHub", "DimplexRemote")


# --------------------------------------------------------------------------- environment
def toolchain_env(base=None):
    """The env CONTRACT.md asks for, with the documented toolchain paths as defaults."""
    env = dict(os.environ if base is None else base)
    home = Path(env.get("HOME", str(Path.home())))
    java_home = env.get("JAVA_HOME") or str(home / "toolchain/jdk-17.0.21.1+2")
    android_home = env.get("ANDROID_HOME") or str(home / "toolchain/sdk")
    env.update({
        "JAVA_HOME": java_home,
        "ANDROID_HOME": android_home,
        "ANDROID_AVD_HOME": env.get("ANDROID_AVD_HOME") or str(home / "toolchain/avd"),
        "JAVA_TOOL_OPTIONS": env.get("JAVA_TOOL_OPTIONS", "-Djava.net.preferIPv4Stack=true"),
    })
    path = [f"{java_home}/bin", f"{android_home}/platform-tools", f"{android_home}/emulator"]
    env["PATH"] = os.pathsep.join(path + [env.get("PATH", "")])
    return env


def emulator_binary(env):
    return str(Path(env["ANDROID_HOME"]) / "emulator" / "emulator")


def adb_binary(env):
    return str(Path(env["ANDROID_HOME"]) / "platform-tools" / "adb")


def emulator_args(avd, port, extra=()):
    """Headless, read-only emulator on a dedicated port (read-only shares one installed image)."""
    args = [
        "-avd", avd,
        "-port", str(port),
        "-read-only",
        "-no-window",
        "-no-audio",
        "-no-snapshot",
        "-no-boot-anim",
        "-gpu", "swiftshader_indirect",
        "-memory", "1536",
    ]
    args.extend(extra)
    return args


def serial_for(port):
    return f"emulator-{port}"


def private_avd_name(port):
    """AVD the harness creates for itself when the shared image is locked by another emulator."""
    return f"harness-{port}"


CONFLICT_MARKER = "Another emulator instance is running"


def avd_conflict(log_text):
    """True when the emulator refused to start because another instance holds the AVD."""
    return CONFLICT_MARKER in (log_text or "")


def read_avd_config(avd_home, avd):
    """Parse an AVD's config.ini into a dict (empty when it does not exist)."""
    path = Path(avd_home) / f"{avd}.avd" / "config.ini"
    values = {}
    if not path.is_file():
        return values
    for line in path.read_text(errors="replace").splitlines():
        if "=" not in line:
            continue
        key, _, value = line.partition("=")
        values[key.strip()] = value.strip()
    return values


def system_image_package(config):
    """config.ini image.sysdir.1 -> the sdkmanager package id avdmanager wants."""
    sysdir = (config or {}).get("image.sysdir.1")
    if not sysdir:
        return None
    parts = [p for p in sysdir.strip("/").split("/") if p]
    return ";".join(parts) if len(parts) >= 3 else None


def avdmanager_binary(env):
    return str(Path(env["ANDROID_HOME"]) / "cmdline-tools" / "latest" / "bin" / "avdmanager")


def port_for_index(index):
    return FIRST_PORT + PORT_STEP * index


# --------------------------------------------------------------------------- parsing
LOG_RE = re.compile(r"^(?P<ts>\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d+)\s+(?P<pid>\d+)\s+(?P<tid>\d+)\s+"
                    r"(?P<level>[VDIWEF])\s+(?P<tag>[^:]+?)\s*:\s(?P<msg>.*)$")


def parse_logcat_line(line):
    """One `logcat -v threadtime` line -> dict, or None for continuation lines."""
    m = LOG_RE.match(line.rstrip("\n"))
    if not m:
        return None
    out = m.groupdict()
    out["full"] = line.rstrip("\n")
    return out


def parse_trace_line(line):
    """A DIMTRACE logcat line -> the JSON object the Trace API wrote, or None."""
    rec = parse_logcat_line(line)
    if not rec or rec["tag"] != "DIMTRACE":
        return None
    try:
        obj = json.loads(rec["msg"])
    except json.JSONDecodeError:
        return None
    return obj if isinstance(obj, dict) else None


def logcat_argv(tags=LOG_TAGS):
    """logcat filter: our tags at info, plus everything a crash/ANR shows up in."""
    argv = ["logcat", "-T", "1", "-v", "threadtime"]
    for tag in tags:
        argv.append(f"{tag}:V")
    argv += ["AndroidRuntime:E", "ActivityManager:I", "StrictMode:E", "*:S"]
    return argv


CRASH_PATTERNS = (
    ("fatal", re.compile(r"FATAL EXCEPTION")),
    ("anr", re.compile(r"ANR in |ANR: ")),
    ("strictmode", re.compile(r"StrictMode policy violation")),
    ("native_crash", re.compile(r"Fatal signal \d+|\*\*\* \*\*\* \*\*\* \*\*\*")),
)


def trace_pids(lines):
    """PIDs seen in DIMTRACE lines: the app processes this run actually ran in."""
    pids = set()
    for line in lines:
        if parse_trace_line(line):
            rec = parse_logcat_line(line)
            if rec:
                pids.add(rec["pid"])
    return pids


def scan_crashes(lines, package=PACKAGE, pids=None):
    """Crash/ANR/StrictMode evidence *of the app under test* in collected logcat lines.

    The emulator logcat also carries every other process on the device (systemui, chrome,
    gms), and those crash or ANR on a loaded host for reasons that have nothing to do with the
    app. A crash block names its process a line or two after the header ("Process: <pkg>, PID:"),
    an ANR names it inline ("ANR in <pkg>"), so both are matched against [package].
    """
    hits = []
    last_of_kind = {}
    our_pids = set(pids or ())
    for i, line in enumerate(lines):
        rec = parse_logcat_line(line)
        hay = line if rec is None else f'{rec["tag"]}: {rec["msg"]}'
        kind = next((k for k, pattern in CRASH_PATTERNS if pattern.search(hay)), None)
        if kind is None:
            continue
        # a crash block (fatal exception / native crash) names its process in the next few lines;
        # an ANR names it inline; StrictMode only exists in the process that enabled it, where the
        # harness trace tells us the app's pid
        window = "\n".join(lines[i:i + 8])
        ours = package in hay or package in window or (rec and rec["pid"] in our_pids)
        if not ours:
            continue
        if i - last_of_kind.get(kind, -100) < 8:
            continue       # same block, already recorded
        last_of_kind[kind] = i
        hits.append({"kind": kind, "line": line.rstrip("\n"), "t": rec and rec["ts"]})
    return hits


def reply_filename(seq):
    return f"debug-reply-{seq}.json"


def _answers(reply, seq):
    """A reply belongs to `seq` when it carries no seq or one at least as new (stale files do not)."""
    if not isinstance(reply, dict):
        return False
    got = reply.get("seq")
    if got is None:
        return True
    try:
        return int(got) >= int(seq)
    except (TypeError, ValueError):
        return True


# --------------------------------------------------------------------------- UI automation
UI_DUMP_PATH = "/sdcard/window.xml"
NODE_RE = re.compile(r"<node\b[^>]*?/?>")
ATTR_RE = re.compile(r'([\w:-]+)="([^"]*)"')
BOUNDS_RE = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


def parse_ui_nodes(xml):
    """uiautomator dump -> [{"text","desc","x","y","bounds","clickable"}], one per visible node."""
    nodes = []
    for element in NODE_RE.findall(xml or ""):
        attrs = dict(ATTR_RE.findall(element))
        bounds = BOUNDS_RE.search(attrs.get("bounds", ""))
        if not bounds:
            continue
        x1, y1, x2, y2 = (int(v) for v in bounds.groups())
        nodes.append({
            "text": attrs.get("text", ""),
            "desc": attrs.get("content-desc", ""),
            "resource": attrs.get("resource-id", ""),
            "clickable": attrs.get("clickable") == "true",
            "bounds": (x1, y1, x2, y2),
            "x": (x1 + x2) // 2,
            "y": (y1 + y2) // 2,
        })
    return nodes


def find_ui_node(nodes, text, exact=False):
    """First node whose text or content description matches; case insensitive."""
    needle = text.strip().lower()
    for node in nodes:
        for field in ("text", "desc"):
            value = (node.get(field) or "").strip().lower()
            if not value:
                continue
            if (value == needle) if exact else (needle in value):
                return node
    return None


class UiAutomator:
    """Best-effort UI driving with adb: uiautomator dump, tap by text, rotate, background."""

    def __init__(self, adb, package=PACKAGE):
        self.adb = adb
        self.package = package

    async def dump_xml(self):
        await self.adb.shell("uiautomator", "dump", UI_DUMP_PATH, timeout=30)
        res = await self.adb.cat(UI_DUMP_PATH) if hasattr(self.adb, "cat") else \
            await self.adb.shell("cat", UI_DUMP_PATH, timeout=30)
        return res.out if res.ok else ""

    async def nodes(self):
        return parse_ui_nodes(await self.dump_xml())

    async def find(self, text, exact=False):
        return find_ui_node(await self.nodes(), text, exact=exact)

    async def tap_xy(self, x, y):
        return await self.adb.shell("input", "tap", str(int(x)), str(int(y)), timeout=20)

    async def tap(self, text, exact=False):
        node = await self.find(text, exact=exact)
        if not node:
            return False
        await self.tap_xy(node["x"], node["y"])
        return True

    async def launch(self):
        return await self.adb.shell("monkey", "-p", self.package, "-c",
                                    "android.intent.category.LAUNCHER", "1", timeout=30)

    async def rotate(self, rotation=1):
        await self.adb.shell("settings", "put", "system", "accelerometer_rotation", "0", timeout=20)
        return await self.adb.shell("settings", "put", "system", "user_rotation", str(rotation),
                                    timeout=20)

    async def home(self):
        return await self.adb.shell("input", "keyevent", "KEYCODE_HOME", timeout=20)

    async def back(self):
        return await self.adb.shell("input", "keyevent", "KEYCODE_BACK", timeout=20)

    async def wait_text(self, text, timeout=10.0, exact=False):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            node = await self.find(text, exact=exact)
            if node:
                return node
            await asyncio.sleep(0.5)
        return None


# --------------------------------------------------------------------------- subprocess plumbing
class Result:
    def __init__(self, rc, out, err):
        self.rc, self.out, self.err = rc, out, err

    @property
    def ok(self):
        return self.rc == 0

    def __repr__(self):
        return f"Result(rc={self.rc}, out={self.out[:120]!r})"


class CommandRunner:
    """Runs external commands; swap for a fake in tests."""

    def __init__(self, env=None):
        self.env = toolchain_env(env)

    async def run(self, argv, timeout=60.0, stdin=None):
        proc = await asyncio.create_subprocess_exec(
            *argv,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            stdin=asyncio.subprocess.DEVNULL if stdin is None else asyncio.subprocess.PIPE,
            env=self.env,
        )
        try:
            out, err = await asyncio.wait_for(proc.communicate(stdin), timeout)
        except asyncio.TimeoutError:
            with contextlib.suppress(ProcessLookupError):
                proc.kill()
            return Result(124, "", f"timeout after {timeout}s: {' '.join(argv)}")
        return Result(proc.returncode, out.decode(errors="replace"), err.decode(errors="replace"))


# --------------------------------------------------------------------------- adb
class Adb:
    """adb for one device serial."""

    def __init__(self, serial, runner=None):
        self.serial = serial
        self.runner = runner or CommandRunner()

    @property
    def adb(self):
        return adb_binary(self.runner.env)

    async def run(self, *args, timeout=60.0):
        return await self.runner.run([self.adb, "-s", self.serial, *args], timeout=timeout)

    async def shell(self, *args, timeout=60.0):
        return await self.run("shell", *args, timeout=timeout)

    async def wait_for_device(self, timeout=180.0):
        return await self.run("wait-for-device", timeout=timeout)

    async def boot_completed(self):
        res = await self.shell("getprop", "sys.boot_completed", timeout=15)
        return res.ok and res.out.strip() == "1"

    async def wait_boot(self, timeout=240.0, poll=1.0):
        deadline = time.monotonic() + timeout
        await self.wait_for_device(timeout=min(timeout, 120))
        while time.monotonic() < deadline:
            if await self.boot_completed():
                # boot_completed flips slightly before the launcher is usable
                res = await self.shell("pm", "path", "android", timeout=20)
                if res.ok and "package:" in res.out:
                    return True
            await asyncio.sleep(poll)
        raise TimeoutError(f"{self.serial} did not finish booting in {timeout}s")

    async def install(self, apk, replace=True):
        args = ["install", "-r" if replace else "", "-t", str(apk)]
        res = await self.run(*[a for a in args if a], timeout=300)
        if not res.ok or "Success" not in res.out:
            raise RuntimeError(f"adb install failed on {self.serial}: {res.out}{res.err}")
        return res

    async def forward(self, host_port, device_port):
        return await self.run("forward", f"tcp:{host_port}", f"tcp:{device_port}", timeout=20)

    async def forward_list(self):
        res = await self.run("forward", "--list", timeout=20)
        return res.out

    async def reverse(self, device_port, host_port):
        return await self.run("reverse", f"tcp:{device_port}", f"tcp:{host_port}", timeout=20)

    async def getprop(self, name):
        res = await self.shell("getprop", name, timeout=15)
        return res.out.strip()

    async def cat(self, path, timeout=30.0):
        return await self.shell("cat", path, timeout=timeout)

    async def ls(self, path, timeout=20.0):
        return await self.shell("ls", path, timeout=timeout)

    async def force_stop(self):
        return await self.shell("am", "force-stop", PACKAGE, timeout=30)

    async def broadcast(self, cmd, payload=None, seq=None, timeout=30.0):
        argv = ["am", "broadcast", "-n", DEBUG_RECEIVER, "-a", f"{PACKAGE}.DEBUG",
                "--es", "cmd", cmd]
        if payload is not None:
            argv += ["--es", "json", json.dumps(payload)]
        if seq is not None:
            argv += ["--es", "seq", str(seq)]
        # adb joins the args and the device shell parses them again: quote every one (JSON has quotes)
        import shlex
        return await self.shell(" ".join(shlex.quote(a) for a in argv), timeout=timeout)


# --------------------------------------------------------------------------- debug receiver
class DebugReceiver:
    """`adb shell am broadcast ... DebugReceiver` plus reading the JSON reply file."""

    def __init__(self, adb, files_dir=EXTERNAL_FILES, package=PACKAGE):
        self.adb = adb
        self.files_dir = files_dir
        self.package = package
        self.seq = 0

    def next_seq(self):
        self.seq += 1
        return self.seq

    async def send(self, cmd, payload=None, seq=None, timeout=10.0, settle=1.0, poll=0.25):
        """Broadcast a command and wait for its JSON reply. Returns the reply dict.

        Raises TimeoutError when the app never answers, with what adb said about the broadcast.
        The receiver is expected to write `files/debug-reply-<seq>.json`; if it does not, the
        newest reply file (and then the DIMDBG log line) is used instead.
        """
        seq = seq or self.next_seq()
        res = await self.adb.broadcast(cmd, payload, seq=seq, timeout=timeout + 10)
        if not res.ok and "Broadcast completed" not in res.out:
            raise TimeoutError(f"broadcast {cmd} failed: {res.out}{res.err}")
        deadline = time.monotonic() + timeout
        await asyncio.sleep(min(settle, timeout))
        tried = self.files_dir + "/" + reply_filename(seq)
        while time.monotonic() < deadline:
            reply = await self._read_json(tried)
            if reply is not None and _answers(reply, seq):
                return reply
            reply = await self._newest_reply(seq)
            if reply is not None:
                return reply
            await asyncio.sleep(poll)
        raise TimeoutError(f"no debug reply for {cmd} (seq {seq}); broadcast said: {res.out.strip()}")

    async def _read_json(self, path):
        res = await self.adb.cat(path)
        if not res.ok or not res.out.strip().startswith("{"):
            return None
        try:
            return json.loads(res.out)
        except json.JSONDecodeError:
            return None

    async def _newest_reply(self, seq=None):
        """The newest reply file, but only when it answers `seq` (a stale file must never be used)."""
        res = await self.adb.ls(self.files_dir)
        if not res.ok:
            return None
        names = [n for n in res.out.split() if n.startswith("debug-reply-") and n.endswith(".json")]
        if not names:
            return None
        reply = await self._read_json(f"{self.files_dir}/{names[-1]}")
        if reply is None:
            return None
        if seq is not None and not _answers(reply, seq):
            return None
        return reply

    async def clear_replies(self):
        await self.adb.shell("rm", "-f", f"{self.files_dir}/debug-reply-*.json".replace("*", "*"),
                             timeout=20)


# --------------------------------------------------------------------------- logcat
class LogcatCollector:
    """Streams `adb logcat` into a file; parses DIMTRACE and crash evidence afterwards."""

    def __init__(self, adb, path, tags=LOG_TAGS):
        self.adb = adb
        self.path = Path(path)
        self.tags = tags
        self.proc = None
        self._file = None

    async def start(self):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self._file = open(self.path, "ab")
        argv = [self.adb.adb, "-s", self.adb.serial, *logcat_argv(self.tags)]
        self.proc = await asyncio.create_subprocess_exec(
            *argv, stdout=self._file, stderr=asyncio.subprocess.STDOUT,
            env=self.adb.runner.env)
        return self

    async def stop(self, timeout=10.0):
        if self.proc and self.proc.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                self.proc.terminate()
            with contextlib.suppress(asyncio.TimeoutError, ProcessLookupError):
                await asyncio.wait_for(self.proc.wait(), timeout)
            if self.proc.returncode is None:
                with contextlib.suppress(ProcessLookupError):
                    self.proc.kill()
        if self._file:
            self._file.flush()
            self._file.close()
            self._file = None

    def lines(self):
        if not self.path.exists():
            return []
        return self.path.read_text(errors="replace").splitlines()

    def traces(self):
        return [t for t in (parse_trace_line(line) for line in self.lines()) if t]

    def crashes(self):
        lines = self.lines()
        return scan_crashes(lines, pids=trace_pids(lines))


# --------------------------------------------------------------------------- emulator
class Emulator:
    """One headless emulator from a shared AVD image, on its own even port."""

    def __init__(self, index=0, avd="node0", name=None, runner=None, log_dir=None, port=None,
                 boot_timeout=240.0, extra_args=(), avd_clone=True):
        self.index = index
        self.avd = avd
        self.avd_source = avd
        self.avd_clone = avd_clone
        self.port = port or port_for_index(index)
        self.name = name or f"node{index}"
        self.runner = runner or CommandRunner()
        self.log_dir = Path(log_dir) if log_dir else (ROOT / "harness/out/emulators")
        self.boot_timeout = boot_timeout
        self.extra_args = list(extra_args)
        self.proc = None
        self.adb = Adb(serial_for(self.port), self.runner)
        self._log = None

    @property
    def serial(self):
        return serial_for(self.port)

    @property
    def emulator_binary(self):
        return emulator_binary(self.runner.env)

    def argv(self, avd=None):
        return [self.emulator_binary,
                *emulator_args(avd or self.avd, self.port, self.extra_args)]

    async def start(self, wait=True):
        if self.port == 5554:
            raise RuntimeError("emulator-5554 belongs to another agent; pick 5560+")
        self.log_dir.mkdir(parents=True, exist_ok=True)
        self.log_path = self.log_dir / f"emulator-{self.port}.log"
        await self._launch(self.avd)
        if wait:
            await self._boot_or_clone()
        return self

    async def _launch(self, avd):
        self.avd = avd
        self._log_pos = self.log_path.stat().st_size if self.log_path.exists() else 0
        self._log = open(self.log_path, "ab")
        # stdin must not be inherited: the emulator console reads it, and an inherited pipe that
        # closes (shell exits, driver restarts) makes the emulator shut itself down.
        self.proc = await asyncio.create_subprocess_exec(
            *self.argv(avd), stdin=asyncio.subprocess.DEVNULL,
            stdout=self._log, stderr=asyncio.subprocess.STDOUT, env=self.runner.env)
        return self

    def log_tail(self, limit=4000):
        try:
            self._log.flush()
        except ValueError:
            pass
        text = self.log_path.read_text(errors="replace") if self.log_path.exists() else ""
        return text[-limit:]

    async def _boot_or_clone(self):
        """Boot, or — when another emulator already owns the shared AVD — clone it and retry.

        An emulator started read-write holds the AVD lock, so a second instance from the same AVD
        is refused even with -read-only. Cloning means creating a private AVD from the same system
        image (cheap, the image is shared) and booting that instead.
        """
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            if self.proc.returncode is not None:
                break
            if avd_conflict(self.log_tail()):
                break
            if await self.adb.boot_completed():
                return True
            await asyncio.sleep(0.3)
        if avd_conflict(self.log_tail()):
            if not self.avd_clone:
                raise RuntimeError(
                    f"AVD {self.avd_source!r} is locked by another emulator and cloning is "
                    f"disabled; close the other emulator or allow the harness to clone the AVD")
            await self._stop_process()
            clone = await self._create_private_avd()
            await self._launch(clone)
        return await self.wait_boot()

    async def _create_private_avd(self):
        """Create (or refresh) a private AVD from the source AVD's system image."""
        name = private_avd_name(self.port)
        config = read_avd_config(self.runner.env["ANDROID_AVD_HOME"], self.avd_source)
        package = system_image_package(config)
        if not package:
            raise RuntimeError(f"cannot tell which system image AVD {self.avd_source!r} uses")
        argv = [avdmanager_binary(self.runner.env), "create", "avd", "-n", name, "-k", package,
                "--force"]
        device = config.get("hw.device.name")
        if device:
            argv += ["--device", device]
        res = await self.runner.run(argv, timeout=300, stdin=b"no\n")
        if not res.ok or "Error" in res.out:
            raise RuntimeError(f"avdmanager could not create {name}: {res.out}{res.err}")
        self.cloned_from = self.avd_source
        return name

    async def _stop_process(self):
        if self.proc and self.proc.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                self.proc.terminate()
            with contextlib.suppress(asyncio.TimeoutError):
                await asyncio.wait_for(self.proc.wait(), 10)
        if self._log:
            with contextlib.suppress(ValueError):
                self._log.close()
            self._log = None

    async def wait_boot(self):
        return await self.adb.wait_boot(timeout=self.boot_timeout)

    async def stop(self, timeout=20.0):
        self.cloned_from = getattr(self, "cloned_from", None)
        if self.proc and self.proc.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                self.proc.terminate()
            try:
                await asyncio.wait_for(self.proc.wait(), timeout)
            except asyncio.TimeoutError:
                with contextlib.suppress(ProcessLookupError):
                    self.proc.kill()
                with contextlib.suppress(asyncio.TimeoutError):
                    await asyncio.wait_for(self.proc.wait(), 10)
        if self._log:
            with contextlib.suppress(ValueError):
                self._log.close()
            self._log = None

    async def kill(self):
        """Stop this emulator only, never someone else's (no pkill, no global adb kill)."""
        if self.proc and self.proc.returncode is None:
            await self.stop()
        else:
            await self.adb.run("emu", "kill", timeout=10)

    async def install(self, apk=APK_PATH):
        return await self.adb.install(apk)

    def logcat(self, path):
        return LogcatCollector(self.adb, path)

    def __repr__(self):
        return f"Emulator({self.name}, {self.serial})"


def apk_available(path=APK_PATH):
    return Path(path).is_file() and Path(path).stat().st_size > 0


def apk_missing_message(path=APK_PATH):
    return (f"debug APK not found at {path}\n"
            f"build it with:  cd {ROOT}/android && ./gradlew :app:assembleDebug\n"
            f"(or re-run with --fake to drive the harness against the simulated hubs)")


def check_toolchain(env=None):
    """Report what is missing from the Android toolchain, without starting anything."""
    env = env or toolchain_env()
    problems = []
    for label, path in (("emulator", emulator_binary(env)), ("adb", adb_binary(env)),
                        ("java", str(Path(env["JAVA_HOME"]) / "bin" / "java"))):
        if not Path(path).exists():
            problems.append(f"{label} not found at {path}")
    if not Path(env["ANDROID_AVD_HOME"]).exists():
        problems.append(f"ANDROID_AVD_HOME missing: {env['ANDROID_AVD_HOME']}")
    return problems
