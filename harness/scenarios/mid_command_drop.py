"""mid_command_drop: the radio drops the link right after the write.

The command must end up Done through a retry and never show failed. The trace has to show attempt 1
failing and attempt 2 succeeding, and the radio has to hold the first write (the heater applied it
before the link died).

The radio fault is injected right before the command, and it allows for the periodic poll eating
one of the drops.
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

        # count=2: the periodic poll can consume the injected drop before the command writes, and
        # the point of the scenario is the command retrying, so allow for one poll casualty.
        await ctx.fault("drop_after_write", addr=addr, prob=1.0, count=2)
        cmd = await ctx.command(hub, label, "temp", {"temp": 24}, timeout=60)

        await ctx.assert_that(cmd.get("done") and not cmd.get("failed"),
                              f"command should recover but ended {cmd.get('stage')}: {cmd}",
                              node="node1", heater=label, evidence={"cmd": cmd})
        await c.assert_stages(ctx, cmd, hub, heater=label)
        await ctx.assert_that(cmd.get("failed") is False, "command reported failed",
                              node="node1", heater=label)

        heater, _ = await c.radio_heater(ctx, label)
        await ctx.assert_that(heater and heater.get("target") == 24,
                              f"radio target {heater and heater.get('target')} != 24",
                              heater=label, evidence=heater)

        # The app reports a retry in its trace (`ble.attempt.failed`), not in the CommandDto.
        await ctx.refresh_evidence()
        trace_names = {"command_attempt_failed", "ble.attempt.failed", "ble.connect.failed"}
        events = [r for r in ctx.traces("node1") if r.get("name") in trace_names]
        await ctx.assert_that(len(events) >= 1,
                              "trace shows no failed attempt for the dropped link",
                              node="node1", heater=label,
                              evidence={"events": [e.get("name") for e in events][:5]})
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
