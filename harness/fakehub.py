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
#: Per-op timeout of the fake's radio client. The radio is on 127.0.0.1 and its slowest injected
#: fault is a few hundred ms, so a stalled op must fail fast: at the real app's 10 s a single lost
#: reply would park a poll cycle for longer than the freshness bound.
OP_TIMEOUT_S = 2.5
#: Peer /api/hub snapshots are cached this long, like HubRuntime.peerHubs (15 s, shortened for a
#: fast fake run) — a blackholed peer must not stretch every poll cycle.
PEER_CACHE_MS = 2_000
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

    async def connect(self, timeout=OP_TIMEOUT_S):
        self.reader, self.writer = await asyncio.wait_for(
            asyncio.open_connection(self.host, self.port), timeout)
        self._reader_task = asyncio.ensure_future(self._read_loop())
        reply = await self.rpc("hello", timeout=timeout, hub=self.hub_name)
        if not reply.get("ok"):
            raise ConnectionError(f"radio rejected hello: {reply}")
        return self

    async def _read_loop(self):
        try:
            await self._read_lines()
        finally:
            # the radio dropped the socket (or a fault cut it): mark the client disconnected now,
            # so the next rpc reconnects instead of waiting out its op timeout
            self.writer = None
            self.reader = None

    async def _read_lines(self):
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

    async def rpc(self, op, timeout=OP_TIMEOUT_S, **kv):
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
        self.peers_fetched_at = 0
        self.remote = {"connected": False, "last_ok_ts": None, "unreachable_since": None,
                       "reconnects": 0, "fail_count": 0, "last_error": None, "status": None,
                       "cache": {}, "backfill": None, "backfill_rows": 0}
        self.owner_cache = {}
        # addr -> strongest advertisement RSSI seen, like rssi.maxSince(now - 30 min) in the app
        self.adv_max = {}
        self.poll = {"lastCycleTs": None, "nextCycleTs": None, "lastCycleOk": 0,
                     "lastCycleFailed": 0, "loopAliveTs": None, "stalls": 0}
        self.tailscale = {"up": True, "last_up_ts": now_ms(), "last_down_ts": None,
                          "down_count": 0}
        self.logs = []
        self.started_at = now_ms()
        self.rc = None
        self._tasks = []
        self._runner = None
        self._stopped = asyncio.Event()
        self._lock = asyncio.Lock()   # one BLE operation at a time, like BleLock
        self._started = False

    # ------------------------------------------------------------------ plumbing
    def event_dto(self, row):
        """EventDto: {ts, hubId, level, category, heater, message}."""
        return {"ts": row.get("ts"), "hubId": self.hub_id, "level": row.get("level"),
                "category": row.get("category"), "heater": row.get("heater"),
                "message": row.get("msg")}

    def log(self, level, category, msg, heater=None):
        self.logs.append({"ts": now_ms(), "level": level, "category": category, "msg": msg,
                          "heater": heater})
        if len(self.logs) > 5000:
            del self.logs[:1000]

    async def radio_rpc(self, op, timeout=OP_TIMEOUT_S, **kv):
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
        previous = self.adv_max.get(addr)
        if previous is None or rssi > previous:
            self.adv_max[addr] = rssi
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
        self.peers_fetched_at = 0
        self.remote = {"connected": False, "last_ok_ts": None, "unreachable_since": None,
                       "reconnects": 0, "fail_count": 0, "last_error": None, "status": None,
                       "cache": {}, "backfill": None, "backfill_rows": 0}
        self.logs = []
        self.adv_max = {}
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
        started = now_ms()
        self.poll["loopAliveTs"] = started
        with self.trace.span("poll_cycle", pollSeconds=self.poll_seconds):
            owners = await self.owners()
            ok = failed = 0
            for h in self.heaters:
                owner = owners.get(h["label"])
                if not owner or owner["name"] != self.name:
                    continue
                if await self.poll_heater(h):
                    ok += 1
                else:
                    failed += 1
            await self.refresh_peers()
        self.poll.update({"lastCycleTs": now_ms(), "lastCycleOk": ok,
                          "lastCycleFailed": failed,
                          "nextCycleTs": now_ms() + int(self.poll_seconds * 1000)})

    async def poll_heater(self, h):
        """Poll one heater; returns True when it produced a reading."""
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
                # the app logs one line per heater per successful poll (HeaterController.poll)
                self.log("info", "BLE",
                         f"poll ok: mode={reading.get('mode')} target={reading.get('target')} "
                         f"room={reading.get('room')} watts={reading.get('watts')}", label)
                return True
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
            # the API reports unix seconds, so sub-second polls must not collide
            reading = dict(reading, ts=rows[-1]["ts"] + 1000)
        elif rows and reading["ts"] // 1000 <= rows[-1]["ts"] // 1000:
            # same second as the previous row: give it the next one so ts stays strictly increasing
            reading = dict(reading, ts=(rows[-1]["ts"] // 1000 + 1) * 1000)
        rows.append(reading)
        if len(rows) > 5000:
            del rows[:1000]
        self.trace.state("latest_reading", {"heater": label, **reading})

    # ------------------------------------------------------------------ app wire shapes
    @staticmethod
    def reading_dto(row):
        """ReadingDto: the app reports ts in unix SECONDS (see HubDto.readingDto)."""
        if not row:
            return None
        return {
            "ts": int(row["ts"]) // 1000 if int(row["ts"]) > 100_000_000_000 else int(row["ts"]),
            "mode": row.get("mode") or "?",
            "target": row.get("target"),
            "room": row.get("room"),
            "heating": row.get("heating"),
            "watts": row.get("watts"),
            "rssi": row.get("rssi"),
            "hubId": row.get("hubId"),
        }

    @classmethod
    def history_dto(cls, row):
        """HistoryDto: same fields as the reading, no watts (the app's history row drops it)."""
        dto = cls.reading_dto(row) or {}
        dto.pop("watts", None)
        return dto

    # ------------------------------------------------------------------ ownership
    async def refresh_peers(self):
        # The app refreshes peers in its own loop and caches /api/hub for 15 s; doing it on every
        # poll cycle would stretch the cycle by one timeout per unreachable peer (chaos blackholes).
        now = now_ms()
        if now - self.peers_fetched_at < PEER_CACHE_MS:
            return
        self.peers_fetched_at = now
        for url in self.peers:
            with self.trace.span("peer_hub", url=url):
                try:
                    dto = await http_json(url.rstrip("/") + "/api/hub", self.token, timeout=1.5)
                    self.peer_cache[url] = {"hub": dto, "ok": True, "ts": now_ms()}
                except Exception as e:
                    old = self.peer_cache.get(url, {})
                    self.peer_cache[url] = {"hub": old.get("hub"), "ok": False, "ts": now_ms(),
                                            "error": str(e)}
        self.trace.state("peers", {url: bool(c.get("ok")) for url, c in self.peer_cache.items()})

    def local_rssi(self, addr):
        """Strongest advertisement RSSI this hub heard (the app's ownership signal, HubRuntime.localRssi)."""
        return self.adv_max.get(addr)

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
                        candidates.append({"hub": self.hub_id, "name": self.name, "url": None,
                                           "rssi": mine})
                for url, cache in self.peer_cache.items():
                    dto = cache.get("hub") or {}
                    for entry in dto.get("heaters", []) or []:
                        if entry.get("label") == label and entry.get("rssi") is not None:
                            candidates.append({"hub": dto.get("hubId"), "name": dto.get("hubName"),
                                               "url": url, "rssi": entry["rssi"]})
                if not candidates:
                    continue
                # deterministic tie-break (strongest RSSI, then hub name) so hubs agree even
                # when their scans differ slightly
                best = sorted(candidates, key=lambda c: (-c["rssi"], c["name"]))[0]
                result[label] = best
            self._owner_cache = result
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
        """StatusDto: {hub, interval, heaters:[HeaterStatusDto]} with a nested ReadingDto."""
        owners = await self.owners()
        heaters = []
        labels = sorted(set([h["label"] for h in self.heaters]) |
                        set(l for l in owners) |
                        set(label for cache in self.peer_cache.values()
                            for label in [e.get("label") for e in
                                          ((cache.get("hub") or {}).get("heaters") or [])]))
        for label in labels:
            owner = owners.get(label)
            entry = {"label": label, "reading": None, "error": None, "age": None, "avg24": None,
                     "ownerHubId": None, "ownerHubName": None, "stale": False}
            if owner:
                entry["ownerHubName"] = owner["name"]
                entry["ownerHubId"] = f"hub-{owner['name']}"
            local_rows = self.readings.get(label) or []
            if owner and owner["name"] == self.name:
                if local_rows:
                    entry["reading"] = self.reading_dto(local_rows[-1])
                    entry["age"] = max(0, (now_ms() - local_rows[-1]["ts"]) // 1000)
                # HubRuntime.localEntry reports the controller's last error next to the reading, so
                # a heater that is failing shows up as erroring rather than as merely stale
                entry["error"] = (self.health.get(label) or {}).get("lastError")
            elif owner and owner["url"] and proxy_ok:
                try:
                    remote = await self.peer_status(owner["url"])
                    for item in remote.get("heaters", []):
                        if item.get("label") == label:
                            entry.update({"reading": item.get("reading"),
                                          "age": item.get("age"),
                                          "error": item.get("error"),
                                          "avg24": item.get("avg24"),
                                          "ownerHubName": item.get("ownerHubName") or owner["name"],
                                          "ownerHubId": item.get("ownerHubId") or entry["ownerHubId"],
                                          "stale": bool(item.get("stale"))})
                            break
                except Exception as e:
                    entry["error"] = f"owner unreachable: {e}"
                    entry["stale"] = True
                    if local_rows:
                        entry["reading"] = self.reading_dto(local_rows[-1])
            else:
                entry["error"] = "no owner"
            heaters.append(entry)
        return {"hub": self.name, "interval": int(self.poll_seconds), "heaters": heaters}

    def hub_dto(self):
        """HubDto, as served by GET /api/hub (hubId / hubName, nested poll and tailscale)."""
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
            "hubId": self.hub_id,
            "hubName": self.name,
            "appVersion": "fake",
            "uptimeSec": (now_ms() - self.started_at) // 1000,
            "heaters": heaters,
            "tailscale": {"up": bool(self.tailscale.get("up")),
                          "lastUpTs": self.tailscale.get("last_up_ts"),
                          "lastDownTs": self.tailscale.get("last_down_ts"),
                          "downCountLast24h": self.tailscale.get("down_count", 0)},
            "poll": {"intervalSec": int(self.poll_seconds),
                     "lastCycleTs": self.poll["lastCycleTs"],
                     "nextCycleTs": self.poll["nextCycleTs"],
                     "lastCycleOk": self.poll["lastCycleOk"],
                     "lastCycleFailed": self.poll["lastCycleFailed"],
                     "loopAliveTs": self.poll["loopAliveTs"],
                     "stalls": self.poll["stalls"]},
            "serverTime": now_ms(),
        }

    def hubs_dto(self):
        """HubsDto: this hub first, then every peer that answered, plus the urls in reach."""
        hubs = [self.hub_dto()]
        reach = []
        for url, cache in self.peer_cache.items():
            dto = cache.get("hub")
            if dto and cache.get("ok"):
                hubs.append(dto)
                reach.append(url)
        return {"hubs": hubs, "inReach": reach}


    # ------------------------------------------------------------------ commands
    def new_command(self, label, action, owner=None):
        """CommandDto, exactly as the app's CommandTracker/CommandDto serialises it."""
        cmd = {
            "commandId": uuidlib.uuid4().hex[:12],
            "heater": label,
            "action": action,
            "createdTs": now_ms(),
            "stage": "received",
            "stages": [{"stage": "received", "ts": now_ms()}],
            "reading": None,
            "error": None,
            "ownerHub": owner,
            "done": False,
            "failed": False,
            "attempts": [],          # FakeHub extra: the retry log the driver asserts on
        }
        self.commands[cmd["commandId"]] = cmd
        self.command_order.append(cmd["commandId"])
        if len(self.command_order) > 2000:
            for old in self.command_order[:1000]:
                self.commands.pop(old, None)
            del self.command_order[:1000]
        self.trace.event("command_created", id=cmd["commandId"], heater=label, action=action,
                         owner=owner)
        return cmd

    def stage(self, cmd, name):
        if cmd["done"] or cmd["failed"] or cmd["stage"] == name:
            return
        cmd["stage"] = name
        cmd["stages"].append({"stage": name, "ts": now_ms()})
        self.trace.event("command_stage", id=cmd["commandId"], heater=cmd["heater"], stage=name)

    def finish(self, cmd, reading=None, error=None):
        if error:
            cmd["failed"] = True
            cmd["error"] = error
            cmd["stage"] = "failed"
            cmd["stages"].append({"stage": "failed", "ts": now_ms()})
            self.trace.event("command_failed", id=cmd["commandId"], heater=cmd["heater"], err=error)
        else:
            cmd["done"] = True
            cmd["stage"] = "done"
            cmd["reading"] = reading
            cmd["stages"].append({"stage": "done", "ts": now_ms()})
            self.trace.event("command_done", id=cmd["commandId"], heater=cmd["heater"])

    async def command(self, label, what, body):
        """POST /api/heater/<label>/<what>: validate, own or forward, run in the background."""
        action = self.action_for(what, body)
        owner = await self.owner_for(label)
        if owner is None:
            return None, 404, f"unknown heater {label}"
        cmd = self.new_command(label, action, owner["name"])
        self.stage(cmd, "received")
        self.log("info", "COMMAND", f"{self.name} {what} {label} -> {owner['name']} ({cmd['commandId']})",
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
        with self.trace.span("forward_command", heater=cmd["heater"], id=cmd["commandId"], url=url):
            try:
                posted = await http_json(f"{url}/api/heater/{urlquote(cmd['heater'])}/{what}",
                                         self.token, body=body, timeout=10)
            except Exception as e:
                return self.finish(cmd, error=f"forward failed: {e}")
            remote_id = (posted or {}).get("commandId")
            if not remote_id:
                return self.finish(cmd, error="owner returned no command id")
            # the app reports the mirror with an "owner: " prefix (CommandTracker.OWNER_PREFIX)
            self.stage(cmd, "forwarded to " + str(owner.get("name") or "owner"))
            deadline = time.monotonic() + 60
            seen = 0
            while time.monotonic() < deadline:
                await asyncio.sleep(0.2)
                try:
                    mirror = await http_json(f"{url}/api/commands/{remote_id}", self.token, timeout=5)
                except Exception:
                    continue
                stages = mirror.get("stages", [])
                for stage in stages[seen:]:
                    self.stage(cmd, "owner: " + stage["stage"])
                seen = len(stages)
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
                self.trace.event("command_attempt_failed", id=cmd["commandId"], heater=label,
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
            for row in (hist if isinstance(hist, list) else hist.get("history") or []):
                self._cache_row(label, row)
                total += 1
        self.remote["backfill"] = {"at": now_ms(), "rows": total}
        self.remote["backfill_rows"] += total
        self.trace.event("remote_backfill", rows=total)

    # ------------------------------------------------------------------ dump
    def dump(self):
        """The same document the app's DebugDump produces (see DebugDump.kt)."""
        cache = self.remote["cache"]
        return {
            "node": self.name,
            "ts": now_ms(),
            "uptimeSec": (now_ms() - self.started_at) // 1000,
            "threads": 1,
            "debug": True,
            "traceEnabled": self.trace_enabled,
            "settings": {
                "pollSeconds": int(self.poll_seconds), "scanEnabled": self.scan_enabled,
                "serviceEnabled": self._started, "hubEnabled": self.hub_enabled,
                "hubPort": self.port, "hubName": self.name, "hubId": self.hub_id,
                "hubToken": "***", "peerHubs": ",".join(self.peers),
                "remoteEnabled": self.remote_cfg["enabled"],
                "remoteBaseUrl": self.remote_cfg["url"], "remoteToken": "***",
                "traceEnabled": self.trace_enabled, "heaterCount": len(self.heaters),
            },
            "status": {h["label"]: {
                "busy": False,
                "lastError": (self.health.get(h["label"]) or {}).get("lastError"),
                "failures": (self.health.get(h["label"]) or {}).get("consecutiveFailures", 0),
            } for h in self.heaters},
            "latest": {h["label"]: {
                "address": h["address"],
                **({k: v for k, v in (self.readings.get(h["label"]) or [{}])[-1].items()}
                   if self.readings.get(h["label"]) else {}),
                "ageSec": ((now_ms() - self.readings[h["label"]][-1]["ts"]) // 1000
                           if self.readings.get(h["label"]) else None),
                "rssi": self.local_rssi(h["address"]),
            } for h in self.heaters},
            "hub": {
                "thisHub": {"hubId": self.hub_id, "hubName": self.name},
                "owners": {label: {"hubId": f"hub-{o['name']}", "hubName": o["name"],
                                   "url": o.get("url")}
                           for label, o in (self._owner_cache or {}).items()},
                "peerUrls": self.peers,
                "peerCache": {url: {"hubName": (c.get("hub") or {}).get("hubName"),
                                    "hubId": (c.get("hub") or {}).get("hubId")}
                              for url, c in self.peer_cache.items()},
                "poll": dict(self.poll),
                "tailscale": {"up": bool(self.tailscale.get("up")),
                              "downCountLast24h": self.tailscale.get("down_count", 0)},
            },
            "commands": [self._command_dto(self.commands[i]) for i in self.command_order
                         if i in self.commands][-50:],
            "remote": {
                "connection": {"online": bool(self.remote["connected"]),
                               "lastOkTs": self.remote["last_ok_ts"],
                               "lastError": self.remote["last_error"],
                               "hubName": (self.remote.get("status") or {}).get("hub"),
                               "offlineSince": self.remote.get("unreachable_since"),
                               "reconnectedAt": None,
                               "pollIntervalSec": int(self.poll_seconds)},
                "heaters": [{"key": label, "label": label, "room": entry.get("room"),
                             "target": entry.get("target"), "mode": entry.get("mode"),
                             "heating": entry.get("heating"), "ts": entry.get("ts"),
                             "stale": False, "error": None}
                            for label, rows in cache.items()
                            for entry in [dict(sorted(rows.items())[-1][1]) if rows else {}]],
                "commands": {},
                "hubs": [{"hubName": (c.get("hub") or {}).get("hubName"),
                          "hubId": (c.get("hub") or {}).get("hubId")}
                         for c in self.peer_cache.values() if c.get("ok")],
                "cache": {"perHeater": {label: len(rows) for label, rows in cache.items()},
                          "sinceSec": 0},
                "cachePoints": {label: [dict(row) for _, row in sorted(rows.items())]
                                for label, rows in cache.items()},
                "cacheRetentionDays": 30,
                "backfill": self.remote.get("backfill"),
                "backfillRows": self.remote.get("backfill_rows", 0),
                "jobs": {},
            },
            "bleLock": {"holder": None, "waiters": 0, "heldMs": 0},
            "jobs": {"service": self._started, "radio": "fake"},
            "db": {"readings": sum(len(v) for v in self.readings.values()),
                   "rssi": 0, "events": len(self.logs),
                   "telemetry": 0,
                   "remoteCache": sum(len(v) for v in cache.values())},
            "radio": {"kind": "fake", "host": self.radio_host, "port": self.radio_port},
        }

    def _command_dto(self, cmd):
        """CommandDto as GET /api/commands returns it (the retry log is harness-only)."""
        return {k: v for k, v in cmd.items() if k != "attempts"}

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
        return web.json_response(self.hubs_dto())

    async def _h_history(self, request):
        if (denied := await self._guard(request)):
            return denied
        label = request.query.get("heater")
        hours = float(request.query.get("hours") or 24)
        since = now_ms() - int(hours * 3600 * 1000)
        rows = [r for r in self.readings.get(label, []) if r["ts"] >= since]
        # bare JSON list of HistoryDto, exactly like HubServer.localHistory/mergeHistory
        return web.json_response([self.history_dto(r) for r in rows])

    async def _h_logs(self, request):
        if (denied := await self._guard(request)):
            return denied
        heater = request.query.get("heater")
        level = (request.query.get("level") or "").upper()
        category = (request.query.get("category") or "").upper()
        rows = [l for l in self.logs
                if (not heater or l.get("heater") == heater)
                and (not level or l.get("level") == level)
                and (not category or l.get("category") == category)]
        limit = int(request.query.get("limit") or 100)
        # bare JSON list of EventDto, exactly like HubServer.logs()
        return web.json_response([self.event_dto(l) for l in rows[-limit:]])

    async def _h_commands(self, request):
        if (denied := await self._guard(request)):
            return denied
        heater = request.query.get("heater")
        limit = int(request.query.get("limit") or 50)
        rows = [self._command_dto(self.commands[i]) for i in reversed(self.command_order)
                if i in self.commands and (not heater or self.commands[i]["heater"] == heater)]
        return web.json_response(rows[:limit])

    async def _h_command(self, request):
        if (denied := await self._guard(request)):
            return denied
        cmd = self.commands.get(request.match_info["cid"])
        if not cmd:
            return web.Response(status=404, text="unknown command")
        return web.json_response(self._command_dto(cmd))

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
        return web.json_response(self._command_dto(cmd), status=status)

    async def _h_tailscale(self, request):
        body = await request.json()
        up = bool(body.get("up"))
        if self.tailscale["up"] and not up:
            self.tailscale["last_down_ts"] = now_ms()
            self.tailscale["down_count"] += 1
            self.log("warn", "TAILSCALE", "tunnel down")
        if up and not self.tailscale["up"]:
            self.tailscale["last_up_ts"] = now_ms()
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
