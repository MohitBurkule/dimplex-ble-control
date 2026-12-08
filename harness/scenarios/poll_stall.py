"""poll_stall: one heater hangs, the rest keep refreshing and the stalled one recovers.

A hang_connect longer than the poll interval makes one heater time out on every attempt. The
requirement is that the stall is contained: other heaters still get fresh readings, the failure is
visible (per-heater error + log lines), and when the heater answers again the poller picks it up
without a restart.
"""
from harness.radio import now_ms
from harness.invariants import ts_ms
from harness.scenarios import common as c
from harness.scenarios.base import NodeSpec, Scenario

STALLED = "Living room"
HEALTHY = "Store room"
HANG_MS = 3000


class PollStall(Scenario):
    name = "poll_stall"
    description = "radio hang_connect on one heater: timeout, recovery, others keep refreshing"
    poll_seconds = 2.0
    timeout_s = 180.0

    def build(self, node_count=None):
        return [NodeSpec("node1", heaters=[STALLED, HEALTHY])]

    async def run(self, ctx):
        hub = ctx.node("node1")
        stalled_addr = ctx.addr(STALLED)
        await c.wait_readings(ctx, hub, [STALLED, HEALTHY])
        dump = await hub.dump()
        healthy_before, _ = c.reading_count(dump, HEALTHY)
        stalled_before, _ = c.reading_count(dump, STALLED)

        await ctx.fault("hang_connect", addr=stalled_addr, ms=HANG_MS)
        await ctx.sleep(7, why="poll cycles against a hanging heater")

        dump = await hub.dump()
        healthy_after, _ = c.reading_count(dump, HEALTHY)
        await ctx.assert_that(healthy_after > healthy_before,
                              f"{HEALTHY} was not refreshed while {STALLED} hung "
                              f"({healthy_before} -> {healthy_after})", node="node1",
                              heater=HEALTHY, evidence={"dump": dump.get("heaters")})

        health = _health(dump, STALLED)
        await ctx.assert_that(health.get("lastError") or health.get("failCount", 0) > 0,
                              f"{STALLED}: no error recorded for the stalled polls: {health}",
                              node="node1", heater=STALLED, severity="warn", evidence=health)
        logs = await hub.get("/api/logs?limit=100")
        lines = [l.get("msg") for l in logs.get("logs", []) if l.get("heater") == STALLED]
        await ctx.assert_that(bool(lines), f"{STALLED}: no per-heater log lines", node="node1",
                              heater=STALLED, severity="warn", evidence={"logs": lines[:5]})

        # the radio saw the timeout, which is what makes this a harness fault and not a bug
        timeouts = [op for op in ctx.radio_ops
                    if op.get("addr") == stalled_addr and op.get("result") == "timeout"]
        await ctx.assert_that(bool(timeouts), "radio op log has no timeout for the stalled heater",
                              node="node1", heater=STALLED, evidence={"timeouts": len(timeouts)})

        # recover
        await ctx.clear_radio_faults()
        recovered = now_ms()
        await ctx.wait_until(lambda: _fresh_reading(ctx, hub, STALLED, recovered), timeout=40,
                             what=f"{STALLED} refreshed again")
        took = (now_ms() - recovered) / 1000.0
        await ctx.assert_that(took <= 3 * ctx.poll_seconds + 10,
                              f"{STALLED} took {took:.1f}s to recover", node="node1",
                              heater=STALLED, evidence={"seconds": took})

        stalled_after, _ = c.reading_count(await hub.dump(), STALLED)
        await ctx.assert_that(stalled_after > stalled_before,
                              f"{STALLED}: no poll succeeded after the fault cleared",
                              node="node1", heater=STALLED,
                              evidence={"before": stalled_before, "after": stalled_after})
        await ctx.assert_that(True, "poll_stall completed", node="node1")


def _health(dump, label):
    for heater in (dump or {}).get("heaters", []):
        if heater.get("label") == label:
            return heater.get("health") or {}
    return {}


async def _fresh_reading(ctx, node, label, since_ms):
    reading = await c.reading(ctx, node, label)
    return bool(reading and ts_ms(reading.get("ts")) > since_ms)


SCENARIO = PollStall()
