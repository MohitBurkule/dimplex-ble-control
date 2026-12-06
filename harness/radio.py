#!/usr/bin/env python3
"""Host-side Bluetooth radio for the harness.

Every simulated Dimplex heater lives here as a `HeaterDevice` (physics state machine plus
`GattPeripheral`). Hubs running in Android emulators reach them over TCP with newline-delimited JSON
(the debug-only TcpRadio seams) and a test driver reaches the radio's own state over an HTTP control
API.

    heater <---- GATT bytes ----> GattPeripheral <---- JSON :9100 ----> TcpRadio (emulator)
                                            ^
                                            +--------- HTTP :9101 -----> driver / report

Protocol (contract section 1), one TCP connection per hub node:

    -> {"id":1,"op":"hello","hub":"node1"}
    <- {"id":1,"ok":true}
    -> {"id":2,"op":"scan_start","addrs":["AA:BB:CC:DD:EE:01"]}
    <- {"ev":"adv","addr":"AA:BB:CC:DD:EE:01","rssi":-55,"ts":1700000000123}

Control API (contract section 2) is documented per route in `_routes()`.
"""
import argparse
import asyncio
import contextlib
import json
import random
import socket
import time
import uuid as uuidlib
from pathlib import Path

from aiohttp import web

try:  # package import (`python -m harness.radio`, pytest)
    from harness.model import MODE_IDS, GattError, GattPeripheral, Heater, mode_name
except ImportError:  # direct script run (`python harness/radio.py`)
    from model import MODE_IDS, GattError, GattPeripheral, Heater, mode_name

DEFAULT_TCP_PORT = 9100
DEFAULT_HTTP_PORT = 9101
DEFAULT_RSSI = -60          # a pair nobody configured still looks "in range"
TICK_SECONDS = 1.0
ADV_SECONDS = 1.0

FAULT_KINDS = (
    "drop_after_write",     # the write lands, then the link drops (prob per write)
    "disconnect_now",       # drop the link immediately
    "fail_connect",         # the next `count` connects fail with `code` (default gatt_133)
    "hang_connect",         # connects hang for `ms`, then time out
    "latency",              # every op costs `ms` extra
    "busy",                 # the next `count` connects answer "busy"
    "no_adv",               # the heater stops advertising (invisible to scans)
)


def now_ms():
    return int(time.time() * 1000)


class HeaterDevice:
    """One heater: physics + GATT layer + the layout knobs the driver can tweak."""

    def __init__(self, addr, label, model="PLX200E;C;", pin="000000", room=18.0, ambient=10.0,
                 watts=2000, seed=None):
        self.addr = addr
        self.label = label
        self.pin = str(pin)
        self.heater = Heater(model=model, watts=watts, room=room, ambient=ambient, seed=seed)
        self.peripheral = GattPeripheral(self.heater, addr=addr, pin=self.pin)
        self.time_scale = 1.0

    def tick(self, dt_s):
        self.heater.tick(dt_s, self.time_scale)

    def snapshot(self):
        h = self.heater
        return {
            "addr": self.addr,
            "label": self.label,
            "model": h.model,
            "pin": self.pin,
            "mode": mode_name(h.read(0x1001)[0]),
            "mode_id": h.read(0x1001)[0],
            "target": h.target(),
            "room": round(h.room, 2),
            "ambient": h.ambient,
            "heating": h.heating(),
            "connected_hub": self.peripheral.connection,
            "advertising": self.peripheral.advertising,
            "mtu": self.peripheral.mtu,
            "time_scale": self.time_scale,
            "setpoint": h.setpoint,
        }


class Fault:
    def __init__(self, kind, addr=None, hub=None, count=None, ms=None, prob=1.0, code="gatt_133"):
        self.id = uuidlib.uuid4().hex[:8]
        self.kind = kind
        self.addr = addr
        self.hub = hub
        self.count = count
        self.ms = ms
        self.prob = prob
        self.code = code

    def matches(self, kind, addr=None, hub=None):
        return (self.kind == kind
                and (self.addr is None or self.addr == addr)
                and (self.hub is None or self.hub == hub))

    def take(self):
        """Consume one use; return True if the fault still applies."""
        if self.count is None:
            return True
        self.count -= 1
        return self.count > 0

    def as_dict(self):
        return {"id": self.id, "kind": self.kind, "addr": self.addr, "hub": self.hub,
                "count": self.count, "ms": self.ms, "prob": self.prob, "code": self.code}


class Session:
    """One hub's TCP connection to the radio."""

    def __init__(self, radio, writer):
        self.radio = radio
        self.writer = writer
        self.hub = None
        self.scan_addrs = set()
        self.adv_task = None
        self.connected = set()   # addrs this hub believes it holds a link to
        self.closed = False

    async def send(self, obj):
        if self.closed:
            return
        try:
            self.writer.write((json.dumps(obj) + "\n").encode())
            await self.writer.drain()
        except (ConnectionError, RuntimeError):
            self.closed = True

    async def event(self, ev, **kv):
        await self.send({"ev": ev, **kv})


class Radio:
    """The whole simulated Bluetooth world: heaters, hubs, RSSI matrix, faults, op log."""

    def __init__(self, heaters=None, tcp_port=DEFAULT_TCP_PORT, http_port=DEFAULT_HTTP_PORT,
                 host="127.0.0.1", seed=0, quirks=True):
        self.tcp_port = tcp_port
        self.http_port = http_port
        self.host = host
        self.rng = random.Random(seed)
        self.quirks = quirks
        self.heaters = {}           # addr -> HeaterDevice
        self.sessions = []          # Session
        self.rssi = {}              # hub -> {addr: dbm or None}
        self.faults = []
        self.ops = []
        self.violations = []
        self.hubs_seen = {}         # hub -> {"first_seen": ts, "conns": n}
        self._tasks = []
        self._runner = None
        self._server = None
        for spec in heaters or []:
            self.add_heater(**spec)

    # ------------------------------------------------------------------ fleet
    def add_heater(self, addr, label, model="PLX200E;C;", pin="000000", room=18.0, ambient=10.0,
                   watts=2000):
        dev = HeaterDevice(addr, label, model=model, pin=pin, room=room, ambient=ambient,
                           watts=watts, seed=self.rng.randrange(1 << 30))
        dev.peripheral.quirks = self.quirks
        self.heaters[addr] = dev
        return dev

    def replace_fleet(self, specs):
        for dev in self.heaters.values():
            if dev.peripheral.connection:
                dev.peripheral.disconnect()
        self.heaters = {}
        for spec in specs:
            self.add_heater(**spec)

    def heater(self, addr):
        return self.heaters.get(addr)

    def labels(self):
        return {dev.label: addr for addr, dev in self.heaters.items()}

    # ------------------------------------------------------------------ rssi
    def dbm(self, hub, addr):
        return self.rssi.get(hub, {}).get(addr, DEFAULT_RSSI)

    def in_range(self, hub, addr):
        if addr not in self.heaters:
            return False
        return self.dbm(hub, addr) is not None

    def set_rssi(self, hub, addr, dbm):
        self.rssi.setdefault(hub, {})[addr] = dbm
        if dbm is None:
            dev = self.heaters.get(addr)
            # A link cannot survive the heater leaving radio range.
            if dev and dev.peripheral.connection == hub:
                self._drop_link(addr, "out_of_range")

    # ------------------------------------------------------------------ faults
    def add_fault(self, kind, addr=None, hub=None, count=None, ms=None, prob=1.0, code="gatt_133"):
        if kind not in FAULT_KINDS:
            raise ValueError(f"unknown fault kind {kind!r}; one of {', '.join(FAULT_KINDS)}")
        f = Fault(kind, addr=addr, hub=hub, count=count, ms=ms, prob=prob, code=code)
        self.faults.append(f)
        if kind == "disconnect_now":
            targets = [a for a in self.heaters if addr is None or a == addr]
            for a in targets:
                self._drop_link(a, "fault")
            self.faults.remove(f)
        return f

    def _faults_for(self, kind, addr=None, hub=None):
        return [f for f in self.faults if f.matches(kind, addr, hub)]

    def _consume(self, fault):
        if not fault.take():
            with contextlib.suppress(ValueError):
                self.faults.remove(fault)

    def _latency_for(self, addr, hub):
        total = 0
        for f in self._faults_for("latency", addr, hub):
            total += int(f.ms or 0)
        return total

    # ------------------------------------------------------------------ links
    def _drop_link(self, addr, reason):
        dev = self.heaters.get(addr)
        if not dev:
            return
        hub = dev.peripheral.connection
        if not hub:
            return
        dev.peripheral.disconnect()
        for s in list(self.sessions):
            s.connected.discard(addr)
            if s.hub == hub:
                asyncio.ensure_future(s.event("disconnected", addr=addr, reason=reason))

    def _violation(self, kind, detail, **kv):
        self.violations.append({"ts": now_ms(), "kind": kind, "detail": detail, **kv})
        # Keep the log bounded on long soaks.
        if len(self.violations) > 500:
            del self.violations[:100]

    def check_invariants(self):
        """Radio-level checks that a real BLE world always satisfies. Anything here is a bug."""
        owners = {}
        for s in self.sessions:
            for addr in s.connected:
                owners.setdefault(addr, set()).add(s.hub)
        for addr, hubs in owners.items():
            if len(hubs) > 1:
                self._violation("two_connections", f"{addr} claimed by hubs {sorted(hubs)}",
                                addr=addr, hubs=sorted(hubs))
            dev = self.heaters.get(addr)
            if dev and dev.peripheral.connection not in hubs:
                self._violation("phantom_link", f"{addr} claimed by {sorted(hubs)} but owned by "
                                                f"{dev.peripheral.connection}", addr=addr,
                                hubs=sorted(hubs))
        for dev in self.heaters.values():
            if dev.peripheral.connection and dev.peripheral.connection not in {
                    s.hub for s in self.sessions}:
                self._violation("orphan_link", f"{dev.addr} held by vanished hub "
                                               f"{dev.peripheral.connection}", addr=dev.addr)

    # ------------------------------------------------------------------ op log
    def log_op(self, hub, addr, op, result, ms, uuid=None, value=None, detail=None):
        entry = {"ts": now_ms(), "hub": hub, "addr": addr, "op": op,
                 "uuid": uuid, "value": value, "result": result, "ms": ms}
        if detail:
            entry["detail"] = detail
        self.ops.append(entry)
        if len(self.ops) > 20000:
            del self.ops[:5000]
        return entry

    def ops_since(self, ts):
        if ts is None:
            return list(self.ops)
        return [o for o in self.ops if o["ts"] > ts]

    def state(self):
        return {
            "t": now_ms(),
            "heaters": [dev.snapshot() for dev in self.heaters.values()],
            "hubs": {h: {"connected": sorted(a for a in self.heaters if self.heaters[a].peripheral.connection == h),
                         "rssi": {a: self.dbm(h, a) for a in self.heaters}}
                     for h in sorted({s.hub for s in self.sessions if s.hub})},
            "rssi": {h: {a: v for a, v in m.items()} for h, m in self.rssi.items()},
            "faults": [f.as_dict() for f in self.faults],
            "violations": list(self.violations),
        }

    # ------------------------------------------------------------------ ops
    async def handle_op(self, session, req):
        """Run one request; returns the reply dict. Never raises."""
        op = req.get("op")
        addr = req.get("addr")
        rid = req.get("id")
        started = time.perf_counter()
        hub = session.hub or "unknown"
        result = "ok"
        detail = None
        value = req.get("value")
        try:
            extra = await self._dispatch(session, req)
        except GattError as e:
            result, detail = e.code, e.detail
            extra = None
        except KeyError as e:
            result, detail = "bad_request", f"missing field {e}"
            extra = None
        except ValueError as e:
            result, detail = "bad_request", str(e)
            extra = None
        ms = round((time.perf_counter() - started) * 1000, 2)
        if op not in ("scan_start", "scan_stop", "hello"):
            self.log_op(hub, addr, op, result, ms, uuid=req.get("uuid"), value=value, detail=detail)
        if extra is None:
            return {"id": rid, "ok": False, "err": result, "detail": detail or ""}
        reply = {"id": rid, "ok": True}
        reply.update(extra)
        return reply

    async def _dispatch(self, session, req):
        op = req["op"]
        hub = session.hub or "unknown"
        addr = req.get("addr")
        if op == "hello":
            return await self._op_hello(session, req)
        if hub == "unknown":
            raise GattError("bad_request", "hello first")
        delay = self._latency_for(addr, hub)
        if delay:
            await asyncio.sleep(delay / 1000.0)
        handler = getattr(self, f"_op_{op}", None)
        if handler is None:
            raise GattError("bad_request", f"unknown op {op}")
        return await handler(session, req)

    async def _op_hello(self, session, req):
        hub = req.get("hub")
        if not hub:
            raise GattError("bad_request", "hub required")
        session.hub = hub
        self.hubs_seen.setdefault(hub, {"first_seen": now_ms(), "conns": 0})["conns"] += 1
        return {"hub": hub}

    def _device(self, addr):
        dev = self.heaters.get(addr)
        if not dev:
            raise GattError("not_found", f"unknown heater {addr}")
        return dev

    def _connect_fault(self, hub, addr):
        """Apply connect-time faults. Returns a delay in seconds to sleep first."""
        for f in self._faults_for("hang_connect", addr, hub):
            return (f.ms or 1000) / 1000.0
        return 0.0

    async def _op_connect(self, session, req):
        hub = session.hub
        addr = req.get("addr")
        dev = self._device(addr)
        hang = self._connect_fault(hub, addr)
        if hang:
            await asyncio.sleep(hang)
            raise GattError("timeout", f"connect to {addr} timed out")
        for f in self._faults_for("busy", addr, hub):
            self._consume(f)
            raise GattError("busy", f"{addr} busy")
        for f in self._faults_for("fail_connect", addr, hub):
            self._consume(f)
            raise GattError(f.code or "gatt_133", f"injected connect failure on {addr}")
        if not self.in_range(hub, addr):
            raise GattError("out_of_range", f"{addr} not visible from {hub}")
        dev.peripheral.connect(hub)
        session.connected.add(addr)
        self.check_invariants()
        return {"mtu": dev.peripheral.mtu}

    async def _op_disconnect(self, session, req):
        dev = self._device(req.get("addr"))
        if dev.peripheral.connection == session.hub:
            dev.peripheral.disconnect()
        session.connected.discard(dev.addr)
        return {}

    async def _op_request_mtu(self, session, req):
        dev = self._device(req.get("addr"))
        mtu = dev.peripheral.request_mtu(session.hub, req.get("mtu"))
        return {"mtu": mtu}

    async def _op_read(self, session, req):
        dev = self._device(req.get("addr"))
        value = dev.peripheral.read(session.hub, req["uuid"], int(req.get("offset") or 0))
        return {"value": value.hex()}

    async def _op_write(self, session, req):
        dev = self._device(req.get("addr"))
        raw = req.get("value") or ""
        data = bytes.fromhex(raw)
        dev.peripheral.write(session.hub, req["uuid"], data)
        self._maybe_drop_after_write(dev, session)
        return {}

    def _maybe_drop_after_write(self, dev, session):
        for f in self._faults_for("drop_after_write", dev.addr, session.hub):
            if self.rng.random() <= (f.prob if f.prob is not None else 1.0):
                self._consume(f)
                self._drop_link(dev.addr, "link_loss")
                return

    async def _op_rssi(self, session, req):
        addr = req.get("addr")
        if not self.in_range(session.hub, addr):
            raise GattError("out_of_range", f"{addr} not visible from {session.hub}")
        return {"rssi": self.dbm(session.hub, addr)}

    async def _op_bond(self, session, req):
        dev = self._device(req.get("addr"))
        hub = session.hub
        if not self.in_range(hub, dev.addr):
            raise GattError("out_of_range", f"{dev.addr} not visible from {hub}")
        if dev.peripheral.connection not in (None, hub):
            raise GattError("busy", f"{dev.addr} busy")
        pin = str(req.get("pin", ""))
        if pin != dev.pin:
            # The unit shows the passkey on its display; a wrong entry just fails (and the
            # violation the radio must never report is one where it is *accepted*).
            raise GattError("bad_pin", f"wrong pin for {dev.addr}")
        dev.peripheral.bond(hub, pin)
        if pin != dev.pin:  # belt and braces: any future path that accepts a wrong pin is a bug
            self._violation("bond_wrong_pin_accepted", f"{dev.addr} accepted pin {pin}", addr=dev.addr)
        return {}

    async def _op_scan_start(self, session, req):
        session.scan_addrs = set(req.get("addrs") or [])
        if session.adv_task is None or session.adv_task.done():
            session.adv_task = asyncio.ensure_future(self._adv_loop(session))
        return {}

    async def _op_scan_stop(self, session, req):
        session.scan_addrs = set()
        return {}

    async def _adv_loop(self, session):
        """Every second, one advertisement per visible, advertising heater (contract section 1)."""
        while not session.closed:
            for addr in list(session.scan_addrs):
                dev = self.heaters.get(addr)
                if not dev or not dev.peripheral.advertising:
                    continue
                if self._faults_for("no_adv", addr, session.hub):
                    continue
                if not self.in_range(session.hub, addr):
                    continue
                await session.event("adv", addr=addr, rssi=self.dbm(session.hub, addr), ts=now_ms())
            try:
                await asyncio.sleep(ADV_SECONDS)
            except asyncio.CancelledError:
                return

    # ------------------------------------------------------------------ TCP server
    async def _client_connected(self, reader, writer):
        session = Session(self, writer)
        self.sessions.append(session)
        try:
            while not session.closed:
                line = await reader.readline()
                if not line:
                    break
                line = line.strip()
                if not line:
                    continue
                try:
                    req = json.loads(line)
                except json.JSONDecodeError as e:
                    await session.send({"id": None, "ok": False, "err": "bad_request", "detail": str(e)})
                    continue
                reply = await self.handle_op(session, req)
                await session.send(reply)
        except (ConnectionResetError, BrokenPipeError, asyncio.IncompleteReadError):
            pass
        finally:
            await self._end_session(session, writer)

    async def _end_session(self, session, writer=None):
        session.closed = True
        if session.adv_task:
            session.adv_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await session.adv_task
        for addr in list(session.connected):
            dev = self.heaters.get(addr)
            if dev and dev.peripheral.connection == session.hub:
                dev.peripheral.disconnect()
        session.connected.clear()
        if session in self.sessions:
            self.sessions.remove(session)
        w = writer or session.writer
        with contextlib.suppress(Exception):
            w.close()
        self.check_invariants()

    # ------------------------------------------------------------------ physics loop
    async def _tick_loop(self):
        last = time.time()
        while True:
            await asyncio.sleep(TICK_SECONDS)
            now = time.time()
            dt = now - last
            last = now
            for dev in self.heaters.values():
                dev.tick(dt)

    # ------------------------------------------------------------------ control API
    def _http_app(self):
        app = web.Application()
        app.router.add_get("/state", self._h_state)
        app.router.add_post("/rssi", self._h_rssi)
        app.router.add_post("/heaters", self._h_heaters)
        app.router.add_post("/fault", self._h_fault)
        app.router.add_delete("/faults", self._h_clear_faults)
        app.router.add_delete("/fault/{fid}", self._h_clear_fault)
        app.router.add_get("/ops", self._h_ops)
        app.router.add_post("/heater/{addr}", self._h_heater)
        app.router.add_get("/health", self._h_health)
        return app

    @staticmethod
    async def _json(request):
        try:
            return await request.json()
        except json.JSONDecodeError:
            return {}

    async def _h_health(self, request):
        return web.json_response({"ok": True, "heaters": len(self.heaters), "t": now_ms()})

    async def _h_state(self, request):
        return web.json_response(self.state())

    async def _h_ops(self, request):
        since = request.query.get("since")
        return web.json_response({"ops": self.ops_since(int(since) if since else None)})

    async def _h_rssi(self, request):
        body = await self._json(request)
        hub, addr = body.get("hub"), body.get("addr")
        if not hub or not addr:
            raise web.HTTPBadRequest(text="hub and addr required")
        self.set_rssi(hub, addr, body.get("dbm"))
        return web.json_response({"ok": True, "hub": hub, "addr": addr, "dbm": body.get("dbm")})

    async def _h_heaters(self, request):
        specs = await request.json()
        if not isinstance(specs, list):
            raise web.HTTPBadRequest(text="expected a list")
        self.replace_fleet(specs)
        return web.json_response({"ok": True, "heaters": len(self.heaters)})

    async def _h_heater(self, request):
        addr = request.match_info["addr"]
        dev = self.heaters.get(addr)
        if not dev:
            raise web.HTTPNotFound(text=f"unknown heater {addr}")
        body = await self._json(request)
        h = dev.heater
        if "room" in body:
            h.room = float(body["room"])
        if "ambient" in body:
            h.ambient = float(body["ambient"])
        if "time_scale" in body:
            dev.time_scale = float(body["time_scale"])
        if "mode" in body:
            mode = body["mode"]
            mode = MODE_IDS.get(str(mode).lower(), mode)
            h.write(0x1001, [int(mode), 0, 0, 0, 0, 0])
        if "target" in body and body["target"] is not None:
            h.setpoint = int(body["target"])
            h.write(0x1023, [int(body["target"]), 0])
        return web.json_response({"ok": True, "heater": dev.snapshot()})

    async def _h_fault(self, request):
        body = await self._json(request)
        kind = body.get("kind")
        try:
            f = self.add_fault(kind, addr=body.get("addr"), hub=body.get("hub"),
                               count=body.get("count"), ms=body.get("ms"),
                               prob=float(body.get("prob", 1.0)), code=body.get("code", "gatt_133"))
        except ValueError as e:
            raise web.HTTPBadRequest(text=str(e))
        return web.json_response({"ok": True, "fault": f.as_dict()})

    async def _h_clear_fault(self, request):
        fid = request.match_info["fid"]
        before = len(self.faults)
        self.faults = [f for f in self.faults if f.id != fid]
        return web.json_response({"ok": True, "removed": before - len(self.faults)})

    async def _h_clear_faults(self, request):
        self.faults = []
        return web.json_response({"ok": True})

    # ------------------------------------------------------------------ lifecycle
    async def start(self):
        self._server = await asyncio.start_server(self._client_connected, self.host, self.tcp_port)
        self.tcp_port = self._server.sockets[0].getsockname()[1]
        self._runner = web.AppRunner(self._http_app(), access_log=None)
        await self._runner.setup()
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((self.host, self.http_port))
        sock.listen(128)
        self.http_port = sock.getsockname()[1]
        await web.SockSite(self._runner, sock).start()
        self._tasks.append(asyncio.ensure_future(self._tick_loop()))
        return self

    async def stop(self):
        for t in self._tasks:
            t.cancel()
        for t in self._tasks:
            with contextlib.suppress(asyncio.CancelledError):
                await t
        self._tasks.clear()
        for s in list(self.sessions):
            await self._end_session(s)
        if self._server:
            self._server.close()
            with contextlib.suppress(Exception):
                await self._server.wait_closed()
            self._server = None
        if self._runner:
            await self._runner.cleanup()
            self._runner = None

    @property
    def tcp_url(self):
        return f"tcp://{self.host}:{self.tcp_port}"

    @property
    def http_url(self):
        return f"http://{self.host}:{self.http_port}"


DEFAULT_FLEET = [
    {"addr": "AA:BB:CC:DD:EE:01", "label": "Living room", "room": 18.0},
    {"addr": "AA:BB:CC:DD:EE:02", "label": "Store room", "room": 16.0},
    {"addr": "AA:BB:CC:DD:EE:03", "label": "Bedroom", "room": 17.0},
    {"addr": "AA:BB:CC:DD:EE:04", "label": "Hallway", "room": 15.0},
]


def load_fleet(path=None):
    """Fleet specs from a JSON file, else the embedded four-heater fleet."""
    if path:
        return json.loads(Path(path).read_text())
    return [dict(spec) for spec in DEFAULT_FLEET]


async def main(argv=None):
    ap = argparse.ArgumentParser(description="Simulated BLE radio for the Dimplex harness")
    ap.add_argument("--tcp-port", type=int, default=DEFAULT_TCP_PORT)
    ap.add_argument("--http-port", type=int, default=DEFAULT_HTTP_PORT)
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--heaters", help="JSON file with heater specs")
    ap.add_argument("--no-quirks", action="store_true")
    a = ap.parse_args(argv)
    radio = Radio(load_fleet(a.heaters), tcp_port=a.tcp_port, http_port=a.http_port,
                  host=a.host, quirks=not a.no_quirks)
    await radio.start()
    print(f"radio: tcp {radio.tcp_url}  http {radio.http_url}  heaters "
          f"{', '.join(d.label for d in radio.heaters.values())}", flush=True)
    try:
        while True:
            await asyncio.sleep(3600)
    except (KeyboardInterrupt, asyncio.CancelledError):
        pass
    finally:
        await radio.stop()


if __name__ == "__main__":
    with contextlib.suppress(KeyboardInterrupt):
        asyncio.run(main())
