"""network_churn: the hub must keep answering while Android reports network changes.

No retries here on purpose: a refused or cut request is exactly what a remote phone sees.
"""
import asyncio

import aiohttp

from harness.scenarios import common as c
from harness.scenarios.base import NodeSpec, Scenario


class NetworkChurn(Scenario):
    name = "network_churn"
    description = "toggle Wi-Fi under the hub and require every HTTP request to succeed"
    poll_seconds = 15.0
    timeout_s = 180.0

    def build(self, node_count=None):
        return [NodeSpec("node1", heaters="all")]

    async def run(self, ctx):
        hub = ctx.node("node1")
        await c.wait_readings(ctx, hub)
        if not hasattr(hub, "adb"):
            return
        await ctx.sleep(8, why="startup network callbacks settle")
        stop = asyncio.Event()
        total, failed = 0, []

        async def hammer():
            nonlocal total
            headers = {"Authorization": f"Bearer {hub.token}"}
            while not stop.is_set():
                total += 1
                try:
                    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=8)) as s:
                        async with s.get(hub.url + "/api/status", headers=headers) as res:
                            await res.read()
                            if res.status != 200:
                                failed.append(str(res.status))
                except Exception as e:  # noqa: BLE001
                    failed.append(type(e).__name__)
                await asyncio.sleep(0.25)

        task = asyncio.create_task(hammer())
        for _ in range(5):
            await hub.adb.shell("svc", "wifi", "disable")
            await ctx.sleep(4, why="network lost")
            await hub.adb.shell("svc", "wifi", "enable")
            await ctx.sleep(4, why="network back")
        stop.set()
        await task
        await ctx.assert_that(not failed, f"{len(failed)}/{total} requests failed during network changes",
                              node="node1", evidence={"errors": failed[:10], "total": total})


SCENARIO = NetworkChurn()
