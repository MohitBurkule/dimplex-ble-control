"""basic_local: one hub, four heaters with two-word labels, every endpoint exercised.

Regression cover for the '+' vs space label encoding: "Living room" and "Store room" must work for
status, history, logs and heater commands.
"""
from harness.scenarios import common as c
from harness.scenarios.base import NodeSpec, Scenario


class BasicLocal(Scenario):
    name = "basic_local"
    description = "1 hub + 4 heaters (two-word labels): readings, history, every endpoint, commands"
    poll_seconds = 1.0
    timeout_s = 180.0

    def build(self, node_count=None):
        return [NodeSpec("node1", heaters="all")]

    async def run(self, ctx):
        hub = ctx.node("node1")
        ctx.expectations["probe_hub_ports"] = True
        await c.wait_readings(ctx, hub)
        status = await c.status(ctx, hub)

        labels = [h["label"] for h in status["heaters"]]
        await ctx.assert_that(sorted(labels) == sorted(ctx.labels),
                              f"status labels {labels} != configured {ctx.labels}",
                              node="node1", evidence={"status": labels})
        await ctx.assert_that(int(status.get("interval") or 0) == int(round(ctx.poll_seconds)),
                              f"interval {status.get('interval')} != pollSeconds "
                              f"{ctx.poll_seconds}", node="node1")
        two_word = [label for label in ctx.labels if " " in label]
        await ctx.assert_that(len(two_word) >= 2,
                              f"expected two-word labels, got {ctx.labels}", node="node1")

        for label in ctx.labels:
            rows = await c.wait_history_rows(ctx, hub, label, 1, timeout=30)
            ts = [r["ts"] for r in rows]
            await ctx.assert_that(ts == sorted(ts), f"{label}: history not time ordered",
                                  node="node1", heater=label, evidence={"ts": ts[:5]})
            logs = await hub.get(f"/api/logs?heater={c.quote(label)}&limit=20")
            await ctx.assert_that(isinstance(logs, list) and bool(logs),
                                  f"{label}: /api/logs returned no event rows: {logs!r:.200}",
                                  node="node1", heater=label,
                                  evidence={"logs": logs[:3] if isinstance(logs, list) else logs})
            entries = [e for e in (await c.status(ctx, hub))["heaters"]
                       if e["label"] == label]
            await ctx.assert_that(entries and entries[0].get("reading"),
                                  f"{label}: no reading in /api/status", node="node1",
                                  heater=label)

        hubs = await hub.get("/api/hubs")
        names = [h.get("hubName") for h in hubs.get("hubs", [])]
        await ctx.assert_that("node1" in names, f"/api/hubs does not list this hub: {names}",
                              node="node1")
        dto = await hub.get("/api/hub")
        await ctx.assert_that(len(dto.get("heaters") or []) == len(ctx.labels),
                              f"/api/hub lists {len(dto.get('heaters') or [])} heaters",
                              node="node1")

        # Space-encoded labels must reach the radio (the '+' regression).
        living = ctx.labels[0]
        cmd = await ctx.command(hub, living, "temp", {"temp": 22})
        await ctx.assert_that(cmd.get("done") and not cmd.get("failed"),
                              f"temp command for {living!r} failed: {cmd}", node="node1",
                              heater=living)
        await c.assert_stages(ctx, cmd, hub, heater=living)
        heater, _ = await c.radio_heater(ctx, living)
        await ctx.assert_that(heater and heater.get("target") == 22,
                              f"radio target {heater and heater.get('target')} != 22",
                              node="node1", heater=living, evidence=heater)

        store = ctx.labels[1]
        cmd = await ctx.command(hub, store, "mode", {"mode": "eco"})
        await ctx.assert_that(cmd.get("done") and not cmd.get("failed"),
                              f"mode command for {store!r} failed: {cmd}", node="node1",
                              heater=store)
        await c.assert_stages(ctx, cmd, hub, heater=store)
        heater, _ = await c.radio_heater(ctx, store)
        await ctx.assert_that(heater and heater.get("mode") in ("eco", "manual"),
                              f"radio mode {heater and heater.get('mode')} after eco",
                              node="node1", heater=store, evidence=heater)

        # a refresh command is terminal and refreshes the reading
        before = (await c.reading(ctx, hub, living)) or {}
        cmd = await ctx.command(hub, living, "refresh", {})
        await ctx.assert_that(cmd.get("done"), f"refresh failed: {cmd}", node="node1",
                              heater=living)
        await c.assert_stages(ctx, cmd, hub, heater=living, expect_writing=False)
        after = (await c.reading(ctx, hub, living)) or {}
        await ctx.assert_that((after.get("ts") or 0) >= (before.get("ts") or 0),
                              "refresh did not produce a newer reading", node="node1",
                              heater=living, evidence={"before": before, "after": after})

        await ctx.assert_that(True, "basic_local completed", node="node1")


SCENARIO = BasicLocal()
