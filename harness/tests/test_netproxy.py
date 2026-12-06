"""Tests for harness/netproxy.py against a real local aiohttp server."""
import asyncio
import contextlib
import json
import time

import aiohttp
import pytest
from aiohttp import web

from harness.netproxy import Proxy


@contextlib.asynccontextmanager
async def echo_server(body_size=200):
    """A tiny HTTP target: /ping plus a body of a chosen size."""
    async def ping(request):
        return web.json_response({"ok": True, "path": request.path})

    async def blob(request):
        return web.Response(body=b"x" * body_size, content_type="application/octet-stream")

    app = web.Application()
    app.router.add_get("/ping", ping)
    app.router.add_get("/blob", blob)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    port = site._server.sockets[0].getsockname()[1]
    try:
        yield port
    finally:
        await runner.cleanup()


async def get(url, timeout=3.0):
    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=timeout)) as s:
        async with s.get(url) as res:
            return res.status, await res.text()


async def post(proxy, path, body):
    async with aiohttp.ClientSession() as s:
        async with s.post(proxy.http_url + path, json=body) as res:
            text = await res.text()
            return res.status, json.loads(text) if text.startswith("{") else {"text": text}


async def get_json(proxy, path):
    async with aiohttp.ClientSession() as s:
        async with s.get(proxy.http_url + path) as res:
            return json.loads(await res.text())


async def make(echo_port, fault=None):
    proxy = Proxy(http_port=0)
    await proxy.start()
    route = await proxy.add_route("hub", 0, "127.0.0.1", echo_port)
    if fault:
        await proxy.set_fault("hub", fault)
    return proxy, route


def test_forwards_plain_http():
    async def run():
        async with echo_server() as echo_port:
            proxy, route = await make(echo_port)
            try:
                status, body = await get(f"http://127.0.0.1:{route.listen_port}/ping")
                assert status == 200 and json.loads(body)["ok"] is True
                assert route.conns == 1
            finally:
                await proxy.stop()
    asyncio.run(run())


def test_down_refuses_then_recovers():
    async def run():
        async with echo_server() as echo_port:
            proxy, route = await make(echo_port)
            try:
                assert (await get(f"http://127.0.0.1:{route.listen_port}/ping"))[0] == 200
                status, body = await post(proxy, "/route/hub/fault", {"kind": "down"})
                assert status == 200 and body["route"]["fault"]["kind"] == "down"
                with pytest.raises(aiohttp.ClientConnectorError):
                    await get(f"http://127.0.0.1:{route.listen_port}/ping")
                status, body = await post(proxy, "/route/hub/fault", {"kind": "latency", "ms": 1})
                assert (await get(f"http://127.0.0.1:{route.listen_port}/ping"))[0] == 200
            finally:
                await proxy.stop()
    asyncio.run(run())


def test_reset_closes_immediately():
    async def run():
        async with echo_server() as echo_port:
            proxy, route = await make(echo_port, {"kind": "reset"})
            try:
                with pytest.raises((aiohttp.ServerDisconnectedError, aiohttp.ClientOSError)):
                    await get(f"http://127.0.0.1:{route.listen_port}/ping")
            finally:
                await proxy.stop()
    asyncio.run(run())


def test_blackhole_times_out():
    async def run():
        async with echo_server() as echo_port:
            proxy, route = await make(echo_port, {"kind": "blackhole"})
            try:
                t0 = time.monotonic()
                with pytest.raises(asyncio.TimeoutError):
                    await get(f"http://127.0.0.1:{route.listen_port}/ping", timeout=0.6)
                assert time.monotonic() - t0 >= 0.5
            finally:
                await proxy.stop()
    asyncio.run(run())


def test_latency_slows_the_path():
    async def run():
        async with echo_server() as echo_port:
            proxy, route = await make(echo_port, {"kind": "latency", "ms": 250})
            try:
                t0 = time.monotonic()
                assert (await get(f"http://127.0.0.1:{route.listen_port}/ping", timeout=5))[0] == 200
                assert time.monotonic() - t0 >= 0.2
            finally:
                await proxy.stop()
    asyncio.run(run())


def test_cut_after_bytes_truncates():
    async def run():
        async with echo_server(body_size=4000) as echo_port:
            proxy, route = await make(echo_port, {"kind": "cut_after_bytes", "n": 200})
            try:
                with pytest.raises((aiohttp.ServerDisconnectedError, aiohttp.ClientPayloadError,
                                    aiohttp.ClientOSError)):
                    await get(f"http://127.0.0.1:{route.listen_port}/blob", timeout=3)
                events = (await get_json(proxy, "/events"))["events"]
                assert any(e["kind"] == "cut" for e in events), events
            finally:
                await proxy.stop()
    asyncio.run(run())


def test_bandwidth_throttles():
    async def run():
        async with echo_server(body_size=4000) as echo_port:
            proxy, route = await make(echo_port, {"kind": "bandwidth", "kbps": 64})
            try:
                t0 = time.monotonic()
                status, body = await get(f"http://127.0.0.1:{route.listen_port}/blob", timeout=5)
                elapsed = time.monotonic() - t0
                assert status == 200 and len(body) == 4000
                # 4 kB at 64 kbit/s is ~0.5 s of transfer, so this must be clearly not instant
                assert elapsed >= 0.3, elapsed
            finally:
                await proxy.stop()
    asyncio.run(run())


def test_flap_cycles_the_listener():
    async def run():
        async with echo_server() as echo_port:
            proxy, route = await make(echo_port)
            try:
                assert (await get(f"http://127.0.0.1:{route.listen_port}/ping"))[0] == 200
                await post(proxy, "/route/hub/fault", {"kind": "flap", "up_ms": 400, "down_ms": 300})
                await asyncio.sleep(0.1)
                with pytest.raises(aiohttp.ClientConnectorError):
                    await get(f"http://127.0.0.1:{route.listen_port}/ping")
                # comes back by itself within one up window
                ok = False
                for _ in range(12):
                    await asyncio.sleep(0.1)
                    try:
                        if (await get(f"http://127.0.0.1:{route.listen_port}/ping", timeout=1))[0] == 200:
                            ok = True
                            break
                    except (aiohttp.ClientConnectorError, asyncio.TimeoutError,
                            aiohttp.ClientOSError):
                        continue
                assert ok, "route never came back up"
                await post(proxy, "/route/hub/fault", {"kind": "latency", "ms": 0})
                assert (await get(f"http://127.0.0.1:{route.listen_port}/ping"))[0] == 200
            finally:
                await proxy.stop()
    asyncio.run(run())


def test_events_and_route_bookkeeping():
    async def run():
        async with echo_server() as echo_port:
            proxy, route = await make(echo_port)
            try:
                await get(f"http://127.0.0.1:{route.listen_port}/ping")
                await asyncio.sleep(0.1)
                events = (await get_json(proxy, "/events"))["events"]
                kinds = [e["kind"] for e in events]
                assert kinds.count("route") == 1 and "open" in kinds and "close" in kinds
                state = await get_json(proxy, "/routes")
                assert state["routes"][0]["name"] == "hub"
                assert state["routes"][0]["conns"] == 1
                assert state["routes"][0]["bytes_up"] > 0
                # unknown fault kind is rejected, unknown route is 404
                status, _ = await post(proxy, "/route/hub/fault", {"kind": "meteor"})
                assert status == 400
                status, _ = await post(proxy, "/route/nope/fault", {"kind": "down"})
                assert status == 404
            finally:
                await proxy.stop()
    asyncio.run(run())


def test_remove_route_closes_listener():
    async def run():
        async with echo_server() as echo_port:
            proxy, route = await make(echo_port)
            try:
                async with aiohttp.ClientSession() as s:
                    async with s.delete(proxy.http_url + "/route/hub") as res:
                        assert json.loads(await res.text())["ok"] is True
                with pytest.raises(aiohttp.ClientConnectorError):
                    await get(f"http://127.0.0.1:{route.listen_port}/ping")
            finally:
                await proxy.stop()
    asyncio.run(run())
