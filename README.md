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

Heaters accept one BLE connection at a time, so close this app on the other phones at home (or turn their
tracking service off): the hub must be the only client. Commands from the page and the hub's polling share
one queue, so they never collide with each other.

**Telemetry.** `GET /api/hub` reports the hub's battery (level, charging, plug type, temperature), Wi-Fi
(SSID, dBm, link speed; SSID shows `<unknown>` without location permission), Tailscale state and address,
uptime, app version, free memory and per-heater link health. The page shows this as a *Hubs* card for every
hub; Settings shows it for this phone. Every 5 minutes a snapshot is stored (battery, Wi-Fi dBm, Tailscale up,
free RAM) and served by `GET /api/telemetry?hours=24`.

**Logs.** Every BLE connect, disconnect, failed read/write and per-poll summary, every HTTP request
(method, path, status, remote IP, ms), every command, hub start/stop, settings change, peer result and owner
change is written to a local event log, kept 30 days. `GET /api/logs?since=<unix>&level=&category=&limit=500`
returns it; the page shows the last 100 with a category filter. The CSV export includes events and telemetry.

**Several hubs.** Heaters accept one connection, so exactly one hub may talk to each heater:

1. Use the same **Hub token** on every hub. On each hub list the others under **Peer hubs**
   (`http://<tailscale-name-or-100.x.y.z>:8080`, one per line). Each hub can be opened in a browser and
   shows the status of all hubs.
2. Ownership, re-evaluated every 2 minutes on every hub with the same result: a manual **owner override**
   per heater (hub name or id) wins; otherwise the hub with the strongest RSSI seen in the last 30 minutes
   owns it (ties: lowest hub id). A peer not heard from for over 3 minutes is ignored, so a partitioned hub
   keeps only the heaters it sees. A heater nobody sees goes to the lowest reachable hub id. Failed connections
   back off exponentially.
3. A hub only polls heaters it owns. `GET /api/status` on any hub merges all heaters: the others show their
   owner's data (cached 30 s) and are marked `stale` if the owner is unreachable. Commands sent to a non-owned
   heater are relayed to the owner, never run locally.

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
