"""ui_scope: the real UI keeps its command progress through rotation and backgrounding.

Real mode drives the app with uiautomator/adb input on the remote phone. Under --fake there is no
UI, so the scenario exercises the same command paths through `ui_event` and checks that progress
survives; it says so in the report instead of pretending the UI was driven.
"""
from harness.scenarios import common as c
from harness.scenarios.base import NodeSpec, Scenario


class UiScope(Scenario):
    name = "ui_scope"
    description = "drive the UI: detail screen, controls, rotate, background during a command"
    poll_seconds = 1.0
    timeout_s = 240.0
    requires_real = True

    def build(self, node_count=None):
        return [
            NodeSpec("node1", heaters=["Living room"]),
            NodeSpec("node2", heaters=[], remote="node1"),
        ]

    async def run(self, ctx):
        hub, remote = ctx.node("node1"), ctx.node("node2")
        label = "Living room"
        await c.wait_readings(ctx, hub, [label])
        if ctx.cfg.fake:
            await self.fake_ui(ctx, hub, remote, label)
        else:
            await self.real_ui(ctx, hub, remote, label)

    async def fake_ui(self, ctx, hub, remote, label):
        """No UI in fake mode: exercise the same code path the buttons call."""
        await ctx.assert_that(True, "fake mode: ui_event drives the command path, no real UI",
                              severity="info")
        cmd = await ctx.ui_event(remote, "set_temp", heater=label, temp=20)
        done = await ctx.wait_until(lambda: _terminal(remote, cmd["commandId"]), timeout=30,
                                    what="ui command completed")
        await ctx.assert_that(done.get("done") and not done.get("failed"),
                              f"ui command did not finish: {done}", node="node2", heater=label)
        await c.assert_stages(ctx, done, remote, heater=label)

        # "rotate" and "background" have no fake equivalent; the command record must stay valid
        cmd2 = await ctx.ui_event(remote, "set_mode", heater=label, mode="eco")
        done2 = await ctx.wait_until(lambda: _terminal(remote, cmd2["commandId"]), timeout=30,
                                     what="second ui command completed")
        await ctx.assert_that(done2.get("done"), f"second ui command failed: {done2}",
                             node="node2", heater=label)
        await ctx.assert_that(True, "ui_scope simulated with ui_event", node="node2")

    async def shot(self, ctx, node, name):
        """Screenshot next to the node's logcat, so a UI warning can be looked at."""
        await node.adb.shell("screencap", "-p", "/sdcard/shot.png")
        await node.adb.run("pull", "/sdcard/shot.png", str(node.out_dir / f"{node.name}-{name}.png"))

    async def real_ui(self, ctx, hub, remote, label):
        ui = remote.ui()                       # UiAutomator over adb
        await ui.launch()
        found = await ui.wait_text(label, timeout=20)
        await self.shot(ctx, remote, "launch")
        await ctx.assert_that(bool(found), f"heater label {label!r} not on screen after launch",
                              node="node2", severity="warn",
                              evidence={"screen": [n["text"] for n in await ui.nodes()][:20]})
        await ui.tap(label)
        await ctx.sleep(1.0, why="detail screen")
        await self.shot(ctx, remote, "detail")

        # press a temperature control if one is visible, then rotate mid-command
        pressed = False
        for candidate in ("+", "22", "21", "Increase", "Warmer"):
            if await ui.tap(candidate):
                pressed = True
                break
        await ctx.assert_that(pressed, "no temperature control found on the detail screen",
                              node="node2", severity="warn")
        await ui.rotate(1)
        await ctx.sleep(1.0, why="rotated during the command")
        await ui.rotate(0)
        await ui.home()
        await ctx.sleep(1.0, why="app backgrounded during the command")
        await ui.launch()
        await ctx.sleep(1.0, why="app foregrounded again")

        dump = await remote.dump()
        commands = dump.get("commands") or []
        failed = [c for c in commands if c.get("failed")]
        await ctx.assert_that(not failed, f"{len(failed)} command(s) failed during UI driving: "
                              f"{failed[:2]}", node="node2",
                              evidence={"commands": commands[:5]})
        cancelled = [c for c in commands
                     if c.get("stage") not in ("done", "failed") and
                     "cancel" in str(c.get("error") or "").lower()]
        await ctx.assert_that(not cancelled, f"{len(cancelled)} command(s) cancelled by the UI "
                              f"change", node="node2", evidence={"commands": cancelled[:2]})
        if commands:
            await c.assert_stages(ctx, commands[-1], remote, heater=label, expect_writing=False)
        await ctx.assert_that(True, "ui_scope completed", node="node2")


async def _terminal(node, cid):
    cmd = await node.get(f"/api/commands/{cid}")
    return cmd if (cmd.get("done") or cmd.get("failed")) else False


SCENARIO = UiScope()
