"""mid_command_drop: the radio drops the link right after the write.

The command must end up Done through a retry and never show failed. The trace has to show attempt 1
failing and attempt 2 succeeding, and the radio has to hold the first write (the heater applied it
before the link died).

pollSeconds is long here so the periodic poll does not eat the single injected fault before the
command writes.
"""
from harness.scenarios import common as c
from harness.scenarios.base import NodeSpec, Scenario


class MidCommandDrop(Scenario):
    name = "mid_command_drop"
    description = "link drops after the mode write: retry succeeds, command never fails"
    poll_seconds = 60.0
    timeout_s = 180.0

    def build(self, node_count=None):
        return [NodeSpec("node1", heaters=["Living room"])]

    async def run(self, ctx):
        hub = ctx.node("node1")
        label = "Living room"
        addr = ctx.addr(label)
        await c.wait_readings(ctx, hub, [label])

        await ctx.fault("drop_after_write", addr=addr, prob=1.0, count=1)
        cmd = await ctx.command(hub, label, "temp", {"temp": 24}, timeout=60)

        await ctx.assert_that(cmd.get("done") and not cmd.get("failed"),
                              f"command should recover but ended {cmd.get('state')}: {cmd}",
                              node="node1", heater=label, evidence={"cmd": cmd})
        attempts = cmd.get("attempts") or []
        failed = [a for a in attempts if not a.get("ok")]
        await ctx.assert_that(len(attempts) >= 2 and len(failed) >= 1,
                              f"expected a failed attempt then a success, got {attempts}",
                              node="node1", heater=label, evidence={"attempts": attempts})
        await c.assert_stages(ctx, cmd, hub, heater=label)
        await ctx.assert_that(cmd.get("failed") is False, "command reported failed",
                              node="node1", heater=label)

        heater, _ = await c.radio_heater(ctx, label)
        await ctx.assert_that(heater and heater.get("target") == 24,
                              f"radio target {heater and heater.get('target')} != 24",
                              heater=label, evidence=heater)

        await ctx.refresh_evidence()
        events = [r for r in ctx.traces("node1") if r.get("name") == "command_attempt_failed"]
        await ctx.assert_that(len(events) >= 1,
                              "trace has no command_attempt_failed event for attempt 1",
                              node="node1", heater=label,
                              evidence={"events": len(events)})
        wins = [op for op in ctx.radio_ops if op.get("addr") == addr and op.get("op") == "write"
                and op.get("result") == "ok"]
        await ctx.assert_that(len(wins) >= 1, "no successful write in the radio op log",
                              node="node1", heater=label)

        await ctx.refresh_evidence()
        await ctx.clear_radio_faults()
        # the heater keeps running normally afterwards
        await c.wait_readings(ctx, hub, [label], timeout=30)
        await ctx.assert_that(True, "mid_command_drop completed", node="node1")


SCENARIO = MidCommandDrop()
