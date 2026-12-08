"""chaos_soak: seeded random faults over everything for N minutes, invariants checked throughout.

Every cycle injects a few faults (radio and network), touches RSSI, sends a command, then clears
its faults and waits for the system to come back. The scenario itself only fails on things that
never recover; the invariants decide the rest.
"""
import random

from harness.scenarios import common as c
from harness.scenarios.base import NodeSpec, Scenario

RADIO_FAULTS = [
    ("latency", {"ms": 120}),
    ("fail_connect", {"count": 1}),
    ("busy", {"count": 1}),
    ("no_adv", {}),
    ("drop_after_write", {"prob": 0.5, "count": 1}),
    ("hang_connect", {"ms": 400}),
]
PROXY_FAULTS = [
    ("latency", {"ms": 150}),
    ("reset", {}),
    ("blackhole", {}),
    ("down", {}),
    ("cut_after_bytes", {"n": 2000}),
    ("flap", {"up_ms": 400, "down_ms": 600}),
]


class ChaosSoak(Scenario):
    name = "chaos_soak"
    description = "seeded random faults everywhere for N minutes, invariants checked throughout"
    poll_seconds = 0.5
    timeout_s = 900.0
    allow_faults_at_end = False
    extra_expectations = {"probe_hub_ports": True, "allow_faults_at_end": False}

    def build(self, node_count=None):
        count = max(2, node_count or 2)
        labels = ["Living room", "Store room"]
        specs = [NodeSpec(f"node{i + 1}", heaters=labels) for i in range(count)]
        specs.append(NodeSpec(f"node{count + 1}", heaters=[], remote="node1"))
        return specs

    async def run(self, ctx):
        duration = float(ctx.minutes or (0.5 if ctx.cfg.fake else 2.0)) * 60.0
        rng = random.Random(ctx.cfg.seed)
        # a remote-only phone serves no hub API at all (no TrackerService in remote mode)
        hubs = [name for name, node in ctx.nodes.items() if node.serves_hub]
        remote = next((n for n in ctx.nodes if (ctx.nodes[n].cfg.get("remote") or {}).get("enabled")),
                      None)
        configured = sorted({label for name in hubs
                             for label in c_heater_labels(ctx, name)})
        await c.wait_readings(ctx, ctx.node(hubs[0]), labels=configured, timeout=60)
        await ctx.assert_that(True, f"soak for {duration:.0f}s with seed {ctx.cfg.seed}",
                              severity="info")

        deadline = __import__("time").monotonic() + duration
        cycle = 0
        while __import__("time").monotonic() < deadline:
            cycle += 1
            hub = ctx.node(rng.choice(hubs))
            label = rng.choice(configured)
            kinds = []
            # one radio fault on a random heater
            kind, params = rng.choice(RADIO_FAULTS)
            await ctx.fault(kind, addr=ctx.addr(label), **params)
            kinds.append(("radio", ctx.addr(label), kind))
            # one network fault on a random route
            if len(ctx.nodes) > 1:
                route = rng.choice(list(ctx.routes))
                pkind, pparams = rng.choice(PROXY_FAULTS)
                await ctx.proxy_fault(route, {"kind": pkind, **pparams})
                kinds.append(("proxy", route, pkind))
            # sometimes move the ownership lattice around
            if rng.random() < 0.5:
                await ctx.rssi(rng.choice(hubs), ctx.addr(label), rng.choice([-40, -55, -70, -85]))
            # and sometimes poke the app with a command
            if rng.random() < 0.6:
                try:
                    what = rng.choice(["temp", "refresh"])
                    body = {"temp": rng.randint(15, 25)} if what == "temp" else {}
                    await ctx.command(hub, label, what, body, timeout=45)
                except Exception as e:      # commands may fail during injected faults
                    ctx.action("command_failed", node=hub.name, heater=label, error=str(e))
            # hold the faults across at least one poll attempt: with pollSeconds=15 s a 2 s window
            # would almost never land inside a poll cycle and the soak would test nothing
            await ctx.sleep(max(2.0, rng.uniform(0.8, 1.2) * ctx.poll_seconds),
                            why=f"chaos cycle {cycle}")

            # heal and confirm the system comes back
            await ctx.clear_radio_faults()
            await ctx.clear_proxy_faults()
            await ctx.sleep(max(0.8, 0.5 * ctx.poll_seconds), why="recovery window")
            try:
                await ctx.node(hubs[0]).get("/api/status", timeout=10)
            except Exception as e:
                ctx.record_issue("chaos_no_recovery",
                                 f"{hubs[0]} did not answer after healing cycle {cycle}: {e}",
                                 node=hubs[0], evidence={"cycle": cycle, "faults": kinds})
            await ctx.assert_that(True, f"cycle {cycle} healed", severity="info",
                                  evidence={"faults": kinds})

        # final state: everything reachable and everyone refreshed
        await ctx.clear_radio_faults()
        await ctx.clear_proxy_faults()
        for name in hubs:
            try:
                await c.wait_readings(ctx, ctx.node(name), labels=configured, timeout=60)
            except Exception as e:
                ctx.record_issue("chaos_final_state", f"{name}: {e}", node=name)
        if remote:
            try:
                await ctx.wait_until(lambda: _connected(ctx.node(remote)), timeout=60,
                                     what="remote reconnected at the end of the soak")
            except Exception as e:
                ctx.record_issue("chaos_final_state", f"{remote}: {e}", node=remote)
        await ctx.assert_that(True, f"chaos_soak completed {cycle} cycles")


def c_heater_labels(ctx, name):
    node = ctx.nodes[name]
    return [h["label"] for h in (node.cfg or {}).get("heaters") or []]


async def _connected(node):
    return c.remote_online(await node.dump())


SCENARIO = ChaosSoak()
