"""Helpers shared by the scenario modules.

Everything is written against `RunContext` (harness/run.py) so the same scenario works with real
emulators and with FakeNode.
"""
from harness.invariants import STAGE_INDEX


async def status(ctx, node):
    return await node.get("/api/status")


def heater_entry(status_dto, label):
    for entry in status_dto.get("heaters", []):
        if entry.get("label") == label:
            return entry
    return None


async def reading(ctx, node, label):
    entry = heater_entry(await status(ctx, node), label)
    return (entry or {}).get("reading")


async def wait_readings(ctx, node, labels=None, timeout=45.0):
    """Wait until every requested label has a reading in this hub's /api/status."""
    labels = list(labels or ctx.labels)

    async def ready():
        dto = await status(ctx, node)
        return all((heater_entry(dto, label) or {}).get("reading") for label in labels)

    await ctx.wait_until(ready, timeout=timeout, what=f"{node.name}: readings for {labels}")
    return await status(ctx, node)


async def wait_owner(ctx, node, label, owner, timeout=30.0):
    async def ready():
        entry = heater_entry(await status(ctx, node), label)
        return (entry or {}).get("ownerHubName") == owner

    await ctx.wait_until(ready, timeout=timeout, what=f"{node.name}: {label} owned by {owner}")
    return (heater_entry(await status(ctx, node), label) or {})


async def owner_of(ctx, node, label):
    entry = heater_entry(await status(ctx, node), label)
    return (entry or {}).get("ownerHubName")


async def history(ctx, node, label, hours=1):
    data = await node.get(f"/api/history?heater={quote(label)}&hours={hours}")
    return (data if isinstance(data, list) else data.get("history")) or []


async def wait_history_rows(ctx, node, label, count, timeout=45.0):
    async def ready():
        return len(await history(ctx, node, label)) >= count

    await ctx.wait_until(ready, timeout=timeout,
                         what=f"{node.name}: {count} history rows for {label}")
    return await history(ctx, node, label)


def quote(text):
    from urllib.parse import quote as q
    return q(str(text), safe="")


def stage_names(cmd):
    return [s.get("name") for s in (cmd.get("stages") or [])]


async def assert_stages(ctx, cmd, node, heater=None, expect_writing=True):
    """Command stages are a monotonic subsequence of the documented pipeline."""
    names = stage_names(cmd)
    ok = True
    last = -1
    for name in names:
        idx = STAGE_INDEX.get(name)
        if idx is None:
            await ctx.assert_that(False, f"unknown command stage {name!r}: {names}",
                                  node=node.name, heater=heater, evidence={"cmd": cmd})
            return False
        if idx <= last:
            ok = False
            break
        last = idx
    await ctx.assert_that(ok, f"command stages out of order: {names}", node=node.name,
                          heater=heater, evidence={"stages": names})
    await ctx.assert_that(names and names[0] == "received", f"command did not start with "
                          f"received: {names}", node=node.name, heater=heater)
    await ctx.assert_that(names and names[-1] == "done", f"command did not reach done: {names}",
                          node=node.name, heater=heater)
    if expect_writing:
        await ctx.assert_that("writing" in names, f"command never wrote: {names}",
                              node=node.name, heater=heater)
    return ok


async def radio_heater(ctx, label):
    state = await ctx.state()
    for heater in state.get("heaters", []):
        if heater.get("label") == label:
            return heater, state
    return None, state


def reading_count(dump, label):
    for heater in (dump or {}).get("heaters", []):
        if heater.get("label") == label:
            health = heater.get("health") or {}
            return health.get("okCount") or 0, health.get("lastOkTs")
    return 0, None


