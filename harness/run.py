#!/usr/bin/env python3
"""Harness driver: bring up the radio, the proxy and the nodes, run a scenario, write the report.

    python harness/run.py basic_local --fake        # Python hubs, no emulator needed
    python harness/run.py all --fake --minutes 1
    python harness/run.py two_hubs_ownership        # real emulators + debug APK
    python harness/run.py --list

Everything a scenario sees goes through `RunContext`: nodes, the radio control API, the proxy,
seeded waits and assertions. Output lands in harness/out/<timestamp>-<scenario>/ with
timeline.jsonl, report.html and summary.json.
"""
import argparse
import asyncio
import contextlib
import json
import sys
import time
import traceback
from dataclasses import dataclass, field
from pathlib import Path

if __package__ in (None, ""):                      # `python harness/run.py ...`
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from harness import emulators as emu                       # noqa: E402
from harness import scenarios as scenario_registry          # noqa: E402
from harness.invariants import Checker, Issue                # noqa: E402
from harness.netproxy import Proxy                          # noqa: E402
from harness.nodes import (FakeNode, EmulatorNode, NodeError, ports_for,  # noqa: E402
                           DEVICE_HUB_PORT)
from harness.radio import Radio                              # noqa: E402
from harness.report import Timeline, now_ms                 # noqa: E402

TOKEN = "harness-token"
DEFAULT_FLEET_SPEC = [
    {"addr": "AA:BB:CC:DD:EE:01", "label": "Living room", "pin": "111111", "room": 18.0},
    {"addr": "AA:BB:CC:DD:EE:02", "label": "Store room", "pin": "222222", "room": 16.5},
    {"addr": "AA:BB:CC:DD:EE:03", "label": "Bedroom", "pin": "333333", "room": 17.0},
    {"addr": "AA:BB:CC:DD:EE:04", "label": "Hallway", "pin": "444444", "room": 15.0},
]


class WaitTimeout(AssertionError):
    """A scenario waited for something that never happened."""


@dataclass
class RunConfig:
    scenario: str
    fake: bool = False
    nodes: int | None = None
    seed: int = 0
    keep: bool = False
    minutes: float | None = None
    poll_seconds: float | None = None
    out_root: Path = field(default_factory=lambda: emu.ROOT / "harness/out")
    radio_tcp: int = 9100
    radio_http: int = 9101
    proxy_http: int = 9102
    avd: str = "node0"
    avd_clone: bool = True
    apk: Path = emu.APK_PATH
    fleet: list = field(default_factory=lambda: [dict(s) for s in DEFAULT_FLEET_SPEC])
    verbose: bool = False


class RunContext:
    """Everything a scenario is allowed to touch, plus the bookkeeping for the report."""

    def __init__(self, cfg: RunConfig, scenario, radio: Radio, proxy: Proxy):
        self.cfg = cfg
        self.scenario = scenario
        self.radio = radio
        self.proxy = proxy
        self.nodes = {}
        self.routes = {}            # node name -> proxy route
        self.token = TOKEN
        self.poll_seconds = scenario.poll_seconds
        self.expectations = scenario.expectations()
        self.snapshots = []
        self.states = []
        self.radio_ops = []
        self.proxy_events = []
        self.actions = []           # (t, name, kv) for the timeline
        self.issues = []
        self.faults_seen = set()      # (addr, kind) every radio fault this run injected
        self.fault_times = {}         # addr -> last ms a fault was injected on it
        self.traces_by_node = {}
        self.crashes_by_node = {}
        self.started_at = now_ms()
        self.finished = False
        self.minutes = None
        self.radio_state = {}
        self._trace_cursor = 0
        self._ops_cursor = 0
        self._proxy_cursor = 0

    # ------------------------------------------------------------------ lookup
    def node(self, name):
        node = self.nodes.get(name)
        if node is None:
            raise KeyError(f"no node {name!r}; have {sorted(self.nodes)}")
        return node

    @property
    def labels(self):
        return [h["label"] for h in self.cfg.fleet]

    @property
    def heaters(self):
        return list(self.cfg.fleet)

    def addr(self, label):
        for h in self.cfg.fleet:
            if h["label"] == label:
                return h["addr"]
        raise KeyError(f"no heater {label!r}")

    def heater_for(self, node, label):
        for h in (node.cfg or {}).get("heaters") or []:
            if h["label"] == label:
                return h
        raise KeyError(f"{getattr(node, 'name', node)} has no heater {label!r}")

    def route_url(self, name_or_node):
        """The route URL a *node* dials: inside an emulator the host is 10.0.2.2."""
        name = name_or_node if isinstance(name_or_node, str) else name_or_node.name
        host = "127.0.0.1" if self.cfg.fake else "10.0.2.2"
        return f"http://{host}:{self.routes[name].listen_port}"

    def host_route_url(self, name_or_node):
        """The same route as seen from the driver (the host itself)."""
        name = name_or_node if isinstance(name_or_node, str) else name_or_node.name
        return f"http://127.0.0.1:{self.routes[name].listen_port}"

    # ------------------------------------------------------------------ driver actions
    def action(self, name, **kv):
        self.actions.append((now_ms(), name, kv))
        if self.cfg.verbose:
            extra = " ".join(f"{k}={v}" for k, v in kv.items() if v is not None)
            print(f"  [{time.strftime('%H:%M:%S')}] {name} {extra}", flush=True)

    async def sleep(self, seconds, why=None):
        self.action("sleep", seconds=round(seconds, 2), why=why)
        await asyncio.sleep(seconds)

    async def wait_until(self, predicate, timeout=20.0, what="condition", interval=0.1):
        """Poll `predicate` (sync or async) until truthy; raise WaitTimeout with context."""
        self.action("wait_for", what=what, timeout=timeout)
        deadline = time.monotonic() + timeout
        last_error = None
        while time.monotonic() < deadline:
            try:
                value = predicate()
                if asyncio.iscoroutine(value):
                    value = await value
                if value:
                    return value
            except Exception as e:      # a transient HTTP/BLE failure is not the answer
                last_error = e
            await asyncio.sleep(interval)
        raise WaitTimeout(f"timed out after {timeout}s waiting for {what}"
                          + (f" (last error: {last_error})" if last_error else ""))

    async def assert_that(self, condition, detail, node=None, heater=None, severity="fail",
                          evidence=None):
        ok = condition() if callable(condition) else condition
        if asyncio.iscoroutine(ok):
            ok = await ok
        if not ok:
            self.record_issue("scenario", detail, node=node, heater=heater, severity=severity,
                              evidence=evidence)
        self.action("assert", detail=detail, ok=bool(ok), severity=None if ok else severity)
        return bool(ok)

    def record_issue(self, invariant, detail, node=None, heater=None, severity="fail",
                     evidence=None, t=None):
        issue = Issue(invariant=invariant, detail=detail, node=node, heater=heater,
                      severity=severity, evidence=evidence or {}, t=t or now_ms())
        self.issues.append(issue)
        self.action("issue", invariant=invariant, detail=detail, severity=severity)
        return issue

    # ------------------------------------------------------------------ radio control
    async def radio_get(self, path):
        import aiohttp
        async with aiohttp.ClientSession() as s:
            async with s.get(self.radio.http_url + path) as res:
                return await res.json()

    async def radio_post(self, path, body=None):
        import aiohttp
        async with aiohttp.ClientSession() as s:
            async with s.post(self.radio.http_url + path, json=body or {}) as res:
                text = await res.text()
                return {"status": res.status,
                        **({"json": json.loads(text)} if text.startswith("{") else {"text": text})}

    async def radio_delete(self, path):
        import aiohttp
        async with aiohttp.ClientSession() as s:
            async with s.delete(self.radio.http_url + path) as res:
                return res.status

    async def state(self):
        return await self.radio_get("/state")

    async def rssi(self, hub, addr, dbm):
        self.action("rssi", hub=hub, addr=addr, dbm=dbm)
        return await self.radio_post("/rssi", {"hub": hub, "addr": addr, "dbm": dbm})

    async def fault(self, kind, **kw):
        self.action("radio_fault", kind=kind, **kw)
        if kw.get("addr"):
            self.faults_seen.add((kw["addr"], kind))
            self.fault_times[kw["addr"]] = now_ms()
        return await self.radio_post("/fault", {"kind": kind, **kw})

    async def clear_radio_faults(self):
        self.action("radio_faults_clear")
        return await self.radio_delete("/faults")

    async def heater_config(self, addr_or_label, **kv):
        addr = addr_or_label
        if not addr.count(":"):
            addr = self.addr(addr_or_label)
        self.action("heater_config", addr=addr, **kv)
        return await self.radio_post(f"/heater/{addr}", kv)

    # ------------------------------------------------------------------ proxy control
    async def proxy_fault(self, node, fault):
        name = node if isinstance(node, str) else node.name
        self.action("proxy_fault", route=name, fault=fault)
        if fault is None:
            import aiohttp
            async with aiohttp.ClientSession() as s:
                async with s.delete(f"{self.proxy.http_url}/route/{name}/fault") as res:
                    return res.status
        import aiohttp
        async with aiohttp.ClientSession() as s:
            async with s.post(f"{self.proxy.http_url}/route/{name}/fault", json=fault) as res:
                return res.status

    async def clear_proxy_faults(self):
        for name in self.routes:
            await self.proxy_fault(name, None)

    # ------------------------------------------------------------------ node helpers
    async def status(self, node):
        return await node.get("/api/status")

    async def dump(self, node):
        return await node.dump()

    async def command(self, node, label, what, body=None, base=None, timeout=60.0):
        """POST a heater command and wait for it to become terminal."""
        path = f"/api/heater/{_q(label)}/{what}"
        self.action("command", node=node.name, heater=label, what=what, body=body,
                    via=(base or node.url))
        posted = await node.post(path, body or {}, base=base)
        # the real app answers 202 with a CommandDto whose id field is `commandId`
        cid = posted.get("commandId") or posted.get("id")
        if not cid:
            raise NodeError(f"POST {path} returned no command id: {posted}")
        async def terminal():
            cmd = await node.get(f"/api/commands/{cid}", base=base)
            return cmd if (cmd.get("done") or cmd.get("failed")) else False
        cmd = await self.wait_until(terminal, timeout=timeout, what=f"command {cid} terminal",
                                    interval=0.1)
        await self.refresh_evidence()
        return cmd

    async def ui_event(self, node, name, **kv):
        """Trigger an in-app action the way the screen would (DebugReceiver ui_event)."""
        self.action("ui_event", node=node.name, event=name, **kv)
        return await node.ui_event(name, **kv)

    async def tailscale(self, node, up):
        """Debug hook to fake the tun interface state. Returns False when unsupported."""
        try:
            await node.set_tailscale(up)
            self.action("tailscale", node=node.name, up=up)
            return True
        except Exception as e:
            self.action("tailscale_unsupported", node=node.name, error=str(e))
            return False

    def traces(self, name):
        return self.traces_by_node.get(name, [])

    def crashes(self, name):
        return self.crashes_by_node.get(name, [])

    async def refresh_evidence(self):
        """Pull traces, crashes, radio ops and proxy events now (not only on the sample tick)."""
        self.radio_ops.extend(self.radio.ops_since(self._ops_cursor))
        if self.radio.ops:
            self._ops_cursor = self.radio.ops[-1]["ts"]
        self.proxy_events.extend(self.proxy.events_since(self._proxy_cursor))
        if self.proxy.events:
            self._proxy_cursor = self.proxy.events[-1]["ts"]
        for name, node in self.nodes.items():
            try:
                self.traces_by_node[name] = node.traces()
                self.crashes_by_node[name] = node.crashes()
            except Exception:
                pass

    # ------------------------------------------------------------------ sampling
    async def sample(self, dumps=True, check=None):
        """One periodic sample: radio state, ops, proxy events and node dumps."""
        state = await self.state()
        self.states.append(state)
        self.radio_state = state
        self.radio_ops.extend(self.radio.ops_since(self._ops_cursor))
        if self.radio.ops:
            self._ops_cursor = self.radio.ops[-1]["ts"]
        self.proxy_events.extend(self.proxy.events_since(self._proxy_cursor))
        if self.proxy.events:
            self._proxy_cursor = self.proxy.events[-1]["ts"]
        if dumps:
            snapshot = {"t": now_ms(), "dumps": {}}
            for name, node in self.nodes.items():
                try:
                    snapshot["dumps"][name] = await node.dump()
                except Exception as e:
                    snapshot["dumps"][name] = {"error": str(e)}
            self.snapshots.append(snapshot)
        # keep node evidence fresh for the checks
        for name, node in self.nodes.items():
            try:
                self.traces_by_node[name] = node.traces()
                self.crashes_by_node[name] = node.crashes()
            except Exception:
                pass
        if check is not None:
            for issue in await check.run(self, continuous=True):
                self.issues.append(issue)
        return state


def _q(text):
    from urllib.parse import quote
    return quote(str(text), safe="")


class Driver:
    """Owns the process lifecycle: radio, proxy, nodes, monitor, report."""

    def __init__(self, cfg: RunConfig, scenario):
        self.cfg = cfg
        self.scenario = scenario
        self.radio = None
        self.proxy = None
        self.ctx = None
        self.checker = Checker()
        self.monitor_task = None
        self.emulators = []
        self.run_name = f"{time.strftime('%Y%m%d-%H%M%S')}-{scenario.name}{'-fake' if cfg.fake else ''}"
        self.out_dir = cfg.out_root / self.run_name
        self._stop_monitor = asyncio.Event()
        self._errors = []

    # ------------------------------------------------------------------ setup
    def say(self, message):
        print(message, flush=True)

    async def start_infrastructure(self):
        self.radio = Radio([dict(h) for h in self.cfg.fleet], tcp_port=self.cfg.radio_tcp,
                           http_port=self.cfg.radio_http, seed=self.cfg.seed)
        await self.radio.start()
        self.proxy = Proxy(http_port=self.cfg.proxy_http)
        await self.proxy.start()
        self.say(f"radio: tcp {self.radio.tcp_port} http {self.radio.http_port}  "
                 f"proxy: http {self.proxy.http_port}")

    async def build_nodes(self, specs):
        ctx = self.ctx
        token = TOKEN
        for index, spec in enumerate(specs):
            ports = ports_for(index)
            if self.cfg.fake:
                node = FakeNode(spec.name, radio_host="127.0.0.1",
                                radio_port=self.radio.tcp_port, token=token,
                                seed=self.cfg.seed + index,
                                poll_seconds=self.scenario.poll_seconds)
                await node.serve()
                local_port = node.hub.port
            else:
                emulator = emu.Emulator(index=index, avd=self.cfg.avd,
                                        log_dir=self.out_dir / "emulators",
                                        boot_timeout=300.0, avd_clone=self.cfg.avd_clone)
                self.emulators.append(emulator)
                node = EmulatorNode(spec.name, emulator, token=token, apk=self.cfg.apk,
                                    out_dir=self.out_dir / "logcat",
                                    host_port=ports["host"])
                local_port = ports["host"]
            ctx.nodes[spec.name] = node
            ctx.routes[spec.name] = await self.proxy.add_route(
                f"{spec.name}", ports["route"], "127.0.0.1", local_port)
            self.say(f"node {spec.name}: {type(node).__name__} hub at {node.url} "
                     f"(peers dial {ctx.route_url(spec.name)})")

    async def prepare_nodes(self, specs):
        """Install/forward/start emulators (real) then configure every node."""
        ctx = self.ctx
        if not self.cfg.fake:
            for node in ctx.nodes.values():
                await node.prepare()
        for spec in specs:
            node = ctx.nodes[spec.name]
            labels = ctx.labels if spec.heaters == "all" else list(spec.heaters)
            heaters = [{"label": h["label"], "address": h["addr"], "pin": h["pin"]}
                       for h in ctx.cfg.fleet if h["label"] in labels]
            peers = [ctx.route_url(n) for n in ctx.nodes
                     if n != spec.name and (spec.peers == "all" or n in spec.peers)]
            remote_url = ctx.route_url(spec.remote) if spec.remote else None
            radio_host = "10.0.2.2" if not self.cfg.fake else "127.0.0.1"
            node_cfg = {
                "nodeName": spec.name,
                "hubEnabled": spec.hub_enabled,
                "hubName": spec.name,
                "hubId": f"hub-{spec.name}",
                "hubPort": (DEVICE_HUB_PORT if not self.cfg.fake else node.hub.port),
                "hubToken": TOKEN,
                "peers": peers,
                "pollSeconds": int(self.scenario.poll_seconds),
                "scanEnabled": True,
                "remote": {"enabled": remote_url is not None, "url": remote_url,
                           "token": TOKEN},
                "radio": {"host": radio_host, "port": self.radio.tcp_port},
                "heaters": heaters,
                "traceEnabled": True,
            }
            node.cfg = node_cfg
            await node.configure(node_cfg)
            await node.start()
            if not self.cfg.fake:
                if node.serves_hub:
                    await node.wait_ready(timeout=90)
                else:
                    # a remote-only phone runs no TrackerService, so it serves no hub HTTP:
                    # prove it started through the DebugReceiver instead
                    await node.wait_started(timeout=90)
            ctx.action("configure", node=spec.name, heaters=[h["label"] for h in heaters],
                       peers=[spec.peers], remote=remote_url)
            self.say(f"configured {spec.name}: {len(heaters)} heaters, "
                     f"{len(peers)} peers, remote={bool(remote_url)}")

    # ------------------------------------------------------------------ monitor
    async def monitor(self):
        """Periodic sampling so invariants see the whole run, not just its end."""
        interval = max(0.5, min(5.0, float(self.scenario.poll_seconds)))
        dump_every = max(2.0, interval * 2)
        last_dump = 0.0
        while not self._stop_monitor.is_set():
            try:
                now = time.monotonic()
                do_dump = (now - last_dump) >= dump_every
                await self.ctx.sample(dumps=do_dump, check=self.checker)
                if do_dump:
                    last_dump = now
                await asyncio.wait_for(self._stop_monitor.wait(), interval)
            except asyncio.TimeoutError:
                continue
            except asyncio.CancelledError:
                return
            except Exception as e:      # a sampling failure must not kill the run
                self._errors.append(f"monitor: {e!r}")
                await asyncio.sleep(interval)

    # ------------------------------------------------------------------ run
    async def run(self):
        started = now_ms()
        scenario = self.scenario
        specs = scenario.build(self.cfg.nodes)
        self.say(f"scenario {scenario.name}: {scenario.description}")
        await self.start_infrastructure()
        self.ctx = RunContext(self.cfg, scenario, self.radio, self.proxy)
        self.ctx.started_at = started
        self.ctx.expectations = scenario.expectations()
        if self.cfg.poll_seconds:
            scenario.poll_seconds = self.cfg.poll_seconds
            self.ctx.poll_seconds = scenario.poll_seconds
        self.ctx.poll_seconds = scenario.poll_seconds
        self.ctx.minutes = self.cfg.minutes
        await self.build_nodes(specs)
        await self.prepare_nodes(specs)
        self.monitor_task = asyncio.ensure_future(self.monitor())
        try:
            await asyncio.wait_for(scenario.run(self.ctx), scenario.timeout_s)
        except asyncio.TimeoutError:
            self.ctx.record_issue("scenario_timeout",
                                  f"scenario {scenario.name} exceeded {scenario.timeout_s}s")
        except WaitTimeout as e:
            self.ctx.record_issue("scenario_wait", str(e))
        except Exception as e:          # noqa: BLE001 - report the stack, do not crash the run
            self.ctx.record_issue("scenario_error", f"{type(e).__name__}: {e}",
                                  evidence={"traceback": traceback.format_exc()[-2000:]})
            self.say(traceback.format_exc())
        finally:
            self.ctx.finished = True
            await self.finish()

    async def finish(self):
        ctx = self.ctx
        self._stop_monitor.set()
        if self.monitor_task:
            self.monitor_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self.monitor_task
            self.monitor_task = None
        # leave the world as the scenario promised: no faults, links released
        with contextlib.suppress(Exception):
            await ctx.clear_radio_faults()
        with contextlib.suppress(Exception):
            await ctx.clear_proxy_faults()
        # let the system quiesce: in-flight spans and one more poll cycle close out before we
        # collect traces, otherwise every run would report a span that is simply still running
        await asyncio.sleep(min(5.0, max(1.0, float(ctx.poll_seconds or 1.0))))
        with contextlib.suppress(Exception):
            await ctx.sample(dumps=True)
        for issue in await self.checker.run(ctx, continuous=False):
            ctx.issues.append(issue)
        # final evidence from every node
        with contextlib.suppress(Exception):
            await ctx.refresh_evidence()
        for name, node in ctx.nodes.items():
            try:
                ctx.traces_by_node[name] = node.traces()
                ctx.crashes_by_node[name] = node.crashes()
            except Exception as e:
                self._errors.append(f"trace collection {name}: {e!r}")
        with contextlib.suppress(Exception):
            for issue in await self.checker.run(ctx, continuous=False):
                ctx.issues.append(issue)
        await self.write_report()
        if not self.cfg.keep:
            await self.teardown()

    async def teardown(self):
        for name, node in self.ctx.nodes.items():
            with contextlib.suppress(Exception):
                await node.close()
        if not self.cfg.keep:
            for emulator in self.emulators:
                with contextlib.suppress(Exception):
                    await emulator.stop()
        with contextlib.suppress(Exception):
            await self.proxy.stop()
        with contextlib.suppress(Exception):
            await self.radio.stop()

    async def write_report(self):
        ctx = self.ctx
        tl = Timeline(run=self.run_name, started_at=ctx.started_at)
        for name in ctx.nodes:
            tl.trace_rows(ctx.traces(name))
        tl.radio_ops(ctx.radio_ops)
        for state in ctx.states:
            tl.radio_state(state)
        tl.proxy_events(ctx.proxy_events)
        for t, name, kv in ctx.actions:
            tl.driver_action(name, t=t, **kv)
        # scenario and invariant findings, de-duplicated so one problem is one highlighted row
        seen = set()
        for issue in list(ctx.issues) + list(self.checker.issues()):
            data = issue.as_dict() if hasattr(issue, "as_dict") else dict(issue)
            key = (data.get("invariant"), data.get("node"), data.get("heater"),
                   data.get("detail"))
            if key in seen:
                continue
            seen.add(key)
            tl.issue(data)
        # crashes are evidence too
        for name in ctx.nodes:
            for hit in ctx.crashes(name)[-20:]:
                tl.driver_action("logcat", node=name, kind=hit.get("kind"), line=hit.get("line"))
        for err in self._errors:
            tl.driver_action("driver_error", detail=err)
        tl.ended_at = now_ms()
        tl.meta = {"fake": self.cfg.fake, "seed": self.cfg.seed,
                   "pollSeconds": int(self.scenario.poll_seconds),
                   "radio": {"tcp": self.radio.tcp_port, "http": self.radio.http_port},
                   "proxy": {"http": self.proxy.http_port}}
        tl.write(self.out_dir)
        summary = tl.summary()
        self.say("")
        self.say(tl.console_summary(summary).rstrip())
        self.say(f"report: {self.out_dir / 'report.html'}")
        self.say(f"timeline: {self.out_dir / 'timeline.jsonl'}  ({len(tl.rows)} rows)")
        self.verdict = summary["verdict"]
        return summary


# --------------------------------------------------------------------------- CLI
def parse_args(argv=None):
    parser = argparse.ArgumentParser(
        description="Dimplex harness: run a scenario against real emulators or Python hubs.")
    parser.add_argument("scenario", nargs="?", help="scenario name, or 'all'")
    parser.add_argument("--fake", action="store_true",
                        help="use in-process FakeNode hubs instead of Android emulators")
    parser.add_argument("--nodes", type=int, help="number of hub nodes to start (default: per scenario)")
    parser.add_argument("--keep", action="store_true", help="keep emulators running afterwards")
    parser.add_argument("--seed", type=int, default=0, help="seed for fault and RSSI randomness")
    parser.add_argument("--minutes", type=float, help="soak duration in minutes")
    parser.add_argument("--poll-seconds", type=float, help="override the poll interval")
    parser.add_argument("--out", default=None, help="output root (default harness/out)")
    parser.add_argument("--radio-port", type=int, default=9100)
    parser.add_argument("--radio-http-port", type=int, default=9101)
    parser.add_argument("--proxy-port", type=int, default=9102)
    parser.add_argument("--avd", default="node0")
    parser.add_argument("--no-avd-clone", action="store_true",
                        help="refuse to clone the AVD when another emulator holds it")
    parser.add_argument("--apk", default=str(emu.APK_PATH))
    parser.add_argument("--heaters", help="JSON file with the heater fleet")
    parser.add_argument("--list", action="store_true", help="list scenarios and exit")
    parser.add_argument("--verbose", action="store_true")
    return parser.parse_args(argv)


def make_config(args) -> RunConfig:
    out_root = Path(args.out) if args.out else emu.ROOT / "harness/out"
    fleet = DEFAULT_FLEET_SPEC
    if args.heaters:
        fleet = json.loads(Path(args.heaters).read_text())
    return RunConfig(
        scenario=args.scenario or "", fake=args.fake, nodes=args.nodes, seed=args.seed,
        keep=args.keep, minutes=args.minutes, poll_seconds=args.poll_seconds,
        out_root=out_root, radio_tcp=args.radio_port, radio_http=args.radio_http_port,
        proxy_http=args.proxy_port, avd=args.avd, avd_clone=not args.no_avd_clone,
        apk=Path(args.apk),
        fleet=[dict(h) for h in fleet], verbose=args.verbose)


def preflight(cfg: RunConfig):
    """Fail early and clearly when the real toolchain or the APK is not there."""
    problems = []
    if not emu.apk_available(cfg.apk):
        problems.append(emu.apk_missing_message(cfg.apk))
    problems.extend(emu.check_toolchain())
    return problems


async def run_one(scenario_name, cfg: RunConfig):
    scenario = scenario_registry.load(scenario_name)
    driver = Driver(cfg, scenario)
    await driver.run()
    return driver


async def amain(args):
    if args.list:
        for name, scenario in scenario_registry.load_all().items():
            print(f"{name:22s} {scenario.description}")
        return 0
    if not args.scenario:
        print("no scenario given; use --list to see them", file=sys.stderr)
        return 2
    cfg = make_config(args)
    names = scenario_registry.discover() if args.scenario == "all" else [args.scenario]
    if args.scenario != "all" and args.scenario not in scenario_registry.discover():
        print(f"unknown scenario {args.scenario!r}; have: {', '.join(scenario_registry.discover())}",
              file=sys.stderr)
        return 2
    if not cfg.fake:
        problems = preflight(cfg)
        if problems:
            print("cannot run against real emulators:", file=sys.stderr)
            for problem in problems:
                print(f"  {problem}", file=sys.stderr)
            return 2
    verdicts = {}
    for name in names:
        driver = await run_one(name, cfg)
        verdicts[name] = getattr(driver, "verdict", "fail")
    print("")
    for name, verdict in verdicts.items():
        print(f"{name:22s} {verdict.upper()}")
    return 0 if all(v == "pass" for v in verdicts.values()) else 1


def main(argv=None):
    args = parse_args(argv)
    try:
        return asyncio.run(amain(args))
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main())
