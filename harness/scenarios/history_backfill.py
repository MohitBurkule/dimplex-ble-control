"""history_backfill: a remote that joined late ends up with complete, deduplicated history.

The hub runs with a fast time_scale so readings differ, two hubs split ownership so their stored
history overlaps, and the remote's path is down while the history accumulates. When the path comes
back the remote backfills its cache and the scenario checks for gaps and duplicates.
"""
from harness.invariants import ts_ms
from harness.scenarios import common as c
from harness.scenarios.base import NodeSpec, Scenario

LABELS = ["Living room", "Store room"]


class HistoryBackfill(Scenario):
    name = "history_backfill"
    description = "remote joins late: cache complete, deduped across 2 hubs, gaps filled"
    poll_seconds = 0.5
    # pollSeconds is 15 s in a real run, so "history piles up" takes minutes, not seconds
    rows_while_away = 5
    timeout_s = 420.0

    def build(self, node_count=None):
        return [
            NodeSpec("node1", heaters=LABELS),
            NodeSpec("node2", heaters=LABELS),
            NodeSpec("node3", heaters=[], remote="node1"),
        ]

    async def run(self, ctx):
        hub, hub2, remote = ctx.node("node1"), ctx.node("node2"), ctx.node("node3")
        a, b = ctx.addr(LABELS[0]), ctx.addr(LABELS[1])

        # a fast clock so the readings actually move while the remote is away
        for label in LABELS:
            await ctx.heater_config(label, time_scale=120.0, target=23, mode="manual")
        # split ownership: node1 owns Living room, node2 owns Store room
        for coro in (ctx.rssi("node1", a, -45), ctx.rssi("node2", a, -80),
                     ctx.rssi("node1", b, -80), ctx.rssi("node2", b, -45)):
            await coro
        await c.wait_readings(ctx, hub, LABELS)
        await c.wait_readings(ctx, hub2, LABELS)
        # ownership is re-evaluated every 2 minutes: a hub only stores history for what it owns,
        # so wait until each hub actually owns its heater before the outage
        await c.wait_owner(ctx, hub, LABELS[0], "node1", timeout=150)
        await c.wait_owner(ctx, hub2, LABELS[1], "node2", timeout=150)

        # the remote loses its path, then history piles up
        await ctx.proxy_fault("node1", {"kind": "down"})
        await ctx.wait_until(lambda: _down(remote), timeout=20, what="remote offline")
        await c.wait_history_rows(ctx, hub, LABELS[0], self.rows_while_away, timeout=150)
        await c.wait_history_rows(ctx, hub2, LABELS[1], self.rows_while_away, timeout=150)

        # path returns: the remote reconnects and backfills
        await ctx.proxy_fault("node1", None)
        await ctx.wait_until(lambda: _connected(remote), timeout=30, what="remote back online")

        # let both hubs keep history for both heaters: flip ownership for a few seconds, so the
        # remote's merged backfill really mixes rows from two hubs for one label
        for coro in (ctx.rssi("node1", b, -40), ctx.rssi("node2", a, -40)):
            await coro
        await ctx.sleep(3, why="both hubs record the other heater")
        for coro in (ctx.rssi("node1", b, -80), ctx.rssi("node2", a, -80)):
            await coro
        await ctx.wait_until(lambda: _backfilled(remote), timeout=40, what="backfill ran")

        for label in LABELS:
            rows = await ctx.wait_until(lambda: _cache_rows(remote, label, 3), timeout=40,
                                        what=f"remote cache for {label}")
            ts = [r["ts"] for r in rows]
            await ctx.assert_that(ts == sorted(ts), f"{label}: cache ts not increasing",
                                  node="node3", heater=label, evidence={"ts": ts[:8]})
            await ctx.assert_that(len(set(ts)) == len(ts), f"{label}: duplicate ts in cache",
                                  node="node3", heater=label,
                                  evidence={"dups": len(ts) - len(set(ts))})
            # the API reports unix seconds, so the span is measured through the ms helper
            span = (ts_ms(max(ts)) - ts_ms(min(ts))) / 1000.0 if ts else 0
            await ctx.assert_that(span >= 2 * ctx.poll_seconds,
                                  f"{label}: cache only covers {span:.1f}s", node="node3",
                                  heater=label, evidence={"rows": len(ts), "spanSec": span})

        # the hub's own history is strictly increasing (it may legitimately start late for a
        # heater it did not own yet, which is what the remote's backfill covers)
        for label in LABELS:
            rows = await c.history(ctx, hub, label, hours=1)
            ts = [r["ts"] for r in rows]
            await ctx.assert_that(ts == sorted(ts) and len(set(ts)) == len(ts),
                                  f"{label}: hub history not strictly increasing",
                                  node="node1", heater=label, evidence={"rows": len(ts)})

        # the remote's merged cache is what the chart draws: no big hole inside its coverage
        limit_ms = (2 * ctx.poll_seconds + max(5.0, ctx.poll_seconds)) * 1000
        for label in LABELS:
            rows = await _cache_rows(remote, label, 1) or []
            gaps = [(x["ts"], y["ts"]) for x, y in zip(rows, rows[1:])
                    if ts_ms(y["ts"]) - ts_ms(x["ts"]) > limit_ms]
            await ctx.assert_that(not gaps, f"{label}: {len(gaps)} gap(s) in the remote cache",
                                  node="node3", heater=label,
                                  evidence={"gaps": gaps[:3], "rows": len(rows)})

        # dedupe across both hubs: the remote's cache must not contain two rows for one timestamp
        dump = await remote.dump()
        dups = {}
        for label in LABELS:
            rows = c.remote_cache_points(dump, label)
            dups[label] = len(rows) - len({r.get("ts") for r in rows})
        await ctx.assert_that(all(v == 0 for v in dups.values()),
                              f"duplicate timestamps across hubs: {dups}", node="node3",
                              evidence=dups)
        await ctx.assert_that(True, "history_backfill completed", node="node3")


async def _connected(node):
    return c.remote_online(await node.dump())


async def _down(node):
    return c.remote_down(await node.dump())


async def _backfilled(node):
    return c.remote_backfill_rows(await node.dump()) >= 1


async def _cache_rows(node, label, minimum):
    rows = c.remote_cache_points(await node.dump(), label)
    return rows if len(rows) >= minimum else False


SCENARIO = HistoryBackfill()
