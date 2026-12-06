"""tailscale_flap: the hub is reachable again and again, the remote must handle it unaided.

A flapping proxy route stands in for a Tailscale path that comes and goes. Requirements: the remote
shows it is unreachable (no silent stale data), it recovers by itself within the bound once the path
returns, and the hub keeps polling throughout.
"""
from harness.radio import now_ms
from harness.scenarios import common as c
from harness.scenarios.base import NodeSpec, Scenario

RECOVER_S = 15.0


class TailscaleFlap(Scenario):
    name = "tailscale_flap"
    description = "hub path flaps/blackholes: remote shows unreachable, auto-recovers, hub keeps polling"
    poll_seconds = 0.5
    timeout_s = 180.0
    extra_expectations = {"remote_reconnect_s": RECOVER_S, "remote_should_recover": True}

    def build(self, node_count=None):
        return [
            NodeSpec("node1", heaters=["Living room", "Store room"]),
            NodeSpec("node2", heaters=[], remote="node1"),
        ]

    async def run(self, ctx):
        hub, remote = ctx.node("node1"), ctx.node("node2")
        label = "Living room"
        await c.wait_readings(ctx, hub, ["Living room", "Store room"])
        await ctx.wait_until(lambda: _connected(remote), timeout=30, what="remote connected")

        health_before = await hub.get("/api/hub")
        ok_before = _ok_count(health_before, label)

        # 1) the path starts failing in bursts
        await ctx.proxy_fault("node1", {"kind": "flap", "up_ms": 600, "down_ms": 900})
        await ctx.wait_until(lambda: _down(remote), timeout=20, what="remote notices the outage")
        dump = await remote.dump()
        remote_state = dump.get("remote") or {}
        await ctx.assert_that(remote_state.get("last_error"),
                              "remote went unreachable without recording an error",
                              node="node2", evidence=remote_state)
        await ctx.assert_that(remote_state.get("unreachable_since"),
                              "remote did not stamp unreachable_since", node="node2",
                              evidence=remote_state)

        # 2) a blackhole is the nastier Tailscale failure: connections hang instead of failing
        await ctx.proxy_fault("node1", {"kind": "blackhole"})
        await ctx.sleep(3, why="blackholed path")

        # 3) the hub kept polling throughout
        health_after = await hub.get("/api/hub")
        ok_after = _ok_count(health_after, label)
        await ctx.assert_that(ok_after > ok_before,
                              f"hub stopped polling during the outage ({ok_before} -> {ok_after})",
                              node="node1", heater=label,
                              evidence={"before": ok_before, "after": ok_after})

        # 4) path returns: recovery must be automatic and quick
        await ctx.proxy_fault("node1", None)
        recovered_at = now_ms()
        await ctx.wait_until(lambda: _connected(remote), timeout=RECOVER_S + 10,
                             what="remote auto-recovers")
        took = (now_ms() - recovered_at) / 1000.0
        await ctx.assert_that(took <= RECOVER_S,
                              f"remote took {took:.1f}s to recover (> {RECOVER_S}s)", node="node2",
                              evidence={"seconds": took, "limit": RECOVER_S})

        # 5) hub Tailscale-down detection (debug hook; the app side may not expose it yet)
        supported = await ctx.tailscale(hub, False)
        if supported:
            dto = await hub.get("/api/hub")
            ts = dto.get("tailscale") or {}
            await ctx.assert_that(ts.get("up") is False,
                                  f"hub did not report the tunnel down: {ts}", node="node1",
                                  evidence=ts)
            await ctx.assert_that((ts.get("downCountLast24h") or ts.get("down_count") or 0) >= 1,
                                  f"hub did not count the tunnel outage: {ts}", node="node1",
                                  evidence=ts)
            logs = await hub.get("/api/logs?limit=50")
            mentioned = [l for l in logs.get("logs", [])
                         if "tailscale" in (l.get("msg") or "").lower()
                         or "tailscale" in (l.get("category") or "").lower()
                         or "tunnel" in (l.get("msg") or "").lower()]
            await ctx.assert_that(bool(mentioned), "hub logged no Tailscale outage line",
                                  node="node1", severity="warn",
                                  evidence={"logs": logs.get("logs", [])[:5]})
            await ctx.tailscale(hub, True)
        else:
            await ctx.assert_that(True, "app exposes no tailscale debug hook; detection unverified",
                                  node="node1", severity="info")

        await ctx.assert_that(True, "tailscale_flap completed")


def _ok_count(dto, label):
    for heater in dto.get("heaters", []):
        if heater.get("label") == label:
            return heater.get("okCount") or 0
    return 0


async def _connected(node):
    return ((await node.dump()).get("remote") or {}).get("connected")


async def _down(node):
    dump = await node.dump()
    remote = dump.get("remote") or {}
    return (not remote.get("connected")) and bool(remote.get("fail_count"))


SCENARIO = TailscaleFlap()
