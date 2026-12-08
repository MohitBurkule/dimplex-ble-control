# Dimplex harness

Runs the **real** Android app (debug APK) in headless emulators as hubs and remotes, with every
Bluetooth heater simulated by a host-side radio that speaks the real Dimplex GATT bytes. Traces,
radio operations, network faults and driver actions are merged into one timeline and checked against
the invariants in [`CONTRACT.md`](CONTRACT.md).

Everything here is the Python side. The Android side (the `HeaterRadio` seam, `TcpRadio`,
`DebugReceiver`, `Trace`) lives under `android/app/src/{main,debug}` and is built separately.

```
harness/
  run.py           driver: radio + proxy + nodes + scenario + report (the only entry point you need)
  radio.py         TCP :9100 radio (section 1) and its HTTP control API (:9101, section 2)
  netproxy.py      TCP proxy with faults + control API (:9102, section 3)
  emulators.py     emulator fleet, adb, logcat/trace collection, DebugReceiver, uiautomator
  nodes.py         node abstraction: EmulatorNode (real APK) and FakeNode (in-process Python hub)
  fakehub.py       the Python stand-in for the app: section-1 radio client + real hub HTTP API
  report.py        timeline.jsonl, self-contained report.html, summary.json, console summary
  invariants.py    every invariant from contract section 8, evaluated continuously and at the end
  scenarios/       one module per scenario; `common.py` has the shared helpers
  model.py         thin re-export of sim/heater_model.py
  tests/           pytest: radio, netproxy, nodes, emulators, report, invariants, driver CLI
sim/
  heater_model.py  Heater state machine + GATT layer (GattPeripheral);
                   shared by sim/heater_sim.py (BlueZ) and harness/radio.py
```

## Quick start: no emulator needed

`--fake` replaces each phone with `FakeNode`: a Python hub that talks the real radio protocol and
serves the real hub HTTP API (same JSON shapes as the app: unix seconds, bare `history`/`logs`
lists, `CommandDto.commandId`, `HubDto.hubName`, `HubsDto`, and a `dump` with the app's
`remote.connection` / `remote.cachePoints` / `hub.poll` sections). It is a dry run, not a second
implementation of the app: under `chaos_soak`/`poll_stall` the Python hub's own serialisation (one
blocking op per connection, no per-heater timeout) can leave a heater unrefreshed longer than the
freshness bound, which the invariants then report against the *fake*. The same scenarios pass
against the real APK; treat those two scenarios' fake-mode findings as fake-hub timing artifacts.
Same driver, same scenarios, same report.

```bash
cd <repo>
python3 -m venv harness/.venv
harness/.venv/bin/pip install -r harness/requirements.txt

harness/.venv/bin/python harness/run.py --list
harness/.venv/bin/python harness/run.py basic_local --fake
harness/.venv/bin/python harness/run.py all --fake --minutes 0.3
```

A run writes `harness/out/<timestamp>-<scenario>[-fake]/{timeline.jsonl,report.html,summary.json}`,
prints a short summary, and exits non-zero when an invariant failed. `harness/out/` is git-ignored.

## Real emulators

Toolchain (also the defaults in `harness/emulators.py`):

```bash
export JAVA_HOME=$HOME/toolchain/jdk-17.0.21.1+2
export ANDROID_HOME=$HOME/toolchain/sdk
export ANDROID_AVD_HOME=$HOME/toolchain/avd
export JAVA_TOOL_OPTIONS=-Djava.net.preferIPv4Stack=true
export PATH=$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH
```

Build the app, then run a scenario:

```bash
cd android && ./gradlew :app:assembleDebug && cd ..
python harness/run.py basic_local
python harness/run.py all --minutes 2 --seed 3
```

The driver installs `android/app/build/outputs/apk/debug/app-debug.apk`; if it is missing it prints
the gradle command and stops (exit code 2) instead of failing halfway through a run.

Emulators start read-only from AVD `node0` on ports **5560, 5562, 5564, …** so several share one
image. Port 5554 belongs to another agent and is refused; nothing here ever calls `pkill` — every
process is stopped by its own PID. Flags: `-read-only -no-window -no-audio -no-snapshot
-no-boot-anim -gpu swiftshader_indirect -memory 1536`.

Verified on this machine: a second emulator from `node0` needs the shared AVD to be free. When
another emulator (e.g. `emulator-5554`) holds it read-write, `-read-only` is refused with "Another
emulator instance is running". The harness then creates a private AVD from the same system image
(`avdmanager create avd -n harness-<port> -k <image> --force`, a second or two, the image itself is
shared) and boots that instead; `--no-avd-clone` turns the fallback off and makes the run fail with
that message instead. Per-node boot on this machine: ~37 s, and `adb forward`, logcat collection and
the debug broadcast (timing out cleanly when no app answers) were all exercised on it.

### Topology

```
             emulator node1 (10.0.2.2)                    host                          emulator node2
  app --TcpRadio--> 10.0.2.2:9100 ────────────────► radio.py :9100 ──► sim/heater_model.py
  app HubServer :8099 ◄── adb forward 9410 ── 127.0.0.1:9410
  app peer http://10.0.2.2:<route> ──► netproxy route "node1" (ephemeral) ──► 127.0.0.1:9410
```

* one radio for the whole run: every simulated heater, one connection per hub, RSSI matrix, faults;
* one netproxy route per node (ephemeral host port, printed at startup and used for the peers'
  URLs): the path peers and remotes dial, and where Tailscale faults are injected;
* one `adb forward` per node (`9410 + 2i`) so the driver reaches the hub API directly;
* `--nodes N` grows hub-count for scenarios that scale (`basic_local`, `chaos_soak`).

`FakeNode` uses the same topology, with `127.0.0.1` in place of `10.0.2.2` — so a scenario cannot
tell them apart and the fault paths are exercised in both modes.

## Reading the report

Open `harness/out/<run>/report.html` in a browser (it is self-contained: no CDN, no network).

* **Invariant violations** at the top: one card per finding, with severity, node, evidence and an
  *evidence: row N* link that jumps to the timeline row that produced it.
* **Swimlanes**: one strip per lane (`node:<name>`, `radio`, `proxy`, `driver`, `invariant`). Bars
  are span begins, events, state changes and violations; click one to jump to its row.
* **State timelines**: readings (room °C), targets, mode, connection owner and ownership per heater,
  built from trace `st` rows and radio `/state` samples.
* **Timeline**: every row, nested into expandable span trees (a span's children are indented under
  it, and the end row's duration appears next to the name). Filters: free text (matches name,
  detail, heater, uuid, value, result, kv), lane, kind, heater; `expand all` / `collapse all`;
  `clear`.

`timeline.jsonl` is the same data, one JSON object per line: `{i, t, lane, kind, name, node, k, id,
p, kv, heater, detail, ...}`. `summary.json` has the verdict, counts, per-node span/event/state
totals, unclosed spans, issues, and radio violations.

The console summary is short on purpose:

```
run 20261206-110221-basic_local-fake: PASS  (0.4s, 375 timeline rows)
  node1: 91 spans, 33 events, 28 states
report: harness/out/.../report.html
```

## Scenarios

| scenario | what it proves |
|---|---|
| `basic_local` | 1 hub, 4 heaters with two-word labels: readings land in status/history, every endpoint works per label (the `+` vs space regression), temp/mode/refresh commands reach the radio |
| `remote_control` | remote → hub through the network path: temp/mode/off/refresh, stages `received→queued→connecting→writing→verifying→done`, final radio state matches |
| `mid_command_drop` | link drops right after the write: command ends `done` via retry, never `failed`, trace shows attempt 1 failed and attempt 2 succeeded |
| `two_hubs_ownership` | exactly one owner per heater, zero radio two-connection violations, non-owner forwards commands, ownership follows RSSI, partition then heal |
| `tailscale_flap` | path flaps and blackholes: remote shows unreachable, auto-recovers within 15 s, hub keeps polling, hub Tailscale-down detection |
| `history_backfill` | remote joins late: cache complete and deduplicated across two hubs, gaps filled, hub history strictly increasing |
| `poll_stall` | one heater hangs: others keep refreshing, timeout is visible, the stalled heater recovers, no unrefreshed heater beyond the bound |
| `ui_scope` | drives the real UI (uiautomator/adb input): detail screen, controls, rotate, background/foreground during a command, no failed commands |
| `chaos_soak` | N minutes of seeded random faults over radio, proxy and RSSI, invariants checked throughout, then a clean recovery |

`--seed` makes `chaos_soak` (and any scenario that randomises) reproducible. `--minutes` sets the
soak length (default 2 min real, 0.5 min with `--fake`). `--poll-seconds` overrides every scenario's
poll interval, which is also the knob for making a run finish faster.

## Adding a scenario

1. Create `harness/scenarios/<name>.py` with one `SCENARIO` instance:

```python
from harness.scenarios import common as c
from harness.scenarios.base import NodeSpec, Scenario

class MyScenario(Scenario):
    name = "my_scenario"
    description = "one hub + one remote, the remote's hub link is dropped"
    poll_seconds = 0.5
    timeout_s = 180.0

    def build(self, node_count=None):          # the topology
        return [NodeSpec("node1", heaters=["Living room"]),
                NodeSpec("node2", heaters=[], remote="node1")]

    async def run(self, ctx):                  # the script
        hub, remote = ctx.node("node1"), ctx.node("node2")
        await c.wait_readings(ctx, hub, ["Living room"])
        await ctx.proxy_fault("node1", {"kind": "reset"})
        await ctx.wait_until(lambda: _down(remote), timeout=20, what="remote saw the reset")
        await ctx.proxy_fault("node1", None)
        await ctx.assert_that(await _fresh(ctx, hub, "Living room"), "reading after heal")
```

2. It is picked up automatically by `--list`, `run.py my_scenario` and `run.py all`.
3. Useful context methods: `ctx.node(name)`, `ctx.addr(label)`, `ctx.route_url(name)`,
   `ctx.command(node, label, what, body, base=...)`, `ctx.ui_event(...)`, `ctx.fault(kind, ...)`,
   `ctx.clear_radio_faults()`, `ctx.proxy_fault(route, fault)`, `ctx.rssi(hub, addr, dbm)`,
   `ctx.heater_config(addr, time_scale=..., target=...)`, `ctx.sleep`, `ctx.wait_until`,
   `ctx.assert_that`, `ctx.tailscale(node, up)`.
4. Assertions never raise: `ctx.assert_that(cond, detail, node=..., heater=..., evidence=...)`
   records an issue, the run keeps going and the report shows everything that went wrong.
   Prefer `wait_until(..., what="...")` over bare sleeps so a failure names what it waited for.

## Debugging a failing invariant

1. Read the console summary, then open the run's `report.html` and start from **Invariant
   violations**. Each card links to the exact timeline row.
2. In the timeline, filter by the node or the heater from the card. Expand the enclosing span tree:
   the rows around the failure show the poll cycle, the GATT op and the HTTP request that led there.
3. Cross-check the truth outside the app:
   * radio: `curl localhost:9101/state` (who is connected, mode/target/room per heater, faults,
     violations) and `curl 'localhost:9101/ops?since=<ms>'` (every GATT op with result and ms);
   * proxy: `curl localhost:9102/events` and `curl localhost:9102/routes` (faults, byte counts);
   * app: `python - <<'PY'` … or simply re-run with `--keep` and use the printed node URL:
     `curl -H 'Authorization: Bearer harness-token' http://127.0.0.1:9410/api/status` and
     `.../api/hub` for per-heater health counters.
4. Reproduce small: the scenario file is plain Python. Copy it to a scratch script, keep one
   `ctx.fault(...)` line and delete the rest — or drive `harness.radio.Radio` + `FakeNode` directly
   from an asyncio snippet (see `harness/tests/test_nodes.py` for the pattern).
5. When a check fires only under deliberate faults, look for the grace handling in
   `harness/invariants.py`: `reading_age` skips heaters that had a fault injected within the age
   window, `history_integrity` skips stalled heaters, `reading_age` ignores contested heaters
   (that is what `two_hubs_ownership` exists for).

### Invariants

| invariant | meaning |
|---|---|
| `unknown_heater` | every configured label answers on status and history (no 404 / unknown heater) |
| `reading_age` | an owner's reading is at most `3 × pollSeconds + 10 s` old |
| `remote_reconnect` | a remote that lost its hub reconnects on its own within 15 s + one interval |
| `single_connection` | never two hubs on one heater (radio violations + op-log replay) |
| `command_terminal` / `command_stages` | stages advance through the pipeline, exactly one terminal state. A retried command legitimately records `connecting` again (the app retries on a fresh connection), and a forwarding hub records the owner's stages as `owner: <stage>`; the check follows the owner's stream and allows the restart at `connecting` |
| `history_integrity` | stored history strictly increasing, no duplicate ts, no gap beyond the bound |
| `token_enforced` | the hub API answers 401 without the right token |
| `no_crashes` | no FATAL EXCEPTION / ANR / StrictMode in logcat |
| `spans_balanced` | every trace span that began ended (in-flight spans at the snapshot excluded) |
| `bounded_growth` | thread counts and table sizes stay bounded over a long run |
| `hub_ports_rebound` | after a network flap the hub's HTTP server answers again |
| `heater_owned` | once settled, every reachable configured heater has an owner |
| `faults_cleared` | the scenario cleaned up its injected radio/proxy faults |

## Tests

```bash
harness/.venv/bin/python -m pytest sim harness/tests -q
```

`sim` covers the model (protocol semantics, thermal physics, GATT quirks — 12 tests). `harness/tests`
covers the radio protocol and control API, the proxy faults, the emulator/adb argument and parsing
layer, `FakeNode`/`FakeHub`, the report outputs, every invariant and the driver CLI. The suite runs
in about 15 s and needs no emulator.

## Assumptions and unverified pieces

* **Real-emulator runs work**: every scenario has been run against the debug APK in real emulators
  (see `harness/FINDINGS.md` for what the app got wrong and which harness assumptions had to change).
  The app is the source of truth for the wire format: readings carry unix **seconds**, `/api/history`
  and `/api/logs` are bare JSON lists, a command's id field is `commandId`, `pollSeconds` is clamped
  to 15 s, ownership is re-evaluated every 2 minutes, and a **remote-only phone serves no HTTP at
  all** (the app stops `TrackerService` in remote mode, and the hub server lives in that service), so
  everything about a remote node is read from its `dump`.
* `DebugReceiver` replies: the harness sends `--es seq <n>` and reads
  `/sdcard/Android/data/com.mohit.dimplex/files/debug-reply-<n>.json`. The app echoes `seq` back in
  the reply, so a fallback to the newest `debug-reply-*.json` is only accepted when that file answers
  the same or a newer sequence number (`emulators._answers`); a stale file can never be mistaken for
  the current reply.
* Tailscale-down detection uses a debug hook: `FakeNode` fakes the tun state through
  `POST /debug/tailscale`; the real app exposes no such hook, so on a real node the scenario records
  an `info` note ("detection unverified") instead of failing. The hub still reports tunnel state and
  outages on `GET /api/hub` (`tailscale.up/lastUpTs/lastDownTs/downCountLast24h`) from its own
  telemetry table.
* `ui_scope` under `--fake` cannot drive a UI; it exercises the same command path through `ui_event`
  and says so in the report. Real UI driving is best-effort and marked `warn` when a control cannot
  be found.
* The radio's physics is a first-order model (`Heater.tick`): cooling to ambient, heating toward the
  target capped by element power, `time_scale` for fast histories. It is a simulation, not a
  calibrated thermal model.
