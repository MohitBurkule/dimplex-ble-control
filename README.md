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
