"""remote_control: a remote phone drives a hub over the network path.

The remote posts to the hub through the proxy route (the path it uses inside the emulator), polls
the command and the scenario checks the stage pipeline and the heater state the radio ends up in.
"""
from harness.scenarios import common as c
from harness.scenarios.base import NodeSpec, Scenario

EXPECTED = ["received", "queued", "connecting", "writing", "verifying", "done"]


class RemoteControl(Scenario):
    name = "remote_control"
    description = "remote -> hub: temp/mode/off/refresh, stages in order, radio state matches"
    poll_seconds = 0.5
    timeout_s = 180.0

    def build(self, node_count=None):
        return [
            NodeSpec("node1", heaters="all"),
            NodeSpec("node2", heaters=[], remote="node1"),
        ]

    async def run(self, ctx):
        hub = ctx.node("node1")
        remote = ctx.node("node2")
        await c.wait_readings(ctx, hub)
        await ctx.wait_until(lambda: _remote_connected(remote), timeout=30,
                             what="remote connected to the hub")
        # the same proxy route the remote app dials inside the emulator, reached from the host
        via = ctx.host_route_url("node1")

        label = ctx.labels[0]
        cmd = await ctx.command(hub, label, "temp", {"temp": 21}, base=via)
        await ctx.assert_that(cmd.get("done") and not cmd.get("failed"),
                              f"remote temp command failed: {cmd}", node="node2", heater=label)
        stages = c.stage_names(cmd)
        await ctx.assert_that(stages == EXPECTED, f"stages {stages} != {EXPECTED}", node="node2",
                              heater=label, evidence={"cmd": cmd})
        heater, _ = await c.radio_heater(ctx, label)
        await ctx.assert_that(heater and heater.get("target") == 21,
                              f"radio target {heater and heater.get('target')} != 21",
                              heater=label, evidence=heater)

        cmd = await ctx.command(hub, label, "mode", {"mode": "eco"}, base=via)
        await ctx.assert_that(cmd.get("done"), f"remote mode command failed: {cmd}",
                              node="node2", heater=label)
        await c.assert_stages(ctx, cmd, hub, heater=label)
        heater, _ = await c.radio_heater(ctx, label)
        await ctx.assert_that(heater and heater.get("mode") in ("eco", "manual"),
                              f"radio mode after eco: {heater and heater.get('mode')}",
                              heater=label, evidence=heater)

        cmd = await ctx.command(hub, label, "mode", {"mode": "off"}, base=via)
        await ctx.assert_that(cmd.get("done"), f"remote off command failed: {cmd}",
                              node="node2", heater=label)
        await c.assert_stages(ctx, cmd, hub, heater=label)
        heater, _ = await c.radio_heater(ctx, label)
        # Off = user timer whose four slots keep the elements off; outside those slots target 0
        await ctx.assert_that(heater and heater.get("mode") == "timer",
                              f"radio mode after off: {heater and heater.get('mode')}",
                              heater=label, evidence=heater)
        await ctx.assert_that(heater and heater.get("target") in (0, 7),
                              f"radio target after off: {heater and heater.get('target')}",
                              heater=label, evidence=heater)

        cmd = await ctx.command(hub, label, "refresh", {}, base=via)
        await ctx.assert_that(cmd.get("done"), f"remote refresh failed: {cmd}", node="node2",
                              heater=label)
        await c.assert_stages(ctx, cmd, hub, heater=label, expect_writing=False)

        # the remote's own view catches up (it polls the hub)
        await ctx.wait_until(lambda: _remote_target(remote, label, 0), timeout=20,
                             what="remote sees the off state")
        await ctx.assert_that(True, "remote_control completed", node="node2")


async def _remote_connected(node):
    return c.remote_online(await node.dump())


async def _remote_target(node, label, target):
    # the remote's own merged view is what its screen shows; a remote-only phone serves no HTTP,
    # so this comes from the DebugReceiver dump (RemoteRepository.heaters)
    dump = await node.dump()
    for entry in (dump.get("remote") or {}).get("heaters") or []:
        if entry.get("label") == label or entry.get("key") == label:
            return entry.get("target") == target
    return False


SCENARIO = RemoteControl()
