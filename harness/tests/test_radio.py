"""Tests for harness/radio.py: the TCP GATT protocol and the HTTP control API.

No pytest-asyncio here on purpose (the venv stays aiohttp+pytest); each test drives one event loop
with asyncio.run.
"""
import asyncio
import contextlib
import json

import aiohttp
import pytest

from harness.model import cu
from harness.radio import Radio

A = "AA:BB:CC:DD:EE:01"
B = "AA:BB:CC:DD:EE:02"
FLEET = [
    {"addr": A, "label": "Living room", "pin": "1234", "room": 18.0},
    {"addr": B, "label": "Store room", "pin": "0000", "room": 16.0},
]


class Client:
    """A fake hub: what TcpRadio does on the Android side, minus the app."""

    def __init__(self, radio, name="node1"):
        self.radio = radio
        self.name = name
        self.reader = None
        self.writer = None
        self.events = []
        self._id = 0

    async def open(self, hello=True):
        self.reader, self.writer = await asyncio.open_connection(
            self.radio.host, self.radio.tcp_port)
        if hello:
            r = await self.rpc("hello", hub=self.name)
            assert r["ok"], r
        return self

    async def rpc(self, op, timeout=5.0, **kv):
        self._id += 1
        rid = self._id
        self.writer.write((json.dumps({"id": rid, "op": op, **kv}) + "\n").encode())
        await self.writer.drain()
        while True:
            line = await asyncio.wait_for(self.reader.readline(), timeout)
            assert line, f"radio closed the connection during {op}"
            msg = json.loads(line)
            if msg.get("id") == rid:
                return msg
            self.events.append(msg)

    async def drain_events(self, wait=1.4):
        """Read whatever the server pushes for a moment."""
        end = asyncio.get_running_loop().time() + wait
        while True:
            left = end - asyncio.get_running_loop().time()
            if left <= 0:
                return self.events
            try:
                line = await asyncio.wait_for(self.reader.readline(), left)
            except asyncio.TimeoutError:
                return self.events
            if not line:
                return self.events
            self.events.append(json.loads(line))

    async def close(self):
        if self.writer:
            self.writer.close()
            with contextlib.suppress(Exception):
                await self.writer.wait_closed()


@contextlib.asynccontextmanager
async def radio_fleet(fleet=None, quirks=True):
    r = Radio(fleet or FLEET, tcp_port=0, http_port=0, quirks=quirks)
    await r.start()
    try:
        yield r
    finally:
        await r.stop()


async def http_post(radio, path, body):
    async with aiohttp.ClientSession() as s:
        async with s.post(radio.http_url + path, json=body) as res:
            return res.status, await json_or_text(res)


async def http_get(radio, path):
    async with aiohttp.ClientSession() as s:
        async with s.get(radio.http_url + path) as res:
            return res.status, await json_or_text(res)


async def http_delete(radio, path):
    async with aiohttp.ClientSession() as s:
        async with s.delete(radio.http_url + path) as res:
            return res.status, await json_or_text(res)


async def json_or_text(res):
    text = await res.text()
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        return {"text": text}


# ---------------------------------------------------------------- wire protocol
def test_hello_then_unknown_op():
    async def run():
        async with radio_fleet() as radio:
            c = await Client(radio).open()
            r = await c.rpc("teleport", addr=A)
            assert r["ok"] is False and r["err"] == "bad_request"
            await c.close()
    asyncio.run(run())


def test_ops_before_hello_are_refused():
    async def run():
        async with radio_fleet() as radio:
            c = await Client(radio).open(hello=False)
            r = await c.rpc("connect", addr=A)
            assert r["ok"] is False and r["err"] == "bad_request"
            await c.close()
    asyncio.run(run())


def test_connect_bond_mtu_read_write_disconnect():
    async def run():
        async with radio_fleet() as radio:
            c = await Client(radio).open()
            assert (await c.rpc("bond", addr=A, pin="0000"))["err"] == "bad_pin"
            assert (await c.rpc("bond", addr=A, pin="1234"))["ok"]

            r = await c.rpc("connect", addr=A)
            assert r["ok"] and r["mtu"] == 23

            # quirks: schedule read (31 bytes) truncated to mtu-1 and a 31-byte write refused
            r = await c.rpc("read", addr=A, uuid=cu(0x1002))
            assert r["ok"] and len(bytes.fromhex(r["value"])) == 22
            cmd = [1, 3, 0] + [3, 0, 3, 1, 7, 0] * 4 + [0, 0, 0, 0]
            r = await c.rpc("write", addr=A, uuid=cu(0x1002), value=bytes(cmd).hex())
            assert r["ok"] is False and r["err"] == "gatt_133"

            r = await c.rpc("request_mtu", addr=A, mtu=247)
            assert r["ok"] and r["mtu"] == 247
            r = await c.rpc("write", addr=A, uuid=cu(0x1002), value=bytes(cmd).hex())
            assert r["ok"], r
            r = await c.rpc("read", addr=A, uuid=cu(0x1002))
            assert len(bytes.fromhex(r["value"])) == 31

            # model semantics survive the wire: manual preset, then target
            assert (await c.rpc("write", addr=A, uuid=cu(0x1001), value="0200000000"))["ok"]
            r = await c.rpc("read", addr=A, uuid=cu(0x1023))
            assert bytes.fromhex(r["value"])[0] == 21
            assert (await c.rpc("write", addr=A, uuid=cu(0x1023), value="1600"))["ok"]
            r = await c.rpc("read", addr=A, uuid=cu(0x1023))
            assert bytes.fromhex(r["value"])[0] == 22

            assert (await c.rpc("disconnect", addr=A))["ok"]
            assert radio.heaters[A].peripheral.advertising
            await c.close()
    asyncio.run(run())


def test_unknown_heater_and_characteristic():
    async def run():
        async with radio_fleet() as radio:
            c = await Client(radio).open()
            assert (await c.rpc("connect", addr="nope"))["err"] == "not_found"
            assert (await c.rpc("connect", addr=A))["ok"]
            r = await c.rpc("read", addr=A, uuid="00060000-f8ce-11e4-abf4-0002a5d5c51b")
            assert r["ok"] is False and r["err"] == "not_found"
            assert (await c.rpc("read", addr=A, uuid=cu(0x1023))).get("value") == "1200"  # eco 18"
            await c.close()
    asyncio.run(run())


def test_second_hub_gets_busy_and_never_two_connections():
    async def run():
        async with radio_fleet() as radio:
            one = await Client(radio, "node1").open()
            two = await Client(radio, "node2").open()
            assert (await one.rpc("connect", addr=A))["ok"]
            r = await two.rpc("connect", addr=A)
            assert r["ok"] is False and r["err"] == "busy"
            r = await two.rpc("read", addr=A, uuid=cu(0x1023))
            assert r["err"] == "disconnected"
            assert radio.heaters[A].peripheral.connection == "node1"
            await one.rpc("disconnect", addr=A)
            assert (await two.rpc("connect", addr=A))["ok"]
            assert radio.violations == []
            await one.close()
            await two.close()
    asyncio.run(run())


def test_out_of_range_from_rssi_matrix():
    async def run():
        async with radio_fleet() as radio:
            c = await Client(radio).open()
            await http_post(radio, "/rssi", {"hub": "node1", "addr": A, "dbm": None})
            r = await c.rpc("connect", addr=A)
            assert r["ok"] is False and r["err"] == "out_of_range"
            await http_post(radio, "/rssi", {"hub": "node1", "addr": A, "dbm": -70})
            assert (await c.rpc("connect", addr=A))["ok"]
            # the heater walks out of range mid-link: the link drops and the hub is told
            await http_post(radio, "/rssi", {"hub": "node1", "addr": A, "dbm": None})
            evs = await c.drain_events(0.6)
            assert {"ev": "disconnected", "addr": A, "reason": "out_of_range"} in evs
            assert radio.heaters[A].peripheral.advertising
            await c.close()
    asyncio.run(run())


def test_drop_after_write_delivers_the_write_then_drops():
    async def run():
        async with radio_fleet() as radio:
            c = await Client(radio).open()
            assert (await c.rpc("connect", addr=A))["ok"]
            await http_post(radio, "/fault", {"kind": "drop_after_write", "addr": A, "prob": 1})
            r = await c.rpc("write", addr=A, uuid=cu(0x1001), value="0200000000")
            assert r["ok"], r  # the ATT write completed, the link died after it
            evs = await c.drain_events(0.6)
            assert any(e.get("ev") == "disconnected" for e in evs), evs
            assert radio.heaters[A].peripheral.advertising
            # the model still holds the write
            assert radio.heaters[A].heater.read(0x1001)[0] == 2
            # second attempt succeeds (fault was consumed)
            assert (await c.rpc("connect", addr=A))["ok"]
            assert (await c.rpc("write", addr=A, uuid=cu(0x1001), value="0300000000"))["ok"]
            await c.close()
    asyncio.run(run())


def test_faults_fail_connect_hang_connect_busy_latency():
    async def run():
        async with radio_fleet() as radio:
            c = await Client(radio).open()
            await http_post(radio, "/fault", {"kind": "fail_connect", "addr": A, "count": 1})
            r = await c.rpc("connect", addr=A)
            assert r["ok"] is False and r["err"] == "gatt_133"
            assert (await c.rpc("connect", addr=A))["ok"]
            await c.rpc("disconnect", addr=A)

            await http_post(radio, "/fault", {"kind": "busy", "addr": A, "count": 1})
            assert (await c.rpc("connect", addr=A))["err"] == "busy"
            assert (await c.rpc("connect", addr=A))["ok"]
            await c.rpc("disconnect", addr=A)

            await http_post(radio, "/fault", {"kind": "hang_connect", "addr": A, "ms": 120})
            t0 = asyncio.get_running_loop().time()
            r = await c.rpc("connect", addr=A)
            assert r["ok"] is False and r["err"] == "timeout"
            assert asyncio.get_running_loop().time() - t0 >= 0.1
            await http_delete(radio, "/faults")

            await http_post(radio, "/fault", {"kind": "latency", "addr": A, "ms": 80})
            t0 = asyncio.get_running_loop().time()
            assert (await c.rpc("connect", addr=A))["ok"]
            assert asyncio.get_running_loop().time() - t0 >= 0.07
            await http_delete(radio, "/faults")
            await c.close()
    asyncio.run(run())


def test_scan_emits_ads_per_visible_advertising_heater():
    async def run():
        async with radio_fleet() as radio:
            c = await Client(radio).open()
            await http_post(radio, "/rssi", {"hub": "node1", "addr": B, "dbm": -55})
            await http_post(radio, "/rssi", {"hub": "node1", "addr": A, "dbm": -80})
            await http_post(radio, "/fault", {"kind": "no_adv", "addr": B, "hub": "node1"})
            assert (await c.rpc("scan_start", addrs=[A, B]))["ok"]
            evs = await c.drain_events(1.4)
            advs = [e for e in evs if e.get("ev") == "adv"]
            assert any(e["addr"] == A and e["rssi"] == -80 for e in advs), advs
            assert not any(e["addr"] == B for e in advs), advs  # no_adv fault
            # while connected the heater stops advertising
            c.events.clear()
            assert (await c.rpc("connect", addr=A))["ok"]
            evs = await c.drain_events(1.4)
            assert not [e for e in evs if e.get("ev") == "adv"]
            assert (await c.rpc("scan_stop", addrs=[]))["ok"]
            await c.close()
    asyncio.run(run())


# ---------------------------------------------------------------- control API
def test_state_ops_log_and_heater_overrides():
    async def run():
        async with radio_fleet() as radio:
            c = await Client(radio).open()
            assert (await c.rpc("connect", addr=A))["ok"]
            assert (await c.rpc("bond", addr=A, pin="1234"))["ok"]
            assert (await c.rpc("read", addr=A, uuid=cu(0x1023)))["ok"]

            status, st = await http_get(radio, "/state")
            assert status == 200
            heater = {h["addr"]: h for h in st["heaters"]}[A]
            assert heater["label"] == "Living room"
            assert heater["connected_hub"] == "node1"
            assert heater["advertising"] is False
            assert st["hubs"]["node1"]["connected"] == [A]
            assert st["violations"] == []

            status, ops = await http_get(radio, "/ops")
            assert status == 200 and len(ops["ops"]) >= 3
            kinds = [o["op"] for o in ops["ops"]]
            assert "connect" in kinds and "write" not in kinds
            assert all("ts" in o and "ms" in o and "result" in o for o in ops["ops"])
            since = ops["ops"][-1]["ts"]
            _, none_new = await http_get(radio, f"/ops?since={since}")
            assert none_new["ops"] == []

            status, body = await http_post(radio, f"/heater/{A}",
                                          {"target": 25, "mode": "manual", "room": 14.0})
            assert status == 200
            assert body["heater"]["target"] == 25
            assert body["heater"]["mode_id"] == 2
            assert (await c.rpc("read", addr=A, uuid=cu(0x1023))).get("value") == "1900"
            await c.close()
    asyncio.run(run())


def test_replace_fleet_and_clear_faults():
    async def run():
        async with radio_fleet() as radio:
            f = await http_post(radio, "/fault", {"kind": "no_adv"}) 
            assert f[1]["ok"]
            await http_post(radio, "/heaters", [{"addr": "11:22:33:44:55:66", "label": "Only"}])
            _, st = await http_get(radio, "/state")
            assert [h["label"] for h in st["heaters"]] == ["Only"]
            fid = st["faults"][0]["id"]
            _, del1 = await http_delete(radio, f"/fault/{fid}")
            assert del1["removed"] == 1
            await http_post(radio, "/fault", {"kind": "latency", "ms": 10})
            _, cleared = await http_delete(radio, "/faults")
            assert cleared["ok"]
            _, st = await http_get(radio, "/state")
            assert st["faults"] == []
            # unknown fault kind is rejected
            status, _ = await http_post(radio, "/fault", {"kind": "meteor"})
            assert status == 400
    asyncio.run(run())


def test_physics_ticks_and_time_scale():
    async def run():
        async with radio_fleet() as radio:
            _, st = await http_get(radio, "/state")
            heater = {h["addr"]: h for h in st["heaters"]}[A]
            assert heater["room"] == pytest.approx(18.0)
            await http_post(radio, f"/heater/{A}", {"time_scale": 500, "target": 24, "mode": "manual"})
            await asyncio.sleep(2.2)
            _, st = await http_get(radio, "/state")
            heater = {h["addr"]: h for h in st["heaters"]}[A]
            assert heater["room"] > 18.5, heater
            assert heater["heating"] is True
    asyncio.run(run())


def test_hub_disconnect_releases_links():
    async def run():
        async with radio_fleet() as radio:
            c = await Client(radio).open()
            assert (await c.rpc("connect", addr=A))["ok"]
            assert (await c.rpc("connect", addr=B))["ok"]
            await c.close()
            await asyncio.sleep(0.2)
            assert radio.heaters[A].peripheral.advertising
            assert radio.heaters[B].peripheral.advertising
            assert radio.violations == []
            # another hub can take the link immediately afterwards
            two = await Client(radio, "node2").open()
            assert (await two.rpc("connect", addr=A))["ok"]
            await two.close()
    asyncio.run(run())


def test_malformed_json_does_not_kill_the_session():
    async def run():
        async with radio_fleet() as radio:
            c = await Client(radio).open()
            c.writer.write(b"{not json}\n")
            await c.writer.drain()
            line = await asyncio.wait_for(c.reader.readline(), 2)
            msg = json.loads(line)
            assert msg["ok"] is False and msg["err"] == "bad_request"
            r = await c.rpc("connect", addr=A)
            assert r["ok"]
            await c.close()
    asyncio.run(run())
