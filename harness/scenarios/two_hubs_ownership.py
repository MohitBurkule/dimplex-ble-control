"""two_hubs_ownership: two hubs, one owner per heater, forwarding, RSSI flips, partition + heal.

The radio itself guarantees a single link per heater; this scenario checks that the hubs agree on
ownership, that the non-owner forwards commands, that ownership follows RSSI, and that a partition
never produces two connections.
"""
from harness.scenarios import common as c
from harness.scenarios.base import NodeSpec, Scenario

HEATERS = ["Living room", "Store room"]


class TwoHubsOwnership(Scenario):
    name = "two_hubs_ownership"
    description = "2 hubs: one owner per heater, forwarding, RSSI flips, partition then heal"
    poll_seconds = 0.5
    # ownership is re-evaluated every 2 minutes in the app (HubRuntime.refreshOwnership loop), so
    # every ownership change needs up to one full period before both hubs agree
    owner_timeout = 150.0
    timeout_s = 700.0

    def build(self, node_count=None):
        return [
            NodeSpec("node1", heaters=HEATERS),
            NodeSpec("node2", heaters=HEATERS),
        ]

    async def run(self, ctx):
        one, two = ctx.node("node1"), ctx.node("node2")
        a, b = ctx.addr(HEATERS[0]), ctx.addr(HEATERS[1])
        ctx.expectations["probe_hub_ports"] = True

        def split(strong: str):
            """Give heater A to `strong` and heater B to the other hub."""
            weak = "node2" if strong == "node1" else "node1"
            return [
                ctx.rssi(strong, a, -45), ctx.rssi(strong, b, -75),
                ctx.rssi(weak, a, -75), ctx.rssi(weak, b, -45),
            ]

        for coro in split("node1"):
            await coro
        await c.wait_readings(ctx, one, HEATERS)
        await c.wait_readings(ctx, two, HEATERS)
        t = self.owner_timeout
        await c.wait_owner(ctx, one, HEATERS[0], "node1", timeout=t)
        await c.wait_owner(ctx, two, HEATERS[0], "node1", timeout=t)
        await c.wait_owner(ctx, one, HEATERS[1], "node2", timeout=t)
        await c.wait_owner(ctx, two, HEATERS[1], "node2", timeout=t)

        # a command to the non-owner is forwarded and mirrored
        cmd = await ctx.command(two, HEATERS[0], "temp", {"temp": 23})
        await ctx.assert_that(cmd.get("done"), f"forwarded command failed: {cmd}", node="node2",
                              heater=HEATERS[0], evidence={"cmd": cmd})
        await ctx.assert_that(cmd.get("ownerHub") == "node1",
                              f"command handled by {cmd.get('ownerHub')}, expected node1",
                              node="node2", heater=HEATERS[0])
        heater, _ = await c.radio_heater(ctx, HEATERS[0])
        await ctx.assert_that(heater and heater.get("target") == 23,
                              f"radio target {heater and heater.get('target')} != 23",
                              heater=HEATERS[0], evidence=heater)

        # ownership follows RSSI
        await ctx.rssi("node1", a, -85)
        await ctx.rssi("node2", a, -40)
        await c.wait_owner(ctx, two, HEATERS[0], "node2", timeout=t)
        await c.wait_owner(ctx, one, HEATERS[0], "node2", timeout=t)

        # partition: neither hub can see the other, so both claim everything for a while
        await ctx.proxy_fault("node1", {"kind": "down"})
        await ctx.proxy_fault("node2", {"kind": "down"})
        await ctx.sleep(3, why="partition, both hubs alone")
        state = await ctx.state()
        await ctx.assert_that(not state.get("violations"),
                              f"radio reported violations during the partition: "
                              f"{state.get('violations')}", evidence={"violations":
                                                                     state.get("violations")})
        hits = [op for op in ctx.radio_ops if op.get("result") == "busy"]
        await ctx.assert_that(True, f"partition: {len(hits)} busy connects (expected, not a "
                              f"violation)", severity="info")

        # heal and settle
        await ctx.proxy_fault("node1", None)
        await ctx.proxy_fault("node2", None)
        await c.wait_owner(ctx, one, HEATERS[0], "node2", timeout=t)
        await c.wait_owner(ctx, two, HEATERS[1], "node2", timeout=t)
        final = await ctx.state()
        owners = {}
        for name, node in ctx.nodes.items():
            for label in HEATERS:
                owners.setdefault(label, set()).add(await c.owner_of(ctx, node, label))
        for label, seen in owners.items():
            await ctx.assert_that(len(seen - {None}) == 1,
                                  f"{label}: hubs disagree on the owner: {sorted(seen)}",
                                  heater=label, evidence={"owners": sorted(seen)})
        await ctx.assert_that(not final.get("violations"),
                              f"radio violations: {final.get('violations')}",
                              evidence={"violations": final.get("violations")})

        # exactly one connection per heater at any moment: walk the op log
        held = {}
        clashes = 0
        for op in ctx.radio_ops:
            if op.get("result") != "ok":
                continue
            if op.get("op") == "connect":
                if held.get(op["addr"]) not in (None, op["hub"]):
                    clashes += 1
                held[op["addr"]] = op["hub"]
            elif op.get("op") == "disconnect" and held.get(op.get("addr")) == op.get("hub"):
                held.pop(op["addr"], None)
        await ctx.assert_that(clashes == 0,
                              f"{clashes} connect(s) succeeded while another hub held the link",
                              evidence={"clashes": clashes})

        await ctx.assert_that(True, "two_hubs_ownership completed")


SCENARIO = TwoHubsOwnership()
