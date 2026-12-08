#!/usr/bin/env python3
"""Node abstraction: one phone participating in a run, as hub and/or remote.

Two implementations behind the same interface:

`EmulatorNode`  a real Android emulator running the debug APK: config/start/stop/dump/reset/ui_event
                go through the DebugReceiver broadcast, hub HTTP through an `adb forward`, and traces
                come from the DIMTRACE logcat tag.
`FakeNode`      an in-process Python hub (`harness/fakehub.py`) speaking the same HTTP API and the
                same radio protocol, so the driver, scenarios and report can be developed and
                tested without the APK.

The scenario code only ever sees this interface.
"""
import asyncio
import json
import time
from pathlib import Path

from harness import emulators as emu
from harness.fakehub import FakeHub

DEFAULT_TOKEN = "harness-token"
DEVICE_HUB_PORT = 8099        # the port the app's hub server listens on inside the phone
HOST_PORT_BASE = 9410         # adb forward ports on the host, one per node


class NodeError(RuntimeError):
    pass


def ports_for(index):
    """Host-side ports for node `index`: the adb-forwarded hub port, and an ephemeral netproxy
    route port (0) so parallel runs and parallel agents never collide."""
    return {"host": HOST_PORT_BASE + index * 2, "route": 0}


class Node:
    """The interface scenarios use. Subclasses fill in the transport."""

    kind = "node"

    def __init__(self, name, token=DEFAULT_TOKEN):
        self.name = name
        self.token = token
        self.cfg = {}

    # --- lifecycle ---
    async def configure(self, cfg):
        self.cfg = dict(cfg)
        raise NotImplementedError

    async def start(self):
        raise NotImplementedError

    async def stop(self):
        raise NotImplementedError

    async def reset(self):
        raise NotImplementedError

    async def dump(self):
        raise NotImplementedError

    async def ui_event(self, name, **kv):
        raise NotImplementedError

    # --- hub HTTP ---
    async def request(self, method, path, body=None, base=None, token=None, timeout=15.0):
        raise NotImplementedError

    async def get(self, path, **kw):
        return await self.request("GET", path, **kw)

    async def post(self, path, body=None, **kw):
        return await self.request("POST", path, body=body, **kw)

    @property
    def serves_hub(self):
        """True when this node runs the hub HTTP server (a remote-only phone does not).

        The app stops TrackerService in remote mode (DebugReceiver.start), and the hub server lives
        in that service, so a remote node answers no /api or /debug HTTP at all: its state is only
        visible through the DebugReceiver `dump`.
        """
        remote = (self.cfg or {}).get("remote") or {}
        return bool((self.cfg or {}).get("hubEnabled", True)) and not remote.get("enabled")

    # --- evidence ---
    def traces(self):
        return []

    def crashes(self):
        return []

    async def close(self):
        pass

    def __repr__(self):
        return f"{type(self).__name__}({self.name})"


class HttpMixin:
    """Shared JSON-over-HTTP client for nodes' hub APIs."""

    #: Covers the moment between app start and the socket being bound. network_churn does not use it.
    RETRY_DELAYS = (0.5, 1.0, 2.0)

    async def _http(self, base, method, path, body=None, token=None, timeout=15.0):
        import aiohttp
        url = base.rstrip("/") + path
        headers = {"Authorization": f"Bearer {token}"} if token else {}
        attempts = 1 + (len(self.RETRY_DELAYS) if method in ("GET", "HEAD") else 0)
        last_error = None
        for attempt in range(attempts):
            try:
                async with aiohttp.ClientSession(
                        timeout=aiohttp.ClientTimeout(total=timeout)) as s:
                    async with s.request(method, url, headers=headers, json=body) as res:
                        text = await res.text()
                        try:
                            payload = json.loads(text) if text else None
                        except json.JSONDecodeError:
                            payload = {"text": text}
                        if res.status >= 400:
                            raise NodeError(f"{method} {url} -> {res.status}: {text[:400]}")
                        return payload
            except (aiohttp.ClientConnectionError, ConnectionResetError) as e:
                last_error = e
                if attempt + 1 >= attempts:
                    break
                await asyncio.sleep(self.RETRY_DELAYS[attempt])
        raise NodeError(f"{method} {url} failed after {attempts} attempt(s): {last_error}")


class FakeNode(HttpMixin, Node):
    """Python hub speaking the same API as the app (and the real radio protocol)."""

    kind = "fake"

    def __init__(self, name, radio_host="127.0.0.1", radio_port=9100, token=DEFAULT_TOKEN,
                 seed=0, host="127.0.0.1", poll_seconds=5.0):
        super().__init__(name, token)
        self.hub = FakeHub(name, radio_host, radio_port, token=token, seed=seed,
                           host=host, poll_seconds=poll_seconds)
        self.hub.token = token
        self.served = False

    @property
    def url(self):
        return f"http://{self.hub.host}:{self.hub.port}"

    async def serve(self):
        if not self.served:
            await self.hub.serve()
            self.served = True
        return self

    async def configure(self, cfg):
        self.cfg = dict(cfg)
        self.hub.poll_seconds = float(cfg.get("pollSeconds") or self.hub.poll_seconds)
        return await self.hub.configure(cfg)

    async def start(self):
        await self.hub.start()
        return {"ok": True}

    async def stop(self):
        await self.hub.stop()
        return {"ok": True}

    async def reset(self):
        await self.hub.reset()
        return {"ok": True}

    async def dump(self):
        return self.hub.dump()

    async def ui_event(self, name, **kv):
        heater = kv.pop("heater", None)
        if name == "set_temp":
            what, body = "temp", {"temp": int(kv["temp"])}
        elif name == "set_mode":
            what, body = "mode", {"mode": kv.get("mode")}
        elif name == "off":
            what, body = "mode", {"mode": "off"}
        elif name == "refresh":
            what, body = "refresh", {}
        else:
            raise NodeError("unknown ui_event "
                            f"{name!r}; have set_temp, set_mode, off, refresh")
        body.update({k: v for k, v in kv.items() if k not in body})
        cmd, status, err = await self.hub.command(heater, what, body)
        if cmd is None:
            raise NodeError(err or "ui_event failed")
        return cmd

    async def request(self, method, path, body=None, base=None, token=None, timeout=15.0):
        return await self._http(base or self.url, method, path, body,
                                token=self.token if token is None else token, timeout=timeout)

    async def set_tailscale(self, up):
        """Debug hook: fake the tun interface state (the real app reads the network)."""
        return await self._http(self.url, "POST", "/debug/tailscale", {"up": up}, token=self.token)

    def ui(self):
        raise NodeError("FakeNode has no UI; drive --fake ui scenarios through ui_event")

    def traces(self):
        return list(self.hub.trace.rows)

    def crashes(self):
        return []

    async def close(self):
        await self.hub.shutdown()

    async def wait_ready(self, timeout=10.0):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                await self.get("/debug/health")
                return True
            except Exception:
                await asyncio.sleep(0.1)
        raise NodeError(f"{self.name}: hub never became reachable at {self.url}")


class EmulatorNode(HttpMixin, Node):
    """A real emulator running the debug APK, driven through adb and the DebugReceiver."""

    kind = "emulator"

    def __init__(self, name, emulator, token=DEFAULT_TOKEN, apk=None, out_dir=None,
                 host_port=None, device_port=DEVICE_HUB_PORT, package=emu.PACKAGE):
        super().__init__(name, token)
        self.emulator = emulator
        self.apk = Path(apk) if apk else emu.APK_PATH
        self.out_dir = Path(out_dir) if out_dir else (emu.ROOT / "harness/out/logcat")
        self.host_port = host_port or ports_for(emulator.index)["host"]
        self.device_port = device_port
        self.package = package
        self.receiver = emu.DebugReceiver(emulator.adb, files_dir=emu.EXTERNAL_FILES, package=package)
        self.logcat = None
        self._forwarded = False

    @property
    def url(self):
        return f"http://127.0.0.1:{self.host_port}"

    @property
    def adb(self):
        return self.emulator.adb

    async def prepare(self):
        """Install the APK, forward the hub port, start collecting logcat."""
        self.out_dir.mkdir(parents=True, exist_ok=True)
        await self.emulator.start()
        if not self._forwarded:
            res = await self.adb.forward(self.host_port, self.device_port)
            if not res.ok:
                raise NodeError(f"{self.name}: adb forward failed: {res.out}{res.err}")
            self._forwarded = True
        await self.adb.install(self.apk)
        # Android 14 refuses to start the foreground service from a broadcast unless the app is
        # whitelisted from battery restrictions and holds its runtime permissions.
        await self.adb.shell("pm", "clear", self.package)   # clean state even on a reused AVD
        await self.adb.shell("cmd", "deviceidle", "whitelist", f"+{self.package}")
        for perm in ("BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "ACCESS_FINE_LOCATION",
                     "ACCESS_COARSE_LOCATION", "POST_NOTIFICATIONS"):
            await self.adb.shell("pm", "grant", self.package, f"android.permission.{perm}")
        self.logcat = emu.LogcatCollector(self.adb, self.out_dir / f"{self.name}-logcat.txt")
        await self.logcat.start()
        return self

    async def configure(self, cfg):
        self.cfg = dict(cfg)
        reply = await self.receiver.send("configure", cfg)
        return reply

    async def start(self):
        return await self.receiver.send("start")

    async def stop(self):
        return await self.receiver.send("stop")

    async def reset(self):
        return await self.receiver.send("reset")

    async def dump(self):
        """The DebugDump state document itself (the broadcast reply wraps it in `state`)."""
        reply = await self.receiver.send("dump")
        if not reply.get("ok", True):
            raise NodeError(f"{self.name}: dump failed: {reply.get('error')}")
        state = reply.get("state")
        return state if isinstance(state, dict) else reply

    async def ui_event(self, name, **kv):
        return await self.receiver.send("ui_event", {"name": name, **kv})

    async def request(self, method, path, body=None, base=None, token=None, timeout=15.0):
        return await self._http(base or self.url, method, path, body,
                                token=self.token if token is None else token, timeout=timeout)

    async def wait_ready(self, timeout=60.0):
        """Wait for the hub HTTP server to answer /debug/health (debug builds only)."""
        deadline = time.monotonic() + timeout
        last = None
        while time.monotonic() < deadline:
            try:
                await self.get("/debug/health")
                return True
            except Exception as e:   # server not up yet
                last = e
                await asyncio.sleep(0.5)
        raise NodeError(f"{self.name}: hub never answered /debug/health ({last}){await self._diagnose()}")

    async def wait_started(self, timeout=60.0):
        """Wait until a remote-only node answers the DebugReceiver (it serves no HTTP at all)."""
        deadline = time.monotonic() + timeout
        last = None
        while time.monotonic() < deadline:
            try:
                dump = await self.dump()
                if dump.get("node") and (dump.get("remote") or {}).get("connection") is not None:
                    return True
            except Exception as e:   # noqa: BLE001 - app still starting
                last = e
            await asyncio.sleep(0.5)
        raise NodeError(f"{self.name}: debug receiver never answered dump ({last})")

    async def _diagnose(self):
        """What the device says when the hub port does not answer: service state + app warnings."""
        out = []
        try:
            svc = await self.adb.shell("dumpsys", "activity", "services", self.package, timeout=20)
            for line in svc.out.splitlines():
                if any(k in line for k in ("ServiceRecord", "app=", "startRequested", "isForeground")):
                    out.append(line.strip())
        except Exception as e:      # noqa: BLE001 - diagnostics must never mask the real error
            out.append(f"dumpsys failed: {e!r}")
        try:
            if self.logcat:
                lines = [l for l in self.logcat.lines()
                         if "DimplexHub" in l or "DimplexRemote" in l or "AndroidRuntime" in l]
                out.extend(lines[-15:])
        except Exception:
            pass
        return ("\n  " + "\n  ".join(out)) if out else ""

    def ui(self):
        """uiautomator/adb UI driver for this emulator."""
        return emu.UiAutomator(self.adb)

    def traces(self):
        return self.logcat.traces() if self.logcat else []

    def crashes(self):
        return self.logcat.crashes() if self.logcat else []

    async def close(self):
        if self.logcat:
            await self.logcat.stop()
            self.logcat = None

    def __repr__(self):
        return f"EmulatorNode({self.name}, {self.emulator.serial})"
