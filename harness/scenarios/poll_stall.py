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
        healthy_before, _ = c.reading_count(await hub.get("/api/hub"), HEALTHY)
        stalled_before, _ = c.reading_count(await hub.get("/api/hub"), STALLED)

        await ctx.fault("hang_connect", addr=stalled_addr, ms=HANG_MS)
        # The app polls heaters one after another inside one cycle and retries a failed connect
        # (HeaterController withHeater: 3 attempts + backoff), so a hung heater delays the whole
        # cycle. Observe for long enough that the stalled cycle finished and the next one ran, or the
        # other heaters simply have not had their turn yet.
        await ctx.sleep(max(30.0, 2.5 * ctx.poll_seconds),
                        why="poll cycles against a hanging heater")

        hub_dto = await hub.get("/api/hub")
        healthy_after, _ = c.reading_count(hub_dto, HEALTHY)
        await ctx.assert_that(healthy_after > healthy_before,
                              f"{HEALTHY} was not refreshed while {STALLED} hung "
                              f"({healthy_before} -> {healthy_after})", node="node1",
                              heater=HEALTHY, evidence={"heaters": hub_dto.get("heaters")})

        health = c.hub_heater(hub_dto, STALLED)
        await ctx.assert_that(health.get("lastError") or health.get("failCount", 0) > 0,
                              f"{STALLED}: no error recorded for the stalled polls: {health}",
                              node="node1", heater=STALLED, severity="warn", evidence=health)
        logs = await hub.get("/api/logs?limit=100")
        lines = [l.get("message") for l in logs if l.get("heater") == STALLED]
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
        await ctx.wait_until(lambda: _fresh_reading(ctx, hub, STALLED, recovered),
                             timeout=max(40.0, 2 * ctx.poll_seconds + 20),
                             what=f"{STALLED} refreshed again")
        took = (now_ms() - recovered) / 1000.0
        await ctx.assert_that(took <= 3 * ctx.poll_seconds + 10,
                              f"{STALLED} took {took:.1f}s to recover", node="node1",
                              heater=STALLED, evidence={"seconds": took})

        stalled_after, _ = c.reading_count(await hub.get("/api/hub"), STALLED)
        await ctx.assert_that(stalled_after > stalled_before,
                              f"{STALLED}: no poll succeeded after the fault cleared",
                              node="node1", heater=STALLED,
                              evidence={"before": stalled_before, "after": stalled_after})
        await ctx.assert_that(True, "poll_stall completed", node="node1")


async def _fresh_reading(ctx, node, label, since_ms):
    reading = await c.reading(ctx, node, label)
    return bool(reading and ts_ms(reading.get("ts")) > since_ms)


SCENARIO = PollStall()
