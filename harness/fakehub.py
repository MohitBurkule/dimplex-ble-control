"""A Python stand-in for the Android app: enough hub behaviour to develop and test the driver.

`FakeHub` is not a mock of individual calls — it is a small implementation of the same contracts
the app serves, so scenarios and the report can be written and exercised before the debug APK is
ready:

* talks the section-1 GATT radio protocol (TCP JSON) for its own polling and commands,
* serves the real hub HTTP API (/api/status, /api/history, /api/hubs, /api/hub, /api/commands,
  /api/heater/<label>/<what>, /debug/health) with the app's token auth,
* decides ownership from advertisement RSSI (own scans + peer /api/hub), forwards commands to the
  owner and mirrors its stages,
* can act as a remote client (poll a hub's /api/status, cache readings, reconnect, backfill),
* emits DIMTRACE-shaped spans into a shared sink, so report.py sees a realistic timeline.

It is deliberately dense; the real app remains the source of truth for behaviour.
"""
import asyncio
import contextlib
import json
import random
import socket
import time
import uuid as uuidlib

from aiohttp import web

from harness.model import MODE_IDS, GattError, cu, mode_name

COMMAND_STAGES = ("received", "queued", "connecting", "writing", "verifying", "done")
CMD_MIN, CMD_MAX = 7, 30


def now_ms():
    return int(time.time() * 1000)


class TraceSink:
    """Collects contract-section-6 trace records for one node."""

    def __init__(self, node):
        self.node = node
        self.rows = []
        self._id = 0
        self._stack = []

    def _next(self):
        self._id += 1
        return self._id

    def _emit(self, kind, name, span_id=None, parent=None, **kv):
        self.rows.append({
            "t": now_ms(),
            "n": time.monotonic_ns(),
            "node": self.node,
            "th": "fakehub",
            "k": kind,
            "name": name,
            "id": span_id,
            "p": parent,
            "kv": kv,
        })
        if len(self.rows) > 50000:
            del self.rows[:10000]

    def event(self, name, **kv):
        self._emit("ev", name, span_id=self._next(), parent=self._stack[-1] if self._stack else None,
                   **kv)

    def state(self, name, value):
        self._emit("st", name, value=value)

    @contextlib.contextmanager
    def span(self, name, **kv):
        sid = self._next()
        parent = self._stack[-1] if self._stack else None
        self._stack.append(sid)
        self._emit("b", name, span_id=sid, parent=parent, **kv)
        started = time.monotonic()
        try:
            yield sid
            self._emit("e", name, span_id=sid, parent=parent,
                       ms=round((time.monotonic() - started) * 1000, 2), **kv)
        except Exception as e:
            self._emit("e", name, span_id=sid, parent=parent, err=repr(e),
                       ms=round((time.monotonic() - started) * 1000, 2), **kv)
            raise
        finally:
            self._stack.pop()


class RadioClient:
    """Section-1 client: one TCP connection to the radio, request/reply plus events."""

    def __init__(self, host, port, hub_name, on_adv=None, on_disconnect=None):
        self.host, self.port, self.hub_name = host, port, hub_name
        self.on_adv = on_adv
        self.on_disconnect = on_disconnect
        self.reader = None
        self.writer = None
        self._id = 0
        self._events = asyncio.Queue()
        self._reader_task = None
        self.adv = {}            # addr -> (rssi, ts)

    async def connect(self, timeout=10.0):
        self.reader, self.writer = await asyncio.wait_for(
            asyncio.open_connection(self.host, self.port), timeout)
        self._reader_task = asyncio.ensure_future(self._read_loop())
        reply = await self.rpc("hello", timeout=timeout, hub=self.hub_name)
        if not reply.get("ok"):
            raise ConnectionError(f"radio rejected hello: {reply}")
        return self

    async def _read_loop(self):
        while True:
            line = await self.reader.readline()
            if not line:
                return
            try:
                msg = json.loads(line)
            except json.JSONDecodeError:
                continue
            if "ev" not in msg:
                await self._events.put(msg)
                continue
            if msg["ev"] == "adv":
                self.adv[msg["addr"]] = (msg["rssi"], msg["ts"])
                if self.on_adv:
                    self.on_adv(msg["addr"], msg["rssi"])
            elif msg["ev"] == "disconnected" and self.on_disconnect:
                self.on_disconnect(msg["addr"], msg.get("reason"))

    async def rpc(self, op, timeout=10.0, **kv):
        if not self.writer:
            raise ConnectionError("radio client not connected")
        self._id += 1
        rid = self._id
        self.writer.write((json.dumps({"id": rid, "op": op, **kv}) + "\n").encode())
        await self.writer.drain()
        while True:
            msg = await asyncio.wait_for(self._events.get(), timeout)
            if msg.get("id") == rid:
                return msg
            # a late reply to a timed-out request: ignore

    async def scan(self, addrs):
        return await self.rpc("scan_start", addrs=list(addrs))

    async def close(self):
        if self._reader_task:
            self._reader_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._reader_task
        if self.writer:
            self.writer.close()
            with contextlib.suppress(Exception):
                await self.writer.wait_closed()
        self.writer = self.reader = None

    @property
    def connected(self):
        return self.writer is not None and not self.writer.is_closing()


class Link:
    """A GATT session with one heater, with a trace span per read/write."""

    def __init__(self, hub, addr, label):
        self.hub = hub
        self.addr = addr
        self.label = label
        self.rpc = None

    async def open(self, mtu=247):
        self.rpc = self.hub.radio_rpc
        with self.hub.trace.span("ble_connect", heater=self.label, addr=self.addr):
            reply = await self.rpc("connect", addr=self.addr)
            if not reply["ok"]:
                raise GattError(reply.get("err", "gatt_133"), reply.get("detail", ""))
            reply = await self.rpc("request_mtu", addr=self.addr, mtu=mtu)
            if not reply["ok"]:
                raise GattError(reply.get("err", "gatt_133"), reply.get("detail", ""))
        return self

    async def read(self, cid):
        with self.hub.trace.span("gatt_read", heater=self.label, uuid=cu(cid)):
            reply = await self.rpc("read", addr=self.addr, uuid=cu(cid))
        if not reply["ok"]:
            raise GattError(reply.get("err", "gatt_133"), reply.get("detail", ""))
        return bytes.fromhex(reply["value"])

    async def write(self, cid, data):
        with self.hub.trace.span("gatt_write", heater=self.label, uuid=cu(cid), hex=bytes(data).hex()):
            reply = await self.rpc("write", addr=self.addr, uuid=cu(cid), value=bytes(data).hex())
        if not reply["ok"]:
            raise GattError(reply.get("err", "gatt_133"), reply.get("detail", ""))
        return True

    async def rssi(self):
        reply = await self.rpc("rssi", addr=self.addr)
        return reply.get("rssi") if reply["ok"] else None

    async def close(self):
        with contextlib.suppress(Exception):
            await self.rpc("disconnect", addr=self.addr)


class FakeHub:
    def __init__(self, name, radio_host, radio_port, token="test-token", poll_seconds=5.0,
                 seed=0, host="127.0.0.1", port=0):
        self.name = name
        self.hub_id = f"hub-{name}"
        self.radio_host, self.radio_port = radio_host, radio_port
        self.token = token
        self.poll_seconds = poll_seconds
        self.rng = random.Random(seed)
        self.host, self.port = host, port
        self.trace = TraceSink(name)
        self.heaters = []           # [{"label","address","pin"}]
        self.peers = []             # [url]
        self.remote_cfg = {"enabled": False, "url": None, "token": token}
        self.trace_enabled = True
        self.hub_enabled = True
        self.scan_enabled = True
        self.readings = {}          # label -> [row]
        self.health = {}            # label -> counters
        self.commands = {}          # id -> command
        self.command_order = []
        self.peer_cache = {}        # url -> {"hub": dto, "ok": bool, "ts": ms}
        self.remote = {"connected": False, "last_ok_ts": None, "unreachable_since": None,
                       "reconnects": 0, "fail_count": 0, "last_error": None, "status": None,
                       "cache": {}, "backfill": None, "backfill_rows": 0}
        self.owner_cache = {}
        self.tailscale = {"up": True, "last_down_ts": None, "down_count": 0}
        self.logs = []
        self.started_at = now_ms()
        self.rc = None
        self._tasks = []
        self._runner = None
        self._stopped = asyncio.Event()
        self._lock = asyncio.Lock()   # one BLE operation at a time, like BleLock
        self._started = False

    # ------------------------------------------------------------------ plumbing
    def log(self, level, category, msg, heater=None):
        self.logs.append({"ts": now_ms(), "level": level, "category": category, "msg": msg,
                          "heater": heater})
        if len(self.logs) > 5000:
            del self.logs[:1000]

    async def radio_rpc(self, op, timeout=10.0, **kv):
        if self.rc is None or not self.rc.connected:
            await self._ensure_radio()
        try:
            return await self.rc.rpc(op, timeout=timeout, **kv)
        except (ConnectionError, asyncio.TimeoutError, asyncio.IncompleteReadError,
                BrokenPipeError):
            await self._ensure_radio(force=True)
            return await self.rc.rpc(op, timeout=timeout, **kv)

    async def _ensure_radio(self, force=False):
        if force and self.rc:
            with contextlib.suppress(Exception):
                await self.rc.close()
            self.rc = None
        if self.rc and self.rc.connected:
            return self.rc
        self.rc = RadioClient(self.radio_host, self.radio_port, self.name,
                              on_adv=self._on_adv, on_disconnect=self._on_disconnect)
        await self.rc.connect()
        self.trace.event("radio_connected", host=self.radio_host, port=self.radio_port)
        return self.rc

    def _on_adv(self, addr, rssi):
        label = self.label_for_addr(addr)
        if label:
            self.trace.state("adv_rssi", {"heater": label, "rssi": rssi})

    def _on_disconnect(self, addr, reason):
        label = self.label_for_addr(addr)
        self.trace.event("radio_disconnected", heater=label, addr=addr, reason=reason)
        self.log("warn", "BLE", f"link dropped ({reason})", label)

    def label_for_addr(self, addr):
        for h in self.heaters:
            if h["address"] == addr:
                return h["label"]
        return None

    def addr_for_label(self, label):
        for h in self.heaters:
            if h["label"] == label:
                return h["address"]
        return None

    # ------------------------------------------------------------------ configuration
    async def configure(self, cfg):
        """Mirror DebugReceiver `configure`: settings + fleet + peers in one message."""
        self.heaters = [{"label": h["label"], "address": h["address"], "pin": str(h.get("pin", "000000"))}
                        for h in cfg.get("heaters", [])]
        self.peers = list(cfg.get("peers") or [])
        self.token = cfg.get("hubToken", self.token)
        self.poll_seconds = float(cfg.get("pollSeconds") or self.poll_seconds)
        self.remote_cfg = {
            "enabled": bool((cfg.get("remote") or {}).get("enabled")),
            "url": (cfg.get("remote") or {}).get("url"),
            "token": (cfg.get("remote") or {}).get("token") or self.token,
        }
        self.trace_enabled = bool(cfg.get("traceEnabled", True))
        self.scan_enabled = bool(cfg.get("scanEnabled", True))
        self.hub_enabled = bool(cfg.get("hubEnabled", True))
        self.heaters = list(self.heaters)
        for h in self.heaters:
            self.readings.setdefault(h["label"], [])
            self.health.setdefault(h["label"], {"lastPollTs": None, "lastOkTs": None,
                                                "lastErrorTs": None, "lastError": None,
                                                "consecutiveFailures": 0, "okCount": 0,
                                                "failCount": 0})
        self.trace.event("configure", heaters=[h["label"] for h in self.heaters],
                         peers=self.peers, pollSeconds=self.poll_seconds,
                         remote=self.remote_cfg["url"])
        return {"ok": True, "node": self.name}

    async def start(self):
        if self._started:
            return self
        await self._ensure_radio()
        if self.hub_enabled:
            if self.scan_enabled and self.heaters:
                await self.rc.scan([h["address"] for h in self.heaters])
            self._tasks.append(asyncio.ensure_future(self.poll_loop()))
        if self.remote_cfg["enabled"] and self.remote_cfg["url"]:
            self._tasks.append(asyncio.ensure_future(self.remote_loop()))
        self._started = True
        self.trace.event("start", hubEnabled=self.hub_enabled, remote=self.remote_cfg["enabled"])
        return self

    async def stop(self):
        self._stopped.set()
        for t in self._tasks:
            t.cancel()
        for t in self._tasks:
            with contextlib.suppress(asyncio.CancelledError):
                await t
        self._tasks.clear()
        if self.rc:
            await self.rc.close()
            self.rc = None
        self._started = False
        self.trace.event("stop")

    async def reset(self):
        await self.stop()
        self.readings = {h["label"]: [] for h in self.heaters}
        self.health = {}
        self.commands = {}
        self.command_order = []
        self.peer_cache = {}
        self.remote = {"connected": False, "last_ok_ts": None, "unreachable_since": None,
                       "reconnects": 0, "fail_count": 0, "last_error": None, "status": None,
                       "cache": {}, "backfill": None, "backfill_rows": 0}
        self.logs = []
        self.started_at = now_ms()
        self._stopped = asyncio.Event()
        self.trace.event("reset")

    # ------------------------------------------------------------------ polling
    async def poll_loop(self):
        while not self._stopped.is_set():
            try:
                await self.poll_cycle()
            except asyncio.CancelledError:
                return
            except Exception as e:  # a poll cycle must never kill the loop
                self.log("error", "POLL", f"cycle failed: {e!r}")
                self.trace.event("poll_cycle_error", err=repr(e))
            try:
                await asyncio.wait_for(self._stopped.wait(), self.poll_seconds)
            except asyncio.TimeoutError:
                continue

    async def poll_cycle(self):
        with self.trace.span("poll_cycle", pollSeconds=self.poll_seconds):
            owners = await self.owners()
            for h in self.heaters:
                owner = owners.get(h["label"])
                if not owner or owner["hub"] != self.name:
                    continue
                await self.poll_heater(h)
            await self.refresh_peers()

    async def poll_heater(self, h):
        label = h["label"]
        health = self.health.setdefault(label, {"lastPollTs": None, "lastOkTs": None,
                                                "lastErrorTs": None, "lastError": None,
                                                "consecutiveFailures": 0, "okCount": 0,
                                                "failCount": 0})
        health["lastPollTs"] = now_ms()
        with self.trace.span("poll_heater", heater=label):
            link = None
            try:
                async with self._lock:
                    link = Link(self, h["address"], label)
                    await link.open()
                    reading = await self.read_heater(link, label)
                self.store_reading(label, reading)
                health["lastOkTs"] = now_ms()
                health["okCount"] += 1
                health["consecutiveFailures"] = 0
                health["lastError"] = None
            except (GattError, asyncio.TimeoutError, ConnectionError) as e:
                health["lastErrorTs"] = now_ms()
                health["lastError"] = str(e)
                health["failCount"] += 1
                health["consecutiveFailures"] += 1
                self.trace.event("poll_error", heater=label, err=str(e))
                self.log("warn", "POLL", f"poll failed: {e}", label)
            finally:
                if link:
                    await link.close()

    async def read_heater(self, link, label):
        mode_raw = await link.read(0x1001)
        target_raw = await link.read(0x1023)
        await link.write(0x0008, bytes([1, 0, 0]))
        room_raw = await link.read(0x0008)
        await link.write(0x0002, bytes([1, 0, 0]))
        element_raw = await link.read(0x0002)
        watts_raw = await link.read(0x000a)
        rssi = await link.rssi()
        room = room_raw[1] + room_raw[2] / 10.0 if len(room_raw) >= 3 else None
        reading = {
            "ts": now_ms(),
            "mode": mode_name(mode_raw[0]) if mode_raw else "?",
            "target": target_raw[0] if target_raw else None,
            "room": round(room, 1) if room is not None else None,
            "heating": bool(element_raw[1]) if len(element_raw) > 1 else None,
            "watts": (watts_raw[0] | (watts_raw[1] << 8)) if len(watts_raw) > 1 else None,
            "rssi": rssi,
            "hubId": self.hub_id,
        }
        self.trace.event("reading", heater=label, **{k: v for k, v in reading.items() if k != "ts"})
        return reading

    def store_reading(self, label, reading):
        rows = self.readings.setdefault(label, [])
        if rows and reading["ts"] <= rows[-1]["ts"]:
            reading = dict(reading, ts=rows[-1]["ts"] + 1)   # ts strictly increasing in the DB
        rows.append(reading)
        if len(rows) > 5000:
            del rows[:1000]
        self.trace.state("latest_reading", {"heater": label, **reading})

    # ------------------------------------------------------------------ ownership
    async def refresh_peers(self):
        for url in self.peers:
            with self.trace.span("peer_hub", url=url):
                try:
                    dto = await http_json(url.rstrip("/") + "/api/hub", self.token, timeout=3)
                    self.peer_cache[url] = {"hub": dto, "ok": True, "ts": now_ms()}
                except Exception as e:
                    old = self.peer_cache.get(url, {})
                    self.peer_cache[url] = {"hub": old.get("hub"), "ok": False, "ts": now_ms(),
                                            "error": str(e)}
        self.trace.state("peers", {url: bool(c.get("ok")) for url, c in self.peer_cache.items()})

    def local_rssi(self, addr):
        if self.rc and addr in self.rc.adv:
            return self.rc.adv[addr][0]
        return None

    async def owners(self):
        """One owner per heater: strongest advertisement RSSI across self and peers."""
        with self.trace.span("ownership_eval"):
            result = {}
            labels = set(h["label"] for h in self.heaters)
            for cache in self.peer_cache.values():
                dto = cache.get("hub") or {}
                for entry in dto.get("heaters", []) or []:
                    if entry.get("label"):
                        labels.add(entry["label"])
            for label in sorted(labels):
                addr = self.addr_for_label(label)
                candidates = []
                if addr:
                    mine = self.local_rssi(addr)
                    if mine is not None:
                        candidates.append({"hub": self.name, "name": self.name, "url": None,
                                           "rssi": mine})
                for url, cache in self.peer_cache.items():
                    dto = cache.get("hub") or {}
                    for entry in dto.get("heaters", []) or []:
                        if entry.get("label") == label and entry.get("rssi") is not None:
                            candidates.append({"hub": dto.get("hub"), "name": dto.get("hub"),
                                               "url": url, "rssi": entry["rssi"]})
                if not candidates:
                    continue
                # deterministic tie-break (strongest RSSI, then hub name) so hubs agree even
                # when their scans differ slightly
                best = sorted(candidates, key=lambda c: (-c["rssi"], c["name"]))[0]
                result[label] = best
            self.trace.state("owners", {k: v["name"] for k, v in result.items()})
            return result

    async def owner_for(self, label):
        owners = await self.owners()
        return owners.get(label)

    # ------------------------------------------------------------------ HTTP client side
    async def peer_status(self, url):
        # X-Dimplex-Proxy tells the peer to answer from its own data only, so two hubs can never
        # bounce one /api/status request back and forth forever.
        return await http_json(url.rstrip("/") + "/api/status", self.token, timeout=3,
                               headers={"X-Dimplex-Proxy": "1"})

    # ------------------------------------------------------------------ status
    async def status(self, proxy_ok=True):
        owners = await self.owners()
        heaters = []
        labels = sorted(set([h["label"] for h in self.heaters]) |
                        set(l for l in owners) |
                        set(label for cache in self.peer_cache.values()
                            for label in [e.get("label") for e in
                                          ((cache.get("hub") or {}).get("heaters") or [])]))
        for label in labels:
            owner = owners.get(label)
            entry = {"label": label, "reading": None, "ownerHubId": None, "ownerHubName": None,
                     "stale": False, "age": None}
            if owner:
                entry["ownerHubName"] = owner["name"]
                entry["ownerHubId"] = f"hub-{owner['name']}"
            local_rows = self.readings.get(label) or []
            if owner and owner["name"] == self.name:
                if local_rows:
                    entry["reading"] = local_rows[-1]
                    entry["age"] = max(0, (now_ms() - local_rows[-1]["ts"]) // 1000)
                else:
                    entry["error"] = (self.health.get(label) or {}).get("lastError")
            elif owner and owner["url"] and proxy_ok:
                try:
                    remote = await self.peer_status(owner["url"])
                    for item in remote.get("heaters", []):
                        if item.get("label") == label:
                            entry.update({"reading": item.get("reading"),
                                          "age": item.get("age"),
                                          "ownerHubName": item.get("ownerHubName") or owner["name"],
                                          "stale": bool(item.get("stale"))})
                            break
                except Exception as e:
                    entry["error"] = f"owner unreachable: {e}"
                    entry["stale"] = True
                    if local_rows:
                        entry["reading"] = local_rows[-1]
            else:
                entry["error"] = "no owner"
            heaters.append(entry)
        return {"hub": self.name, "interval": int(self.poll_seconds), "heaters": heaters}

    def hub_dto(self):
        heaters = []
        for h in self.heaters:
            health = self.health.get(h["label"], {})
            rows = self.readings.get(h["label"]) or []
            heaters.append({
                "label": h["label"],
                "ownedByThisHub": True,
                "lastPollTs": health.get("lastPollTs"),
                "lastOkTs": health.get("lastOkTs"),
                "lastErrorTs": health.get("lastErrorTs"),
                "lastError": health.get("lastError"),
                "consecutiveFailures": health.get("consecutiveFailures", 0),
                "okCount": health.get("okCount", 0),
                "failCount": health.get("failCount", 0),
                "ageSec": (now_ms() - rows[-1]["ts"]) // 1000 if rows else None,
                "rssi": self.local_rssi(h["address"]),
            })
        return {
            "hub": self.name,
            "hubId": self.hub_id,
            "uptimeSec": (now_ms() - self.started_at) // 1000,
            "pollSeconds": int(self.poll_seconds),
            "heaters": heaters,
            "peerCount": sum(1 for c in self.peer_cache.values() if c.get("ok")),
            "tailscale": dict(self.tailscale),
            "threads": 1,
        }

    # ------------------------------------------------------------------ commands
    def new_command(self, label, action, owner=None):
        cmd = {
            "id": uuidlib.uuid4().hex[:12],
            "label": label,
            "action": action,
            "stages": [],
            "state": "running",
            "failed": False,
            "done": False,
            "error": None,
            "createdAt": now_ms(),
            "owner": owner,
            "attempts": [],
            "reading": None,
        }
        self.commands[cmd["id"]] = cmd
        self.command_order.append(cmd["id"])
        if len(self.command_order) > 2000:
            for old in self.command_order[:1000]:
                self.commands.pop(old, None)
            del self.command_order[:1000]
        self.trace.event("command_created", id=cmd["id"], heater=label, action=action, owner=owner)
        return cmd

    def stage(self, cmd, name):
        if any(s["name"] == name for s in cmd["stages"]):
            return
        cmd["stages"].append({"name": name, "ts": now_ms()})
        self.trace.event("command_stage", id=cmd["id"], heater=cmd["label"], stage=name)

    def finish(self, cmd, reading=None, error=None):
        if error:
            cmd["failed"] = True
            cmd["error"] = error
            cmd["state"] = "failed"
            self.trace.event("command_failed", id=cmd["id"], heater=cmd["label"], err=error)
        else:
            cmd["done"] = True
            cmd["state"] = "done"
            cmd["reading"] = reading
            self.stage(cmd, "done")
            self.trace.event("command_done", id=cmd["id"], heater=cmd["label"])

    async def command(self, label, what, body):
        """POST /api/heater/<label>/<what>: validate, own or forward, run in the background."""
        action = self.action_for(what, body)
        owner = await self.owner_for(label)
        if owner is None:
            return None, 404, f"unknown heater {label}"
        cmd = self.new_command(label, action, owner["name"])
        self.stage(cmd, "received")
        self.log("info", "COMMAND", f"{self.name} {what} {label} -> {owner['name']} ({cmd['id']})",
                 label)
        if owner["url"]:
            asyncio.ensure_future(self._forward(cmd, owner, what, body))
        else:
            asyncio.ensure_future(self._run_local(cmd, label, what, body))
        return cmd, 202, None

    def action_for(self, what, body):
        if what == "temp":
            return f"Set {body['temp']} °C"
        if what == "mode":
            return "Mode: " + (body["mode"] or "").capitalize()
        return "Refresh"

    async def _forward(self, cmd, owner, what, body):
        url = owner["url"].rstrip("/")
        with self.trace.span("forward_command", heater=cmd["label"], id=cmd["id"], url=url):
            try:
                posted = await http_json(f"{url}/api/heater/{urlquote(cmd['label'])}/{what}",
                                         self.token, body=body, timeout=10)
            except Exception as e:
                return self.finish(cmd, error=f"forward failed: {e}")
            remote_id = (posted or {}).get("id")
            if not remote_id:
                return self.finish(cmd, error="owner returned no command id")
            self.stage(cmd, "queued")
            deadline = time.monotonic() + 60
            while time.monotonic() < deadline:
                await asyncio.sleep(0.2)
                try:
                    mirror = await http_json(f"{url}/api/commands/{remote_id}", self.token, timeout=5)
                except Exception:
                    continue
                for stage in mirror.get("stages", []):
                    self.stage(cmd, stage["name"])
                if mirror.get("failed"):
                    return self.finish(cmd, error=mirror.get("error") or "owner failed")
                if mirror.get("done"):
                    return self.finish(cmd, reading=mirror.get("reading"))
            return self.finish(cmd, error="forward timed out")

    async def _run_local(self, cmd, label, what, body, attempts=3):
        addr = self.addr_for_label(label)
        self.stage(cmd, "queued")
        last_error = None
        for attempt in range(1, attempts + 1):
            link = None
            try:
                async with self._lock:
                    self.stage(cmd, "connecting")
                    link = Link(self, addr, label)
                    await link.open()
                    if what == "temp":
                        self.stage(cmd, "writing")
                        await link.write(0x1023, bytes([int(body["temp"]), 0]))
                    elif what == "mode":
                        self.stage(cmd, "writing")
                        if body["mode"] == "off":
                            await self._write_off(link)
                        else:
                            await link.write(0x1001, bytes([MODE_IDS[body["mode"]], 0, 0, 0, 0, 0]))
                    self.stage(cmd, "verifying")
                    reading = await self.read_heater(link, label)
                    self.store_reading(label, reading)
                    cmd["attempts"].append({"n": attempt, "ok": True, "ts": now_ms()})
                    health = self.health.setdefault(label, {})
                    health["consecutiveFailures"] = 0
                    health["lastError"] = None
                    return self.finish(cmd, reading=reading)
            except (GattError, asyncio.TimeoutError, ConnectionError) as e:
                last_error = str(e)
                cmd["attempts"].append({"n": attempt, "ok": False, "error": last_error,
                                        "ts": now_ms()})
                self.trace.event("command_attempt_failed", id=cmd["id"], heater=label,
                                 attempt=attempt, err=last_error)
                self.log("warn", "COMMAND", f"{label} attempt {attempt} failed: {e}", label)
                await asyncio.sleep(0.3)
            finally:
                if link:
                    await link.close()
        return self.finish(cmd, error=last_error or "ble error")

    async def _write_off(self, link):
        await link.write(0x1001, bytes([1, 3, 0, 0, 0, 0]))
        slots = []
        for i in range(4):
            slots += [3, i, 3, i + 1, 7, 0]
        await link.write(0x1002, bytes([1, 3, 0] + slots + [0, 0, 0, 0]))

    # ------------------------------------------------------------------ remote mode
    async def remote_loop(self):
        while not self._stopped.is_set():
            await self.remote_poll_once()
            try:
                await asyncio.wait_for(self._stopped.wait(), self.poll_seconds)
            except asyncio.TimeoutError:
                continue

    async def remote_poll_once(self):
        url = (self.remote_cfg.get("url") or "").rstrip("/")
        if not url:
            return
        with self.trace.span("remote_poll", url=url):
            try:
                status = await http_json(url + "/api/status", self.remote_cfg["token"], timeout=3)
            except Exception as e:
                if self.remote["connected"]:
                    self.remote["unreachable_since"] = now_ms()
                    self.trace.event("remote_unreachable", url=url, err=str(e))
                self.remote["connected"] = False
                self.remote["fail_count"] += 1
                self.remote["last_error"] = str(e)
                return False
            was_connected = self.remote["connected"]
            self.remote["connected"] = True
            self.remote["last_ok_ts"] = now_ms()
            self.remote["last_error"] = None
            self.remote["status"] = status
            self.remote["unreachable_since"] = None
            if not was_connected:
                self.remote["reconnects"] += 1
                self.trace.event("remote_connected", url=url)
                await self.backfill(url, status)
            self._cache_status(status)
            return True

    def _cache_status(self, status):
        for entry in status.get("heaters", []):
            reading = entry.get("reading")
            if reading:
                self._cache_row(entry.get("label"), reading)

    def _cache_row(self, label, reading):
        if not label:
            return
        rows = self.remote["cache"].setdefault(label, {})
        rows[reading["ts"]] = reading

    async def backfill(self, url, status):
        """A remote that was offline fills its gaps from the hub's history."""
        total = 0
        for entry in status.get("heaters", []):
            label = entry.get("label")
            try:
                hist = await http_json(
                    f"{url}/api/history?heater={urlquote(label)}&hours=2&local=1",
                    self.remote_cfg["token"], timeout=5)
            except Exception as e:
                self.trace.event("backfill_failed", heater=label, err=str(e))
                continue
            for row in hist.get("history", hist if isinstance(hist, list) else []):
                self._cache_row(label, row)
                total += 1
        self.remote["backfill"] = {"at": now_ms(), "rows": total}
        self.remote["backfill_rows"] += total
        self.trace.event("remote_backfill", rows=total)

    # ------------------------------------------------------------------ dump
    def dump(self):
        return {
            "node": self.name,
            "uptimeSec": (now_ms() - self.started_at) // 1000,
            "settings": {"hubEnabled": self.hub_enabled, "pollSeconds": self.poll_seconds,
                         "token": "***", "peers": self.peers, "remote": {
                             "enabled": self.remote_cfg["enabled"], "url": self.remote_cfg["url"],
                             "token": "***"}},
            "heaters": [dict(h, health=self.health.get(h["label"])) for h in self.heaters],
            "status": self.hub_dto(),
            "commands": [self.commands[i] for i in self.command_order if i in self.commands][-50:],
            "remote": {k: v for k, v in self.remote.items() if k != "status"},
            "db": {"readings": sum(len(v) for v in self.readings.values()),
                   "remoteCache": sum(len(v) for v in self.remote["cache"].values()),
                   "logs": len(self.logs)},
            "threads": 1,
        }

    # ------------------------------------------------------------------ HTTP API
    def app(self):
        app = web.Application()
        app.router.add_get("/api/status", self._h_status)
        app.router.add_get("/api/hub", self._h_hub)
        app.router.add_get("/api/hubs", self._h_hubs)
        app.router.add_get("/api/history", self._h_history)
        app.router.add_get("/api/logs", self._h_logs)
        app.router.add_get("/api/commands", self._h_commands)
        app.router.add_get("/api/commands/{cid}", self._h_command)
        app.router.add_post("/api/heater/{label}/{what}", self._h_act)
        app.router.add_get("/debug/health", self._h_health)
        app.router.add_post("/debug/tailscale", self._h_tailscale)
        return app

    def authorized(self, request):
        if not self.token:
            return True
        auth = request.headers.get("Authorization")
        if auth and auth.lower() == f"bearer {self.token}".lower():
            return True
        return request.query.get("token") == self.token

    async def _guard(self, request):
        if request.path.startswith("/api/") and not self.authorized(request):
            return web.Response(status=401, text="unauthorized")
        return None

    async def _h_health(self, request):
        return web.json_response({"ok": True, "node": self.name, "uptimeSec":
                                  (now_ms() - self.started_at) // 1000})

    async def _h_status(self, request):
        if (denied := await self._guard(request)):
            return denied
        proxy_ok = request.headers.get("X-Dimplex-Proxy") is None
        with self.trace.span("http_in", method="GET", path="/api/status", proxy=proxy_ok):
            return web.json_response(await self.status(proxy_ok))

    async def _h_hub(self, request):
        if (denied := await self._guard(request)):
            return denied
        return web.json_response(self.hub_dto())

    async def _h_hubs(self, request):
        if (denied := await self._guard(request)):
            return denied
        out = [dict(self.hub_dto(), url=None, ok=True)]
        for url, cache in self.peer_cache.items():
            out.append({"hub": (cache.get("hub") or {}).get("hub"), "url": url,
                        "ok": bool(cache.get("ok")), "ts": cache.get("ts")})
        return web.json_response({"hubs": out})

    async def _h_history(self, request):
        if (denied := await self._guard(request)):
            return denied
        label = request.query.get("heater")
        hours = float(request.query.get("hours") or 24)
        since = now_ms() - int(hours * 3600 * 1000)
        rows = [r for r in self.readings.get(label, []) if r["ts"] >= since]
        return web.json_response({"heater": label, "history": rows})

    async def _h_logs(self, request):
        if (denied := await self._guard(request)):
            return denied
        heater = request.query.get("heater")
        rows = [l for l in self.logs if not heater or l.get("heater") == heater]
        return web.json_response({"logs": rows[-int(request.query.get("limit") or 100):]})

    async def _h_commands(self, request):
        if (denied := await self._guard(request)):
            return denied
        return web.json_response({"commands": [self.commands[i] for i in self.command_order
                                               if i in self.commands][-50:]})

    async def _h_command(self, request):
        if (denied := await self._guard(request)):
            return denied
        cmd = self.commands.get(request.match_info["cid"])
        if not cmd:
            return web.Response(status=404, text="unknown command")
        return web.json_response(cmd)

    async def _h_act(self, request):
        if (denied := await self._guard(request)):
            return denied
        label = request.match_info["label"]
        what = request.match_info["what"]
        body = (await request.json()) if request.can_read_body else {}
        if what == "temp":
            temp = (body or {}).get("temp")
            if not isinstance(temp, int) or not CMD_MIN <= temp <= CMD_MAX:
                return web.Response(status=400, text=f"temp must be {CMD_MIN}-{CMD_MAX}")
            body["temp"] = temp
        elif what == "mode":
            mode = str((body or {}).get("mode", "")).lower()
            if mode not in ("timer", "manual", "eco", "frost", "off"):
                return web.Response(status=400, text="bad mode")
            body["mode"] = mode
        elif what != "refresh":
            return web.Response(status=404, text="not found")
        cmd, status, err = await self.command(label, what, body or {})
        if cmd is None:
            return web.Response(status=status, text=err or "error")
        return web.json_response(cmd, status=status)

    async def _h_tailscale(self, request):
        body = await request.json()
        up = bool(body.get("up"))
        if self.tailscale["up"] and not up:
            self.tailscale["last_down_ts"] = now_ms()
            self.tailscale["down_count"] += 1
            self.log("warn", "TAILSCALE", "tunnel down")
        self.tailscale["up"] = up
        self.trace.state("tailscale_up", up)
        return web.json_response({"ok": True, "tailscale": self.tailscale})

    # ------------------------------------------------------------------ server lifecycle
    async def serve(self):
        self._runner = web.AppRunner(self.app(), access_log=None)
        await self._runner.setup()
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((self.host, self.port))
        sock.listen(128)
        self.port = sock.getsockname()[1]
        await web.SockSite(self._runner, sock).start()
        return self

    async def shutdown(self):
        await self.stop()
        if self._runner:
            await self._runner.cleanup()
            self._runner = None


def urlquote(text):
    from urllib.parse import quote
    return quote(str(text), safe="")


async def http_json(url, token=None, body=None, timeout=5.0, headers=None):
    """Minimal JSON HTTP client: GET, or POST when `body` is given."""
    import aiohttp
    headers = dict(headers or {})
    if token:
        headers["Authorization"] = f"Bearer {token}"
    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=timeout)) as s:
        if body is None:
            async with s.get(url, headers=headers) as res:
                if res.status >= 400:
                    raise RuntimeError(f"HTTP {res.status} for {url}")
                return await res.json()
        async with s.post(url, headers=headers, json=body) as res:
            if res.status >= 400:
                raise RuntimeError(f"HTTP {res.status} for {url}: {await res.text()}")
            return await res.json()
