# dimplex-ble-control

Local Bluetooth control for Dimplex PLX panel heaters (Glen Dimplex BLE protocol): a Linux CLI and an Android app.
Unofficial; not affiliated with Dimplex. Protocol credit: [dimplex-qrad-smart-bridge](https://github.com/philcluff/dimplex-qrad-smart-bridge) and [Sunhouse project](https://github.com/JYewman/Sunhouse-Dimplex-Storage-Heater-ESPHome-Home-Assistant).

## Config
Copy `heaters.example.json` to `heaters.json` (gitignored) with each heater's label, Bluetooth address and the 6-digit PIN shown on its display. Pairing then happens automatically.

## CLI (Linux, BlueZ)
```
uv run --with dbus-fast cli/dimplex.py status            # all heaters
uv run --with dbus-fast cli/dimplex.py set Kitchen 21
uv run --with dbus-fast cli/dimplex.py off Bedroom       # true off: timer with only 1-min 7 °C slots at 03:00 (replaces timer schedule)
uv run --with dbus-fast cli/dimplex.py clock --sync
uv run --with dbus-fast cli/dimplex.py watch --interval 300   # log history + RSSI
uv run --with dbus-fast cli/dimplex.py history Kitchen --hours 48
uv run --with dbus-fast cli/dimplex.py near             # strongest heater signal = which room you're in
```
Heaters accept one connection at a time; the CLI disconnects after each command (`--keep` to stay).

## Android
`android/` — built by GitHub Actions; download the APK from the workflow artifacts or Releases. See `docs/tasker.md` and `docs/roadmap.md`.

### Phone as hub
A spare Android phone left plugged in at home can be the heater hub: it owns the BLE links and serves the
same web page and JSON API as `cli/hub.py` on port 8080, so your everyday phone only needs a browser.

1. Install [Tailscale](https://tailscale.com/) and this app on the spare phone, sign both into the same tailnet.
2. Open the app, import your `heaters.json` (Heat heaters screen) and check that polling works.
3. Settings → **Hub mode** on; set the port (default 8080) and optionally a **Hub token** (then the page is
   `http://<tailscale-name>:8080/?token=<token>`). The screen lists the URLs it is reachable at.
4. Tap **Disable battery optimisation for this app** and accept, so Android does not freeze the service with the screen off.
5. Keep the phone plugged in and centrally placed (it needs Bluetooth range to every heater).
6. From your phone's browser open `http://<tailscale-name>:8080`.

Heaters accept one BLE connection at a time, so only the owning hub may poll a given heater. Commands from
the page and the hub's polling share one queue, so they never collide with each other.

#### Hub telemetry
`GET /api/hub` describes the phone running the hub: `hubId` (stable random UUID, generated once), `hubName`
(editable, defaults to the device model), `appVersion`, `uptimeSec`, `battery {percent, charging, plugged,
tempC, health}`, `wifi {connected, ssid, rssiDbm, linkMbps, frequencyMHz, ip}`, `network {tailscaleUp,
tailscaleIp, allIps}` (`tailscaleUp` = a `tun*` interface holds a 100.64.0.0/10 address), `bluetooth
{enabled}`, per-heater link health (`ownedByThisHub`, `lastOkTs`, `lastErrorTs`, `lastError`,
`consecutiveFailures`, `okCount`, `failCount`, plus the strongest recent `rssi`), `tailscale {up,
lastUpTs, lastDownTs, downCountLast24h}`, `memory` and `serverTime`.
Without the location permission Android hides the SSID; the field is then null.

The web page shows a **Hub status** card at the top (battery, Wi-Fi SSID and dBm, Tailscale up/down,
uptime, version, per-heater link health), `/api/hubs` lists every hub side by side, and the app shows the
same numbers under Settings → Hub status while hub mode is on.

#### If the hub drops off Tailscale
The hub can only be reached over Tailscale, and Android is allowed to kill the VPN. The hub logs every
transition (category `HUB`, "Tailscale tunnel down"), writes it to the `telemetry` table immediately and
raises a high-priority notification with a shortcut to the Tailscale app; `GET /api/hub` reports
`tailscale {up, lastUpTs, lastDownTs, downCountLast24h}` and the Hubs card shows the outages. A checklist
to keep the tunnel up:

1. Tailscale → Settings → **Always-on VPN** for the tailnet (and allow it on untrusted networks).
2. Disable battery optimisation for **Tailscale** and for **Dimplex** (Dimplex has a button for itself in
   Settings).
3. Keep Wi-Fi on during sleep (Developer options / Wi-Fi → "Keep Wi-Fi on during sleep: always").
4. Disable **key expiry** for the hub device in the Tailscale admin console, so the tunnel does not drop
   out after the key lifetime.

The hub also re-binds its `ServerSocket` whenever the network interfaces change and restarts its accept
loop if it died, so the fix is usually "bring Tailscale back, wait a second".

#### Logs and telemetry
Every BLE connect/read/write failure, a success summary per poll, every HTTP request (method, path, status,
remote IP, ms), every command (who/what/result), hub start/stop, settings changes, peer sync results and a
5-minute telemetry snapshot are stored in the app database:

- `events(ts, hubId, level, category, heater, message)` with category `BLE`, `HTTP`, `COMMAND`, `HUB`,
  `TELEMETRY` or `PEER` — `GET /api/logs?since=<unix>&level=&category=&limit=500`,
- `telemetry(ts, hubId, batteryPct, charging, wifiRssi, linkMbps, tailscaleUp, freeMb)` —
  `GET /api/telemetry?hours=24`.

The page has a **Logs** section (last 100 events, filterable by category) and the app's CSV export includes
both tables. Events and telemetry older than 30 days are pruned daily.

#### Several hubs in one home
Two hubs polling the same heater collide (the heater stops advertising and refuses the second connection),
so every heater has exactly one owning hub. Run hub mode on any number of spare phones:

1. Pick one **shared token** and set it on every hub.
2. List the other hubs under Settings → **Peer hubs** (`http://100.x.y.z:8080`, comma or newline separated);
   give every hub the full list and the same token.
3. Ownership, re-evaluated every 2 minutes:
   - a per-heater **owner override** in settings (hub name or hub id) always wins;
   - otherwise each hub publishes its strongest advertisement RSSI per heater from the last 30 minutes in
     `GET /api/hub` and the strongest signal wins, ties broken by the lowest `hubId` string;
   - a hub that has not reached any peer for more than 3 minutes claims only heaters it can hear itself, and
     connection failures stay on exponential backoff, so two partitioned hubs do not hammer the same heater.

Ownership changes are logged. Non-owners do not connect: they serve the owner's data by proxying
`GET /api/status` (cached 30 s, 3 s timeout, `ownerHubId`/`ownerHubName`/`stale` fields) and forward
`POST /api/heater/...` commands to the owner with the shared token. `GET /api/hubs` returns this hub plus
every reachable peer.

`GET /api/history?heater=<label>&hours=<h>` answers for the whole home, not one database: it unions this
hub's rows with every reachable peer's rows, fetched in parallel with `&local=1` (a peer then answers from
its own database only and never fans out again, which is what stops two hubs from proxying each other
forever). Rows are merged, de-duplicated by `(ts, hubId)` and sorted by `ts`; more than 5000 points are
thinned evenly for the chart. A heater label that only a peer has configured still answers, and only a
label nobody knows returns 404 `unknown heater`. Answers are cached for 30 s per (heater, range), so
repainting the app's chart is cheap. An optional `hubId` filter limits the rows to one recording hub.
Commands (`POST /api/heater/<label>/{temp,mode,refresh}`) resolve the label the same way: case-insensitive,
trimmed, URL-decoded, and forwarded to whichever hub actually owns the heater — a label that comes from the
merged `/api/status` is never rejected just because this hub has no local config for it.

### Control from afar
When you are away from home the everyday phone has no Bluetooth reach to the heaters, so it can use the
hub instead of the radios:

1. Settings → **Remote hub**: enter the hub's Tailscale address (`100.x.y.z`, `name.tailnet.ts.net`, or a
   full `http://host:port`; the scheme defaults to `http` and the port to `8080`), the same **Hub token**
   if you set one, and turn **Remote hub mode** on.
2. Tap **Test connection**: it shows the hub's name, battery percentage and heater count, or the error.
3. The app now stops BLE scanning and local polling, polls `GET /api/status` every 10 s while it is on
   screen, and shows the same dashboard cards from the hub's data: room temperature, target, mode
   (including Off), heating/watts, owning hub and age. When the hub cannot be reached the last data stays
   on screen, marked stale, behind a **Hub unreachable since HH:MM — retrying** banner with a Retry button;
   retries back off 2 s, 4 s, 8 s and then every 15 s, and a network callback (default network plus the
   VPN transport) refreshes the moment Wi-Fi or Tailscale comes back, so a hub that reappears shows up in
   about a second and a **Reconnected to <hub>** banner confirms it for 3 s. Coming back to the foreground
   or turning remote mode on refreshes immediately. The Hubs card has its own **Refresh** button.
4. Detail keeps working: the chart loads `GET /api/history?heater=<label>&hours=<range>`, which the hub
   aggregates across all hubs, and reloads when the connection comes back. If the hub has fewer than two
   readings in the range the screen says "Only N reading(s) stored on the hub in this range" instead of
   drawing an empty chart. Temperature and mode changes
   (`POST /api/heater/<label>/{temp,mode}`, `refresh`) apply to the real heater and report their progress
   while they run (see below); its **Log (from …)** section shows the hub's events for that heater.
5. A **Hubs** card lists every hub from `GET /api/hubs` (battery, charging, Wi-Fi, Tailscale, version), and
   the info icon opens a **Hub logs** screen over `GET /api/logs`.

Commands run asynchronously: `POST /api/heater/<label>/{temp,mode,refresh}` answers 202 at once with the
command id and the stage `received`, and the Bluetooth work then reports its progress through
`GET /api/commands/<id>` (`queued` → `connecting` → `writing` → `verifying` → `done`, or `failed` with the
error; a command forwarded to the heater's owner hub additionally mirrors the owner's stages prefixed with
`owner: `). The web page and the app poll it every 700 ms and show the current step, elapsed seconds and a
Retry button on failure, and `GET /api/commands?heater=<label>` lists the recent ones; `?wait=1` keeps the
old blocking reply and every stage is also written to the event log (category `COMMAND`), which
`GET /api/logs?heater=<label>` returns for the Detail screen's "Log (from …)" section.

Remote mode and hub mode are mutually exclusive on one phone: enabling one turns the other off. Turning
remote mode off restores local BLE polling and the local database exactly as before.

## Heater simulator (test without hardware)
`sim/heater_sim.py` turns a Linux laptop into a fake heater over BLE, speaking the same protocol
(modes, Eco/Manual by setpoint, timer schedule + "off" schedule, element demand, room temperature
model, drifting clock) and reproducing real-hardware quirks: long writes/reads beyond the MTU fail
(status 133 on Android until MTU is negotiated), one connection at a time, passkey pairing required,
no standby mode, empty schedule slots rejected. `--no-quirks` for an ideal heater.
```
uv run --with dbus-fast sim/heater_sim.py --name SIM001 --room 16 --speed 20
```
The pairing PIN is printed in the terminal. Run it on a different machine from the one running the CLI.

One Bluetooth adapter = one BLE identity, so one simulated heater per adapter. To simulate several
heaters for the phone app on one laptop, plug in cheap USB BLE dongles and run one process each:
`--adapter hci1 --name SIM002`, `--adapter hci2 --name SIM003`, …

### No heaters at all: CLI simulation
`--sim` (or `DIMPLEX_SIM=1`) simulates every heater in your config inside the CLI, no Bluetooth
needed; state persists between runs in `~/.local/share/dimplex/sim_state.pkl` and the rooms keep
warming/cooling in real time:
```
uv run --with dbus-fast cli/dimplex.py --config heaters.example.json --sim status
DIMPLEX_SIM=1 uv run --with dbus-fast cli/dimplex.py off Kitchen
```
Model tests: `cd sim && uv run --with dbus-fast --with pytest python -m pytest -q`.
