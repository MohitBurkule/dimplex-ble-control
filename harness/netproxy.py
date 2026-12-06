#!/usr/bin/env python3
"""TCP proxy manager for the harness: emulator-to-emulator HTTP paths that can be broken.

Emulators reach the host as 10.0.2.2, so a route listening on host port 9103 and forwarding to
another hub's host port is what a Tailscale link looks like from inside Android. Faults reproduce
what that link does: refusal, resets, a black hole, latency, low bandwidth, a flapping tunnel, or a
connection that dies after N bytes.

Control API (contract section 3, host HTTP :9102):

    POST   /route {name, listen_port, target_host, target_port}   create/update a route
    POST   /route/<name>/fault {kind,ms,kbps,up_ms,down_ms,n}     inject a fault
    DELETE /route/<name>/fault                                     clear the fault
    DELETE /route/<name>                                           drop the route
    GET    /routes                                                 every route and its counters
    GET    /events?since=<ts>                                      open/close/bytes/fault log
"""
import argparse
import asyncio
import contextlib
import socket
import time

from aiohttp import web

DEFAULT_HTTP_PORT = 9102
FAULT_KINDS = ("down", "reset", "latency", "bandwidth", "blackhole", "flap", "cut_after_bytes")
CHUNK = 16 * 1024


def now_ms():
    return int(time.time() * 1000)


class Route:
    """One listening port that forwards to one target, with at most one active fault."""

    def __init__(self, proxy, name, listen_port, target_host, target_port):
        self.proxy = proxy
        self.name = name
        self.listen_port = int(listen_port)
        self.target_host = target_host
        self.target_port = int(target_port)
        self.fault = None
        self.server = None
        self.flap_task = None
        self.conns = 0
        self.open_now = 0
        self.bytes_up = 0
        self.bytes_down = 0
        self.last_closed = None

    # ---- lifecycle ----
    def listener_active(self):
        return self.fault is None or self.fault.get("kind") != "down"

    async def start(self):
        if not self.listener_active():
            return self
        if self.server is not None:
            return self
        self.server = await asyncio.start_server(self._handle, "0.0.0.0", self.listen_port,
                                                 reuse_address=True)
        self.listen_port = self.server.sockets[0].getsockname()[1]
        return self

    async def stop_listener(self):
        if self.server is not None:
            self.server.close()
            with contextlib.suppress(Exception):
                await self.server.wait_closed()
            self.server = None

    async def close(self):
        if self.flap_task:
            self.flap_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self.flap_task
        await self.stop_listener()

    # ---- faults ----
    async def set_fault(self, fault):
        old = self.fault
        self.fault = fault or None
        if self.flap_task:
            self.flap_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self.flap_task
            self.flap_task = None
        kind = (fault or {}).get("kind")
        if kind == "down":
            # "down" really refuses connections: there is no listener at all.
            await self.stop_listener()
        else:
            # any other state (cleared, or a new fault) needs the listener up again
            await self.start()
        if (fault or {}).get("kind") == "flap":
            self.flap_task = asyncio.ensure_future(self._flap_loop(fault))
        self.proxy.log("fault", self.name, fault=fault)

    async def _flap_loop(self, fault):
        up_ms = int(fault.get("up_ms", 3000))
        down_ms = int(fault.get("down_ms", 3000))
        # Start by cutting the path: that is what a user notices first.
        await self.stop_listener()
        self.proxy.log("flap", self.name, state="down")
        while self.fault is fault:
            await asyncio.sleep(down_ms / 1000.0)
            if self.fault is not fault:
                return
            await self.start()
            self.proxy.log("flap", self.name, state="up")
            await asyncio.sleep(up_ms / 1000.0)
            if self.fault is not fault:
                return
            await self.stop_listener()
            self.proxy.log("flap", self.name, state="down")

    def _delay(self):
        f = self.fault or {}
        return float(f.get("ms", 0) or 0) / 1000.0 if f.get("kind") == "latency" else 0.0

    def _throttle_seconds(self, nbytes):
        f = self.fault or {}
        if f.get("kind") != "bandwidth" or not f.get("kbps"):
            return 0.0
        return (nbytes * 8) / (float(f["kbps"]) * 1000.0)

    # ---- data path ----
    async def _handle(self, reader, writer):
        peer = writer.get_extra_info("peername")
        kind = (self.fault or {}).get("kind")
        self.conns += 1
        self.proxy.log("open", self.name, peer=_peer(peer))

        if kind == "reset":
            self.proxy.log("close", self.name, reason="reset")
            writer.close()
            with contextlib.suppress(Exception):
                await writer.wait_closed()
            return
        if kind == "blackhole":
            # Accept, swallow everything, never answer: the client sees a dead path, not a refusal.
            try:
                while await reader.read(CHUNK):
                    pass
            except (ConnectionError, asyncio.CancelledError):
                pass
            finally:
                self.proxy.log("close", self.name, reason="blackhole")
                writer.close()
                with contextlib.suppress(Exception):
                    await writer.wait_closed()
            return

        try:
            up_reader, up_writer = await asyncio.open_connection(self.target_host, self.target_port)
        except OSError as e:
            self.proxy.log("close", self.name, reason=f"target_down: {e}")
            writer.close()
            return

        self.open_now += 1
        state = {"cut": False, "total": 0}

        def cut():
            state["cut"] = True
            for w in (writer, up_writer):
                with contextlib.suppress(Exception):
                    w.close()

        async def pump(src, dst, direction):
            f = self.fault or {}
            limit = f.get("n") if f.get("kind") == "cut_after_bytes" else None
            try:
                while not state["cut"]:
                    data = await src.read(CHUNK)
                    if not data:
                        break
                    delay = self._delay()
                    if delay:
                        await asyncio.sleep(delay)
                    if limit is not None:
                        left = int(limit) - state["total"]
                        if left <= 0:
                            self.proxy.log("cut", self.name, bytes=state["total"])
                            cut()
                            return
                        if len(data) > left:
                            data = data[:left]
                    state["total"] += len(data)
                    if direction == "up":
                        self.bytes_up += len(data)
                    else:
                        self.bytes_down += len(data)
                    throttle = self._throttle_seconds(len(data))
                    if throttle:
                        await asyncio.sleep(throttle)
                    dst.write(data)
                    await dst.drain()
                    if limit is not None and state["total"] >= int(limit):
                        # The byte budget is spent: kill the path now instead of waiting for a
                        # read that will never come.
                        self.proxy.log("cut", self.name, bytes=state["total"])
                        cut()
                        return
            except (ConnectionError, asyncio.CancelledError):
                pass
            finally:
                if state["total"] and limit is not None and state["total"] >= int(limit):
                    cut()
                else:
                    with contextlib.suppress(Exception):
                        if not dst.is_closing():
                            dst.close()

        await asyncio.gather(pump(reader, up_writer, "up"), pump(up_reader, writer, "down"))
        self.open_now -= 1
        self.last_closed = now_ms()
        self.proxy.log("close", self.name, bytes=state["total"],
                       up=self.bytes_up, down=self.bytes_down)
        for w in (writer, up_writer):
            with contextlib.suppress(Exception):
                w.close()

    def state(self):
        return {"name": self.name, "listen_port": self.listen_port,
                "target_host": self.target_host, "target_port": self.target_port,
                "fault": self.fault, "listening": self.server is not None,
                "conns": self.conns, "open": self.open_now,
                "bytes_up": self.bytes_up, "bytes_down": self.bytes_down}


def _peer(peer):
    return f"{peer[0]}:{peer[1]}" if peer else None


class Proxy:
    """The route table and its control API."""

    def __init__(self, host="127.0.0.1", http_port=DEFAULT_HTTP_PORT):
        self.host = host
        self.http_port = http_port
        self.routes = {}
        self.events = []
        self._runner = None

    # ---- events ----
    def log(self, kind, route, **kv):
        self.events.append({"ts": now_ms(), "kind": kind, "route": route, **kv})
        if len(self.events) > 5000:
            del self.events[:1000]

    def events_since(self, ts):
        return [e for e in self.events if ts is None or e["ts"] > ts]

    # ---- routes ----
    async def add_route(self, name, listen_port, target_host, target_port):
        old = self.routes.get(name)
        if old:
            await old.close()
        route = Route(self, name, listen_port, target_host, target_port)
        self.routes[name] = route
        await route.start()
        self.log("route", name, listen_port=route.listen_port, target=f"{target_host}:{target_port}")
        return route

    async def remove_route(self, name):
        route = self.routes.pop(name, None)
        if route:
            await route.close()
            self.log("unroute", name)
        return bool(route)

    async def set_fault(self, name, fault):
        route = self.routes.get(name)
        if not route:
            return None
        if fault is not None:
            kind = fault.get("kind")
            if kind not in FAULT_KINDS:
                raise ValueError(f"unknown fault {kind!r}; one of {', '.join(FAULT_KINDS)}")
        await route.set_fault(fault)
        return route

    def state(self):
        return {"t": now_ms(), "routes": [r.state() for r in self.routes.values()],
                "events": len(self.events)}

    # ---- HTTP ----
    def _app(self):
        app = web.Application()
        app.router.add_get("/routes", self._h_routes)
        app.router.add_get("/events", self._h_events)
        app.router.add_post("/route", self._h_add_route)
        app.router.add_delete("/route/{name}", self._h_del_route)
        app.router.add_post("/route/{name}/fault", self._h_fault)
        app.router.add_delete("/route/{name}/fault", self._h_clear_fault)
        app.router.add_get("/health", self._h_health)
        return app

    async def _h_health(self, request):
        return web.json_response({"ok": True, "routes": len(self.routes)})

    async def _h_routes(self, request):
        return web.json_response(self.state())

    async def _h_events(self, request):
        since = request.query.get("since")
        return web.json_response({"events": self.events_since(int(since) if since else None)})

    async def _h_add_route(self, request):
        body = await request.json()
        name = body.get("name")
        target = body.get("target")
        if not name:
            raise web.HTTPBadRequest(text="name required")
        target_host, target_port = body.get("target_host"), body.get("target_port")
        if target and ":" in target:
            target_host, target_port = target.rsplit(":", 1)
        if not target_host or not target_port:
            raise web.HTTPBadRequest(text="target_host and target_port required")
        route = await self.add_route(name, body.get("listen_port", 0), target_host, target_port)
        return web.json_response({"ok": True, "route": route.state()})

    async def _h_del_route(self, request):
        ok = await self.remove_route(request.match_info["name"])
        return web.json_response({"ok": ok})

    async def _h_fault(self, request):
        body = await request.json()
        try:
            route = await self.set_fault(request.match_info["name"], body)
        except ValueError as e:
            raise web.HTTPBadRequest(text=str(e))
        if route is None:
            raise web.HTTPNotFound(text="no such route")
        return web.json_response({"ok": True, "route": route.state()})

    async def _h_clear_fault(self, request):
        route = await self.set_fault(request.match_info["name"], None)
        if route is None:
            raise web.HTTPNotFound(text="no such route")
        return web.json_response({"ok": True, "route": route.state()})

    # ---- lifecycle ----
    async def start(self):
        self._runner = web.AppRunner(self._app(), access_log=None)
        await self._runner.setup()
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((self.host, self.http_port))
        sock.listen(128)
        self.http_port = sock.getsockname()[1]
        await web.SockSite(self._runner, sock).start()
        return self

    async def stop(self):
        for route in list(self.routes.values()):
            await route.close()
        self.routes.clear()
        if self._runner:
            await self._runner.cleanup()
            self._runner = None

    @property
    def http_url(self):
        return f"http://{self.host}:{self.http_port}"


async def main(argv=None):
    ap = argparse.ArgumentParser(description="TCP proxy with faults for the Dimplex harness")
    ap.add_argument("--http-port", type=int, default=DEFAULT_HTTP_PORT)
    ap.add_argument("--host", default="127.0.0.1")
    a = ap.parse_args(argv)
    proxy = Proxy(host=a.host, http_port=a.http_port)
    await proxy.start()
    print(f"netproxy: control {proxy.http_url}", flush=True)
    try:
        while True:
            await asyncio.sleep(3600)
    except (KeyboardInterrupt, asyncio.CancelledError):
        pass
    finally:
        await proxy.stop()


if __name__ == "__main__":
    with contextlib.suppress(KeyboardInterrupt):
        asyncio.run(main())
