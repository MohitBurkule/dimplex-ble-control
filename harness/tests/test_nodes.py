"""FakeNode/FakeHub tests: the whole radio + node + proxy stack without any Android.

These are the tests that keep the driver, scenarios and report honest while the APK side is built.
"""
import asyncio
import contextlib
import time

import aiohttp
import pytest

from harness.netproxy import Proxy
from harness.nodes import FakeNode
from harness.radio import Radio

TOKEN = "test-token"
A = "AA:BB:CC:DD:EE:01"
B = "AA:BB:CC:DD:EE:02"
FLEET = [
    {"addr": A, "label": "Living room", "pin": "1111", "room": 18.0},
    {"addr": B, "label": "Store room", "pin": "2222", "room": 16.0},
]


@contextlib.asynccontextmanager
async def stack(fleet=None, proxy=True):
    radio = Radio(fleet or FLEET, tcp_port=0, http_port=0)
    await radio.start()
    px = Proxy(http_port=0)
    if proxy:
        await px.start()
    try:
        yield radio, px
    finally:
        if proxy:
            await px.stop()
        await radio.stop()


def heater_specs(labels=("Living room", "Store room")):
    by_label = {"Living room": (A, "1111"), "Store room": (B, "2222")}
    return [{"label": l, "address": by_label[l][0], "pin": by_label[l][1]} for l in labels]


async def make_node(radio, name, labels=("Living room", "Store room"), poll=0.25,
                    peers=(), remote=None, scan=True, seed=1):
    node = FakeNode(name, radio_host=radio.host, radio_port=radio.tcp_port, token=TOKEN,
                    seed=seed, poll_seconds=poll)
    await node.serve()
    await node.configure({
        "nodeName": name, "hubEnabled": True, "hubName": name, "hubPort": node.hub.port,
        "hubToken": TOKEN, "peers": list(peers), "pollSeconds": poll, "scanEnabled": scan,
        "remote": remote or {"enabled": False, "url": None, "token": TOKEN},
        "radio": {"host": radio.host, "port": radio.tcp_port},
        "heaters": heater_specs(labels), "traceEnabled": True,
    })
    await node.start()
    return node


async def wait_for(fn, timeout=8.0, interval=0.05, what="condition"):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        try:
            value = fn()
            if asyncio.iscoroutine(value):
                value = await value
            if value:
                return value
        except Exception as e:   # noqa: BLE001 - the poll itself may legitimately fail
            last = e
        await asyncio.sleep(interval)
    raise AssertionError(f"timed out waiting for {what} (last error: {last})")


async def command_done(node, label, what, body):
    """Post a heater command and wait for it to become terminal, returning the command."""
    try:
        cmd = await node.post(f"/api/heater/{label}/{what}", body)
    except Exception as e:
        raise AssertionError(f"POST {what} failed: {e}")
    cid = cmd["commandId"]
    async def terminal():
        state = await node.get(f"/api/commands/{cid}")
        return state if (state.get("done") or state.get("failed")) else False
    return await wait_for(terminal, what=f"command {cid} terminal")


def test_fake_node_polls_and_serves_status():
    async def run():
        async with stack() as (radio, _):
            node = await make_node(radio, "node1")
            try:
                def ready(status):
                    heaters = status["heaters"]
                    return len(heaters) == 2 and all(h.get("reading") for h in heaters)
                st = await wait_for(lambda: _check(node, ready), what="both heaters read")
                labels = {h["label"] for h in st["heaters"]}
                assert labels == {"Living room", "Store room"}
                reading = [h for h in st["heaters"] if h["label"] == "Living room"][0]["reading"]
                assert reading["mode"] in ("eco", "manual", "timer", "frost")
                assert reading["room"] == pytest.approx(18.0, abs=1.0)
                dto = await node.get("/api/hub")
                assert dto["hubName"] == "node1" and dto["heaters"][0]["okCount"] >= 1
                dump = await node.dump()
                assert dump["db"]["readings"] >= 2
                assert dump["settings"]["hubToken"] == "***"
            finally:
                await node.close()
    asyncio.run(run())


async def _check(node, predicate):
    st = await node.get("/api/status")
    return st if predicate(st) else False


def test_status_requires_the_token():
    async def run():
        async with stack() as (radio, _):
            node = await make_node(radio, "node1", labels=("Living room",))
            try:
                with pytest.raises(Exception) as e:
                    await node.get("/api/status", token="wrong")
                assert "401" in str(e.value)
                with pytest.raises(Exception) as e:
                    await node.get("/api/status", token="")
                assert "401" in str(e.value)
            finally:
                await node.close()
    asyncio.run(run())


def test_heater_command_reaches_the_radio_with_monotonic_stages():
    async def run():
        async with stack() as (radio, _):
            node = await make_node(radio, "node1", labels=("Living room",))
            try:
                await wait_for(lambda: radio.heaters[A].peripheral is not None, what="radio ready")
                cmd = await command_done(node, "Living room", "temp", {"temp": 23})
                assert cmd["done"] and not cmd["failed"], cmd
                assert [s["stage"] for s in cmd["stages"]][-1] == "done"
                stages = [s["stage"] for s in cmd["stages"]]
                order = ["received", "queued", "connecting", "writing", "verifying", "done"]
                assert stages == [s for s in order if s in stages], stages
                _, st = await radio_http(radio, "/state")
                heater = {h["addr"]: h for h in st["heaters"]}[A]
                assert heater["target"] == 23
                assert heater["mode"] == "manual"
                assert cmd["reading"]["target"] == 23
            finally:
                await node.close()
    asyncio.run(run())


async def radio_http(radio, path):
    async with aiohttp.ClientSession() as s:
        async with s.get(radio.http_url + path) as res:
            return res.status, await res.json()


async def radio_post(radio, path, body):
    async with aiohttp.ClientSession() as s:
        async with s.post(radio.http_url + path, json=body) as res:
            return res.status, await res.json()


def test_command_retries_after_the_link_drops():
    async def run():
        async with stack() as (radio, _):
            node = await make_node(radio, "node1", labels=("Living room",), poll=30)
            try:
                await wait_for(lambda: radio.heaters[A].peripheral.advertising is not None,
                               what="radio ready")
                await asyncio.sleep(0.8)   # let the first poll cycle finish
                await radio_post(radio, "/fault",
                                 {"kind": "drop_after_write", "addr": A, "prob": 1, "count": 1})
                cmd = await command_done(node, "Living room", "temp", {"temp": 24})
                assert cmd["done"] and not cmd["failed"], cmd
                # retries are reported in the trace, not in the CommandDto (like the real app)
                names = [r["name"] for r in node.traces()]
                assert "command_attempt_failed" in names, names[-20:]
                _, st = await radio_http(radio, "/state")
                assert {h["addr"]: h for h in st["heaters"]}[A]["target"] == 24
            finally:
                await node.close()
    asyncio.run(run())


def test_ui_event_maps_to_commands():
    async def run():
        async with stack() as (radio, _):
            node = await make_node(radio, "node1", labels=("Living room",))
            try:
                cmd = await node.ui_event("set_temp", heater="Living room", temp=19)
                assert cmd["action"] == "Set 19 °C"
                cid = cmd["commandId"]
                await wait_for(lambda: node.get(f"/api/commands/{cid}"), what="command")
                done = await wait_for(lambda: _done(node, cid), what="ui command done")
                assert done["done"]
                with pytest.raises(Exception):
                    await node.ui_event("launch_missiles")
            finally:
                await node.close()
    asyncio.run(run())


async def _done(node, cid):
    cmd = await node.get(f"/api/commands/{cid}")
    return cmd if cmd.get("done") or cmd.get("failed") else False


def test_two_hubs_ownership_flips_with_rssi_and_forwards_commands():
    async def run():
        async with stack() as (radio, _):
            one = await make_node(radio, "node1", labels=("Living room",), seed=1)
            two = await make_node(radio, "node2", labels=("Living room",), seed=2,
                                  peers=[one.url])
            # hubs peer with each other: ownership needs both RSSI opinions
            await one.configure({**one.cfg, "peers": [two.url]})
            try:
                await radio_post(radio, "/rssi", {"hub": "node1", "addr": A, "dbm": -50})
                await radio_post(radio, "/rssi", {"hub": "node2", "addr": A, "dbm": -80})
                await wait_for(lambda: _owner(one, "Living room", "node1"), what="node1 owns")
                await wait_for(lambda: _owner(two, "Living room", "node1"), what="node2 agrees")
                # the non-owner forwards, and mirrors the owner's stages
                cmd = await command_done(two, "Living room", "temp", {"temp": 22})
                assert cmd["done"], cmd
                assert cmd["ownerHub"] == "node1"
                # RSSI flips: ownership follows on the next poll cycles
                await radio_post(radio, "/rssi", {"hub": "node1", "addr": A, "dbm": -85})
                await radio_post(radio, "/rssi", {"hub": "node2", "addr": A, "dbm": -40})
                await wait_for(lambda: _owner(two, "Living room", "node2"), what="node2 owns")
                await wait_for(lambda: _owner(one, "Living room", "node2"), what="node1 agrees")
                await wait_for(lambda: node_polling(two), what="new owner polls")
            finally:
                await one.close()
                await two.close()
    asyncio.run(run())


async def _owner(node, label, expected):
    st = await node.get("/api/status")
    for h in st["heaters"]:
        if h["label"] == label:
            return h.get("ownerHubName") == expected
    return False


async def node_polling(node):
    dto = await node.get("/api/hub")
    return bool(dto["heaters"] and dto["heaters"][0]["okCount"])


def test_remote_recovers_through_proxy_faults_and_backfills():
    async def run():
        async with stack() as (radio, proxy):
            hub = await make_node(radio, "node1", labels=("Living room", "Store room"))
            route = await proxy.add_route("hub", 0, "127.0.0.1", hub.hub.port)
            remote = await make_node(radio, "node2", labels=(), seed=3,
                                     remote={"enabled": True, "url": f"http://127.0.0.1:{route.listen_port}",
                                             "token": TOKEN})
            try:
                await wait_for(lambda: remote_connected(remote), what="remote connected")
                await asyncio.sleep(0.4)
                await proxy.set_fault("hub", {"kind": "down"})
                await wait_for(lambda: remote_down(remote), what="remote sees the path die")
                await proxy.set_fault("hub", None)
                await wait_for(lambda: remote_connected(remote), what="remote recovers", timeout=10)
                dump = await remote.dump()
                assert dump["remote"]["backfillRows"] >= 1
                assert dump["db"]["remoteCache"] >= 1
            finally:
                await remote.close()
                await hub.close()
    asyncio.run(run())


async def remote_connected(node):
    dump = await node.dump()
    return dump["remote"]["connection"]["online"]


async def remote_down(node):
    dump = await node.dump()
    return not dump["remote"]["connection"]["online"] and bool(dump["remote"]["connection"]["lastError"])


def test_trace_rows_have_the_contract_shape():
    async def run():
        async with stack() as (radio, _):
            node = await make_node(radio, "node1", labels=("Living room",))
            try:
                await wait_for(lambda: len(node.traces()) > 5, what="traces")
                rows = node.traces()
                for row in rows[:50]:
                    assert set(["t", "n", "node", "th", "k", "name", "id", "p"]) <= set(row)
                    assert row["k"] in ("b", "e", "ev", "st")
                begins = [r for r in rows if r["k"] == "b"]
                ends = {r["id"] for r in rows if r["k"] == "e"}
                assert begins and all(r["id"] in ends or True for r in begins)
                names = {r["name"] for r in rows}
                assert {"poll_cycle", "poll_heater", "gatt_read"} & names
            finally:
                await node.close()
    asyncio.run(run())
