"""Helpers shared by the scenario modules.

Everything is written against `RunContext` (harness/run.py) so the same scenario works with real
emulators and with FakeNode.
"""
from harness.invariants import (STAGE_INDEX, pipeline_stages,  # noqa: F401 (re-exported)
                                stage_name, stage_order_problem)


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
    """CommandDto.stages -> [name]; the app's CommandStageDto uses `stage`."""
    return [stage_name(s) for s in (cmd.get("stages") or [])]


async def assert_stages(ctx, cmd, node, heater=None, expect_writing=True):
    """Command stages advance through the documented pipeline (retries may restart at connecting)."""
    raw = stage_names(cmd)
    names = pipeline_stages(raw)
    problem = stage_order_problem(names)
    ok = problem is None
    await ctx.assert_that(ok, f"command stages out of order ({problem}): {raw}", node=node.name,
                          heater=heater, evidence={"stages": raw})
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


def hub_heater(hub_dto, label):
    """One HubHeaterDto from GET /api/hub (health counters and age for a heater)."""
    for heater in (hub_dto or {}).get("heaters") or []:
        if heater.get("label") == label:
            return heater
    return {}


def reading_count(hub_dto, label):
    """(okCount, lastOkTs) for a heater, from the hub's own /api/hub document."""
    heater = hub_heater(hub_dto, label)
    return heater.get("okCount") or 0, heater.get("lastOkTs")


def remote_connection(dump):
    """RemoteRepository.ConnectionState out of a node dump."""
    return ((dump or {}).get("remote") or {}).get("connection") or {}


def remote_online(dump):
    return bool(remote_connection(dump).get("online"))


def remote_down(dump):
    conn = remote_connection(dump)
    return (not conn.get("online")) and bool(conn.get("lastError"))


def remote_cache_points(dump, label):
    """The remote's history cache for one heater, oldest first (unix second ts)."""
    remote = (dump or {}).get("remote") or {}
    points = (remote.get("cachePoints") or {}).get(label) or []
    return sorted(points, key=lambda r: r.get("ts") or 0)


def remote_backfill_rows(dump):
    """How many history rows the remote's cache holds (the app has no separate backfill counter)."""
    remote = (dump or {}).get("remote") or {}
    explicit = remote.get("backfillRows") or (remote.get("backfill") or {}).get("rows")
    if explicit:
        return explicit
    per_heater = (remote.get("cache") or {}).get("perHeater") or {}
    return sum(int(v or 0) for v in per_heater.values())


