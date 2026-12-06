# Dimplex test harness — contract

Goal: run the REAL Android app (debug APK) in several real Android emulators (KVM, headless) as hubs and remote phones,
talking to each other over real HTTP, with every Bluetooth heater simulated by a host-side "radio" server that speaks the real
Dimplex GATT characteristic bytes. Trace everything, inject faults, assert invariants, find bugs without a human.

Layout (all under repo root):
  android/app/src/main/java/com/mohit/dimplex/ble/radio/   seam interface + real Bluetooth implementation (main source set)
  android/app/src/main/java/com/mohit/dimplex/trace/       Trace API (main source set, no-op unless enabled)
  android/app/src/debug/...                                 harness-only code: TcpRadio, DebugReceiver, HarnessInit (never in release)
  sim/heater_model.py                                       Heater physics + GATT behaviour model, no BlueZ imports (shared by sim/heater_sim.py and harness)
  harness/                                                  Python 3.11+ asyncio driver, radio server, netproxy, scenarios, report

## 1. Radio protocol (host TCP :9100, newline-delimited JSON, one connection per hub node)
Client request: {"id":N,"op":...,...}; reply {"id":N,"ok":true,...} or {"id":N,"ok":false,"err":CODE,"detail":"..."}.
Unsolicited server events have "ev" instead of "id".
ops:
  hello        {hub:"<node name>"}                              -> {ok}
  scan_start   {addrs:[...]} / scan_stop                        -> events {"ev":"adv","addr","rssi","ts"} every ~1 s per heater that is
                                                                   advertising (NOT connected, in range for this hub per RSSI matrix)
  bond         {addr,pin}                                       -> ok | err bad_pin | out_of_range | busy
  connect      {addr}                                           -> {ok,mtu:23} | err busy (heater already connected to any hub) | gatt_133 | out_of_range | timeout
  request_mtu  {addr,mtu}                                       -> {ok,mtu:247} | err gatt_133  (before this, writes longer than mtu-3 bytes fail with gatt_133 and reads are truncated to mtu-1 bytes)
  read         {addr,uuid}                                      -> {ok,value:"hex"}   (uuid = full 128-bit lowercase string)
  write        {addr,uuid,value:"hex"}                          -> {ok} | err gatt_133 | disconnected (heater model may refuse e.g. empty schedule slots silently — model decides)
  rssi         {addr}                                           -> {ok,rssi}
  disconnect   {addr}                                           -> {ok}
Server events: {"ev":"disconnected","addr","reason"} (link drop injected by fault or out of range).
A heater has at most ONE connection from any hub at a time; second connect gets err "busy" (the real device just fails to connect).
Characteristic semantics, quirks (one connection, MTU 23 default, long-read truncation, empty schedule slot rejection, mode presets, off schedule,
element/power loading, clock, etc.) are exactly those in sim/heater_sim.py's Heater class — move that class to sim/heater_model.py unchanged in behaviour
(keep sim tests passing) and use it for the radio. Heaters also simulate room temperature physics (first order toward ambient 13 °C with the
heater's power; configurable time_scale) so histories look real.

## 2. Radio control API (host HTTP :9101, JSON)
  GET  /state                      heaters (addr,label,model,pin,mode,target,room,connected_hub), hubs, rssi matrix, active faults
  POST /rssi      {hub,addr,dbm|null}      null = out of range for that hub
  POST /heater/<addr> {room?,target?,mode?,ambient?,time_scale?}
  POST /fault     {kind,addr?,hub?,count?,ms?,prob?}   kinds: drop_after_write(prob) | disconnect_now | fail_connect(count,code) | hang_connect(ms) | latency(ms) | busy(count) | no_adv
  DELETE /fault/<id> | DELETE /faults
  GET  /ops?since=<ts>             log of every op: {ts,hub,addr,op,uuid,value,result,ms}
  POST /heaters   [{addr,label,model,pin}]   replace the fleet
Invariants the radio itself checks and exposes in /state.violations: two hubs connected to one heater at once (must never be possible), bond with wrong pin accepted, etc.

## 3. Network proxy (harness/netproxy.py, host HTTP control :9102)
TCP proxy manager so hubs/remotes reach each other through host ports (emulator sees host as 10.0.2.2), to simulate Tailscale paths.
  POST /route {name,listen_port,target_host,target_port}
  POST /route/<name>/fault {kind: down | reset | latency(ms) | bandwidth(kbps) | blackhole | flap(up_ms,down_ms) | cut_after_bytes(n)} ; DELETE to clear
  GET /events  connection open/close/bytes/fault log.
"down" = connection refused immediately; "blackhole" = accept then never answer (timeouts); this reproduces Tailscale dropping.

## 4. App seam (android main source set)
```kotlin
package com.mohit.dimplex.ble.radio
interface HeaterLink { suspend fun read(uuid: UUID): ByteArray; suspend fun write(uuid: UUID, value: ByteArray); suspend fun rssi(): Int; fun close(); val disconnected: Boolean }
interface HeaterRadio {
    suspend fun ensureBonded(address: String, label: String, pin: String): Boolean
    suspend fun open(address: String): HeaterLink          // throws GattException like today
    fun isEnabled(): Boolean
    fun scan(addresses: Set<String>, onAdv: (address: String, rssi: Int) -> Unit): AutoCloseable   // used by RssiScanner
}
object RadioProvider { @Volatile var radio: HeaterRadio = BluetoothRadio(app) }
```
BluetoothRadio wraps the CURRENT GattSession/Pairing/RssiScanner code with unchanged behaviour. HeaterController, RssiScanner users, MainActivity's
Bluetooth prompt, Discover screen use the seam instead of BluetoothAdapter directly where they talk to heaters. Production behaviour must not change.
Debug source set provides TcpRadio (speaks section 1 to host:port, default 10.0.2.2:9100, hub name = node name) and HarnessInit, applied from
Application.onCreate through reflection guarded by BuildConfig.DEBUG so release builds never contain it.

## 5. Debug control (debug source set only): exported BroadcastReceiver `com.mohit.dimplex.debug.DebugReceiver`
Invoked with `adb shell am broadcast -n com.mohit.dimplex/.debug.DebugReceiver -a com.mohit.dimplex.DEBUG --es cmd <cmd> --es json '<json>'`; replies by writing
`files/debug-reply-<seq>.json` in the app's external files dir (/sdcard/Android/data/com.mohit.dimplex/files/) and also printing the JSON to logcat tag DIMDBG.
cmds:
  configure  {nodeName, hubEnabled, hubName, hubId?, hubPort, hubToken, peers:[url], pollSeconds, scanEnabled,
              remote:{enabled,url,token}, radio:{host,port}, heaters:[{label,address,pin}], traceEnabled}
  start | stop            start/stop TrackerService / remote source as the UI would (MainActivity onStart equivalent)
  dump                    full state: settings (token redacted), HeaterController.status, latest readings per heater, HubRuntime owners/peer cache/poll counters/
                          Tailscale state, CommandTracker contents, RemoteRepository connection/heaters/commands/hubs/cache stats, BleLock holder + waiters,
                          job liveness of poll/ownership/watchdog loops, DB row counts, process uptime, thread count
  reset                   stop everything, wipe databases/prefs/remote cache, restart clean
  ui_event {name}         trigger an in-app action without UI (e.g. {name:"set_temp",heater:"Living room",temp:21}) using the same code path as the screens
Also expose `GET /debug/health` on the hub HTTP server in debug builds only.

## 6. Trace format
Kotlin `object Trace` (main source set): enabled only when BuildConfig.DEBUG && settings flag; otherwise every call is a cheap no-op (inline check).
Lines are JSON written with Log.i("DIMTRACE", json): {"t":<epoch ms>,"n":<monotonic ns>,"node":"<nodeName>","th":"<thread name>","k":"b|e|ev|st","name":"...","id":<span id>,"p":<parent span id|null>,"kv":{...}}
 k=b/e span begin/end (end has "ms" and optional "err"), ev point event, st state snapshot of a StateFlow/variable (name + new value, only on change).
API: Trace.span("name", "k" to v){ ... } (inline suspend-friendly, propagates parent through the coroutine context element), Trace.event(name, kv...), Trace.state(name, value).
Instrument at least: every HTTP request in/out (HubServer, PeerClient, RemoteRepository: method, path, status, ms, remote ip, bytes), BleLock acquire/wait/release with holder,
HeaterController withHeater stages and each GATT read/write (uuid, hex, ms, result), TrackerService poll cycle + per-heater poll + watchdog + backoff decisions, HubRuntime
ownership evaluation (inputs and outputs), mergedStatus, peerHubs, forwardCommand, checkTailscale, CommandTracker transitions, RemoteRepository poll/refresh/backfill/
connection state/NetworkCallback events, RemoteCache reads/writes (row counts), Settings changes, Pairing attempts, every coroutine launch of long-lived loops (start/end/exception),
uncaught exceptions (set a default handler that traces then rethrows), StateFlow state of heaters/connection/commands in RemoteRepository and HeaterController.status.

## 7. Driver (harness/, Python asyncio)
  harness/run.py                 CLI: `python harness/run.py <scenario|all> [--nodes N] [--keep] [--seed S]`; brings up radio, netproxy, emulators, installs APK,
                                 configures nodes, runs scenario, collects traces, asserts invariants, writes harness/out/<run>/{timeline.jsonl,report.html,summary.json}
  harness/emulators.py           start/stop N headless emulators from one AVD (`-read-only -no-window -no-audio -no-snapshot -gpu swiftshader_indirect -memory 1536 -port 55xx`), wait boot,
                                 install APK, adb helpers, logcat DIMTRACE/DIMDBG/AndroidRuntime collectors, crash/ANR detection, port forwards
  harness/radio.py, harness/netproxy.py, harness/model.py (thin wrappers over sim/heater_model.py)
  harness/nodes.py               Node abstraction: configure/start/stop/dump/reset, hub HTTP client through proxy, "remote" UI-less actions via ui_event
  harness/invariants.py          reusable checks (see below), evaluated continuously and at the end
  harness/report.py              merges app traces + radio ops + proxy events + driver actions into ONE time-ordered timeline; HTML viewer: swimlanes per node/radio/proxy,
                                 span nesting, filter/search, state timelines (heater readings, connection, ownership), invariant violations highlighted with links to the evidence.
  harness/scenarios/*.py         one module per scenario; each declares nodes, topology, faults, expected invariants.
Env: JAVA_HOME=$HOME/toolchain/jdk-17.0.21.1+2, ANDROID_HOME=$HOME/toolchain/sdk, ANDROID_AVD_HOME=$HOME/toolchain/avd, JAVA_TOOL_OPTIONS=-Djava.net.preferIPv4Stack=true,
AVD name `node0` exists; emulator binary in $ANDROID_HOME/emulator; adb in $ANDROID_HOME/platform-tools. Host is 10.0.2.2 inside emulators.
Never use `pkill -f <pattern>` (kills own shell); track PIDs.

## 8. Scenarios (each with assertions)
 basic_local          1 hub, 4 heaters (incl. two-word labels "Living room", "Store room"): readings land in DB, /api/status, /api/history, every endpoint works for every label (regression: '+' vs space).
 remote_control       remote->hub: temp/mode/off/refresh; command stages arrive in order received→queued→connecting→writing→verifying→done; final heater state in the radio matches.
 mid_command_drop     radio drops the link right after the mode write (prob 1 for first attempt): command ends up Done via retry, never shows failed; trace shows attempt 1 failed, attempt 2 succeeded.
 two_hubs_ownership   2 hubs + RSSI matrix: exactly one owner per heater, zero radio "two connections" violations, command to non-owner hub is forwarded, ownership flips when RSSI flips, partition then heal.
 tailscale_flap       netproxy flaps/blackholes hub: remote shows unreachable banner state, auto-recovers ≤15 s after path returns without user action, hub keeps polling; hub Tailscale-down detection (debug hook to fake tun interface state) notifies/logs.
 history_backfill     hub runs with time_scale; remote joins late/offline→online: remote cache ends complete, deduped across 2 hubs; gaps filled; chart data covers the range.
 poll_stall           radio hang_connect on one heater: poll timeout + watchdog recover, other heaters still refreshed, no heater unrefreshed > 3×interval+slack, cycle log lines present.
 ui_scope             drives the real UI with uiautomator/adb input on remote app (open Detail, press controls, rotate, background/foreground during a command): no "failed" toasts from cancellation, progress survives.
 chaos_soak           N minutes, seeded random faults over everything; invariants checked throughout.
Invariants: no unknown-heater/404 for configured labels; reading age ≤ 3×pollSeconds+10 s whenever heater reachable and hub alive; remote reconnect time bound; ≤1 connection per heater;
command stages monotonic and terminal; history ts strictly increasing, no dups, no gaps >2×interval while hub up; token enforced; no FATAL EXCEPTION / ANR / StrictMode in logcat; every
trace span that begins ends (or its coroutine is cancelled with trace); no unbounded growth (threads, memory) in dump over time; hub ports re-bound after network flap.

## Clarifications (Android implementation)

Notes from the Android side. Nothing above changes meaning; these only pin down points the contract
left open.

1. `RadioProvider` cannot build `BluetoothRadio(app)` in its own initialiser (no `Application` exists
   yet when the object is first touched), so it exposes `install(ctx)` — called from
   `DimplexApp.onCreate` — plus a settable `radio` property. `HarnessInit` sets `radio = TcpRadio`
   right after, so a debug build always ends up with the harness radio.
2. `HeaterController` wraps `HeaterLink` in a tracing decorator, so every `read`/`write`/`rssi` gets
   a `ble.op` line with uuid, hex payload, ms and error without touching the heater logic.
3. `BleLock` keeps the public `mutex` and adds `withLock(name) { … }` (holder, waiters, held ms) used
   by `HeaterController`. `BleLock.snapshot()` is what `dump` reports.
4. The Discover screen still uses a raw unfiltered `BluetoothLeScanner` scan: it looks for *unknown*
   heaters advertising "Dimplex", which the seam's filtered `scan(addresses, onAdv)` cannot express.
   It now gets enable-state and bonding from the seam (`RadioProvider.radio.ensureBonded`), so its
   heater interaction goes through `HeaterRadio`. Because the seam signature has no `attempts`
   parameter, the per-candidate retry count is `Pairing`'s default (4) instead of the previous 2; the
   user-visible behaviour (try candidates loudest-first, stop at the first success) is unchanged.
5. `HeaterController` keeps its own messages (`"pairing failed"` when bonding does not finish inside
   `PAIR_TIMEOUT_MS`, `"bluetooth off"`); `TcpRadio` raises the messages listed in section 4/5
   (`"gatt status 133"`, `"disconnected"`, `"connect timeout"`, `"bond failed"`) as `GattException`
   from `ensureBonded`/`open`/`read`/`write`.
6. Driving the app without its UI needs two device-side grants: the BLE runtime permissions and an
   exemption so `TrackerService` may start from a broadcast receiver on Android 14
   (`cmd deviceidle whitelist +com.mohit.dimplex`). See `harness/APP_SMOKE.md`.
7. `dump` and `GET /debug/health` read state through small read-only accessors added to main code
   (`BleLock.snapshot`, `HubRuntime.debugSnapshot`, `TrackerService.debugJobs`,
   `LocalHeaterSource.debugJobs`, `RemoteRepository.debugJobs/cacheStats`, DAO `count()` queries).
   `Settings.clearAll/setHubId`, `HeaterStore.replaceAll/clear` and `RemoteRepository.clearCache`
   exist only for `configure`/`reset`. No production behaviour changed; the Room schema and version
   are untouched.
8. Chosen trace names: `http.in`, `http.out`, `ble.lock`, `ble.op`, `ble.session`, `ble.connect`,
   `poll.heater`, `poll.cycle`, `poll.skip`, `poll.backoff`, `watchdog`, `owner.eval`, `cmd.stage`,
   `remote.poll`, `remote.state` (as `remote.connection`/`remote.heaters`/`remote.commands` state
   lines), `remote.backfill`, `remote.history`, `net.callback`, `cache.read`, `cache.write`,
   `setting`, `pairing*`, `radio*` (harness radio socket/ops), `loop.*` for long-lived coroutines.
