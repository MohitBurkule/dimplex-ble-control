# Harness findings against the real app

Every scenario in `harness/scenarios/` was run against the **real debug APK in real emulators**
(`python harness/run.py <scenario> --poll-seconds 15`, `pollSeconds` is clamped to 15 s by
`Settings.pollSeconds`, so that is the fastest a run can poll). This file records what the app did
wrong (with evidence and a hypothesis) and, separately, which harness assumptions had to change
because they did not match the app.

Run directory of every quoted piece of evidence: `harness/out/<timestamp>-<scenario>/`
(`timeline.jsonl`, `report.html`, `summary.json`, `logcat/<node>-logcat.txt`).

---

## Findings (app behaviour that a contract invariant caught)

### F1 — a `/api/status` request handler never returns (stuck hub coroutine)

* **Scenario:** `poll_stall` (run `20261208-231322-poll_stall`)
* **Invariant:** `spans_balanced` — *"Every span that begins also ends"*
  (`node1: span 'http.in' never ended`)
* **Evidence**
  * `summary.json` evidence span: `{"t":1796771694250,"node":"node1","th":"DefaultDispatcher-worker-8","k":"b","name":"http.in","id":188,"p":null,"kv":{"method":"GET","path":"/api/status","from":"127.0.0.1"}}`
    i.e. 23:14:54.250, span id 188, `GET /api/status`.
  * `logcat/node1-logcat.txt`: the only line carrying `"id":188` is that begin line. There is **no**
    matching `k:"e"` line up to the last collected line (23:15:03.648), while the same process
    (pid 2858) kept serving other requests — e.g. span 237 (`GET /api/status`) began and ended
    23:15:03.643 → 23:15:03.648 (5 ms), span 189/190 likewise ended within 6 ms.
  * So the handler for 188 was still suspended ≥ 13 s after it started, and the process was healthy
    otherwise: not a logcat gap, not a crash, not a reboot.
* **Hypothesis:** `HubServer.serve` runs `Trace.span("http.in") { routeNow(...) }`; for
  `/api/status` that is `routeNow → statusJson → HubRuntime.mergedStatus` (`HubServer.kt:203`).
  `mergedStatus` hops to `Dispatchers.IO` (`HubRuntime.kt:566`) and per heater calls
  `app.db.readings().latest()`, `app.db.rssi().latestRssi()` and `avgRoomTempFor()`
  (`HubRuntime.kt:512-527`). Any of those Room suspending queries can stay parked if the query
  executor is starved; nothing in the path has a timeout, so the coroutine (and the socket) is
  leaked until the client or the process dies. The `Dispatchers.IO` hop inside
  `withContext` means the accept-side coroutine is at the mercy of the IO pool, which the BLE poll
  cycle is also using at that moment (the stalled heater was in its third connect attempt during
  this window, see the `connect timeout` in the same run's `/api/hub` evidence).
* **Why it is a real problem:** each occurrence costs a parked coroutine and an open socket; a client
  that retries (the remote app polls every 10 s) will accumulate them. `no_crashes` stays green, so
  only the span bookkeeping shows it.
* **Repro:** `harness/.venv/bin/python harness/run.py poll_stall --poll-seconds 15` and check
  `summary.json` for a `spans_balanced` issue (the window is the poll cycle right after a
  `hang_connect` fault is injected).
* **Reproduction rate:** intermittent. Seen in 1 of 2 identical real runs
  (`20261208-231322-poll_stall` failed, `20261208-234349-poll_stall` passed with 1 182 timeline rows
  and no leaked `http.in` span). The invariant was left in place for both runs — nothing was
  relaxed; the passing run simply did not hit the window.

### F2 — hub dropped requests on every network change (FIXED)

* **Scenario:** `network_churn`: Wi-Fi toggled 5 times, 14 of 141 requests failed (`ServerDisconnectedError`).
* **Cause:** `TrackerService.interfacesChanged` closed the `0.0.0.0` listening socket on every network
  callback, then waited 2 s before re-binding. First filed below as harness correction 12.
* **Fix:** no re-bind; only restart a dead accept loop. Rerun: no failed requests.

---

## Harness corrections (the app was right, the harness assumed something else)

These were genuine harness bugs: wrong field names, wrong units, impossible timing. Each is fixed in
the code; nothing in the invariant set was weakened (the retry rule below is applied because the app
documents stages as a *history*, not a monotone cursor — see `CommandTracker` KDoc).

1. **Command id field.** `POST /api/heater/<label>/<what>` answers `202` with a `CommandDto` whose
   id is `commandId` (`CommandDto` in `hub/CommandTracker.kt`), not `id`. `run.py` now reads
   `commandId` (falling back to `id`), and `FakeHub` serves the same DTO.
2. **Units.** `/api/status` readings and `/api/history` rows carry unix **seconds**
   (`HubDto.kt:readingDto`, `r.ts / 1000`). The scenario code used `…/1000` on a seconds value when
   computing the cache span (`history_backfill`), which reported "cache only covers 0.2s"; it now
   goes through `invariants.ts_ms`.
3. **Bare lists.** `/api/history` and `/api/logs` are JSON arrays (`HubServer.history`, `HubServer.logs`),
   not `{"history": …}` / `{"logs": …}`. `common.history`, `basic_local`, `poll_stall` and
   `tailscale_flap` now read lists, and `FakeHub` returns lists.
4. **`/api/hubs`** is `{"hubs":[HubDto…],"inReach":[…]}`, and a hub's display name is `hubName`
   (not `hub`); the `/api/hub` assertions and `FakeHub.hubs_dto()` were updated.
5. **A remote-only phone serves no HTTP.** `DebugReceiver.start` stops `TrackerService` when
   `remoteEnabled` (`DebugReceiver.kt:169-176`) and the hub server lives in that service, so a
   remote node answers neither `/api/*` nor `/debug/health` — everything about it comes from the
   `dump` broadcast. Waiting for `/debug/health` on such a node could never succeed
   (`Node.serves_hub`, `EmulatorNode.wait_started`), the invariants skip non-hub nodes, and
   `remote_control` reads the remote's own view from `dump.remote.heaters`.
6. **`dump` is wrapped.** The broadcast reply is `{ok, state:{…}}`; `EmulatorNode.dump` returned the
   envelope, so `dump["remote"]` was always empty. It now returns the state document.
7. **Peer/remote URLs inside an emulator.** Route URLs handed to a node must use `10.0.2.2`
   (`RunContext.route_url`); the driver itself reaches the same route through `127.0.0.1`
   (`RunContext.host_route_url`, used by `remote_control`).
8. **Ownership period.** `HubRuntime.refreshOwnership` runs every 2 minutes, so an ownership change
   needs up to one period: `two_hubs_ownership`/`history_backfill` wait up to 150 s per change, and a
   hub only has history for heaters it owns.
9. **Remote-reconnect bound.** `remote_reconnect` measured the outage length instead of the recovery
   time. It is now measured from the moment the scenario cleared its proxy fault (the last
   `fault: null` event), which is what "recovers on its own" means.
10. **Crash scanning noise.** The emulator logcat carries every process; a `systemui` ANR on a loaded
    host was reported as an app crash. `scan_crashes` now only counts evidence that names
    `com.mohit.dimplex` (crash block process line, `ANR in <pkg>`) or comes from a pid that emitted
    DIMTRACE (`trace_pids`).
11. **Command stages are a history.** A retried command records `connecting` again
    (`HeaterController.withHeater` retries on a fresh connection) and a *forwarding* hub records the
    owner's stages as `owner: <stage>` plus its own `done`
    (`HubServer.startForward`/`mirror`, `CommandTracker.OWNER_PREFIX`). The check now follows the
    owner's stream and allows a restart at `connecting`; a repeat anywhere else, or a backwards step
    to another stage, is still a finding.
12. **Transient connection failures** were not expected after all: see F2.
13. **`mid_command_drop`** allows the periodic poll to consume one injected drop (`count=2`), because
    the scenario is about the *command* retrying, not about the poll.
14. **`poll_stall` observation window** is scaled to the poll interval: the app polls heaters one
    after another inside a cycle and retries a failed connect three times, so a hung heater delays
    the whole cycle and the healthy heater's turn comes in the next one.
15. **`DebugReceiver` replies** are validated by the `seq` the app echoes back
    (`emulators._answers`); a stale `debug-reply-*.json` can no longer be mistaken for the current
    reply.

`harness/fakehub.py` was rewritten to serve exactly these shapes (seconds, bare lists, `CommandDto`
with `commandId`, `HubDto` with `hubName`, `HubsDto`, and an app-shaped `dump` including
`remote.connection`, `remote.cachePoints` and `hub.poll`), so `--fake` stays a valid dry run;
`pytest sim harness/tests` is green.

---

## App changes (debug surface only, no production behaviour)

Neither of these changes behaviour; both only expose state that already exists, for the harness.

1. `android/app/src/debug/.../DebugDump.kt`: `remote.cachePoints` — every point of
   `RemoteCache` per heater (`RemoteCache.range`, the app's own query), capped at 2 000 points per
   heater. `history_backfill` needs it to check gaps and cross-hub duplicates inside the remote's
   cache; `remote.cache.perHeater` only carries counts.
2. No changes to `android/app/src/main`.
