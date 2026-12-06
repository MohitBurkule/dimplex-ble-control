# App smoke test (Android side)

What this proves, without the Python driver and without a real heater:

1. the debug APK installs and the harness radio (`TcpRadio`) is installed from `Application.onCreate`
   by reflection (debug only),
2. `DebugReceiver` answers `configure`, `start`, `dump`, `stop`, `reset`, `ui_event` by writing
   `files/debug-reply-<seq>.json` and logging the same JSON to logcat tag `DIMDBG`,
3. one real poll cycle of one fake heater runs over the TcpRadio seam end to end (connect, MTU,
   reads/writes, DB row, `/api/status`, `/debug/health`),
4. `DIMTRACE` lines are emitted with the section 6 format,
5. release build contains none of the debug classes.

Last run: emulator-5554 (AVD `node0`, Android 14 x86_64), `python3 /tmp/fake_radio.py 19100`.

## 0. Build and install

```bash
export JAVA_HOME=$HOME/toolchain/jdk-17.0.21.1+2
export ANDROID_HOME=$HOME/toolchain/sdk
export ANDROID_AVD_HOME=$HOME/toolchain/avd
export JAVA_TOOL_OPTIONS=-Djava.net.preferIPv4Stack=true
export PATH=$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH
cd android && echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew :app:assembleDebug :app:assembleRelease
adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk
```

Result: `BUILD SUCCESSFUL`. Release APK (unsigned) has no `com/mohit/dimplex/debug` class and no
`DebugReceiver` in its manifest:

```bash
APK=android/app/build/outputs/apk/release/app-release-unsigned.apk
unzip -p $APK classes.dex | strings | grep -c "dimplex/debug"        # -> 0
$ANDROID_HOME/build-tools/35.0.0/aapt2 dump xmltree --file AndroidManifest.xml $APK | grep -c DebugReceiver   # -> 0
```

## 1. Device preparation (needed because the app is driven without its UI)

The foreground service and the BLE permissions are normally granted by the UI. From adb:

```bash
for p in BLUETOOTH_SCAN BLUETOOTH_CONNECT ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION POST_NOTIFICATIONS; do
  adb -s emulator-5554 shell pm grant com.mohit.dimplex android.permission.$p
done
# Android 14 refuses a foreground-service start from a broadcast unless the app is exempt:
adb -s emulator-5554 shell cmd deviceidle whitelist +com.mohit.dimplex
adb -s emulator-5554 shell am set-standby-bucket com.mohit.dimplex active
```

Without the two whitelist lines `start` answers
`{"ok":false,"error":"startForegroundService() not allowed due to mAllowStartForeground false ..."}`.
Without the permissions it answers with a `SecurityException` about
`FOREGROUND_SERVICE_CONNECTED_DEVICE`.

## 2. Fake radio (host, throwaway)

`/tmp/fake_radio.py` (not in the repo) implements `hello/scan_start/scan_stop/bond/connect/
request_mtu/read/write/rssi/disconnect` for one heater `AA:BB:CC:DD:EE:01`, pin `123456`. It is
started on port 19100 because the driver's own radio server already holds 9100:

```bash
cd /tmp && python3 /tmp/fake_radio.py 19100 &
```

## 3. Configure, start, dump

Note the quoting: the JSON must be inside single quotes *inside* the double-quoted shell command,
otherwise the device shell strips the double quotes and `am` mangles the extras.

```bash
JSON='{"seq":50,"nodeName":"node0","hubEnabled":true,"hubPort":8080,"pollSeconds":20,"scanEnabled":true,"traceEnabled":true,"radio":{"host":"10.0.2.2","port":19100},"heaters":[{"label":"Living room","address":"AA:BB:CC:DD:EE:01","pin":"123456"}]}'
adb -s emulator-5554 shell "am broadcast -n com.mohit.dimplex/.debug.DebugReceiver -a com.mohit.dimplex.DEBUG --es cmd configure --es json '$JSON'"
adb -s emulator-5554 shell "am broadcast -n com.mohit.dimplex/.debug.DebugReceiver -a com.mohit.dimplex.DEBUG --es cmd start --es json '{\"seq\":51}'"
sleep 25
adb -s emulator-5554 shell "am broadcast -n com.mohit.dimplex/.debug.DebugReceiver -a com.mohit.dimplex.DEBUG --es cmd dump --es json '{\"seq\":52}'"
adb -s emulator-5554 shell "cat /sdcard/Android/data/com.mohit.dimplex/files/debug-reply-52.json"
```

Observed (trimmed):

```
configure -> {"ok":true,"settings":{"pollSeconds":20,"hubEnabled":true,"hubPort":8080,"hubName":"node0",
              "hubId":"b9ab51d6-…","hubToken":"","peerHubs":"","remoteEnabled":false,"traceEnabled":true,
              "heaterCount":1},"heaters":1,"radio":{"kind":"tcp","host":"10.0.2.2","port":19100},"seq":50}
start     -> {"ok":true,"state":"started",...}
dump      -> db {"readings":2,"rssi":17,"events":40,"telemetry":4}
             latest {"Living room":{"room":19.4,"target":23,"mode":2,"heating":true,"watts":1080,
                     "error":0,"ageSec":4,"rssi":-55}}
             status {"Living room":{"busy":false,"lastError":null,"failures":0,"model":"PLX050E",...}}
             hub.poll {"intervalSec":20,"lastCycleOk":1,"lastCycleFailed":0,"stalls":0}
             jobs {"service":true,"trackerService":{"poll":true,"watchdog":true,"tailscale":true,
                    "hubServer":true,"scanner":true,"remoteMode":false},"radio":"tcp"}
             bleLock {"holder":null,"waiters":0,"heldMs":null}
```

Fake radio side (the host printed this, i.e. the real GATT bytes crossed the seam):

```
hello from hub node0
connect AA:BB:CC:DD:EE:01
write 00000008 010000          # room temperature request
write 00000002 010000          # element 1 request
write 00000002 020000          # element 2 request
disconnect
```

`ui_event` runs the same code path as the UI (`app.source.setTemp`, i.e. `HeaterController.setTemp`):

```bash
adb -s emulator-5554 shell "am broadcast -n com.mohit.dimplex/.debug.DebugReceiver -a com.mohit.dimplex.DEBUG --es cmd ui_event --es json '{\"seq\":30,\"name\":\"set_temp\",\"heater\":\"Living room\",\"temp\":23}'"
```

Observed: `{"ok":true,"name":"set_temp","heater":"Living room",...}` and on the radio
`write 00001023 1700` (`0x17` = 23 °C), then `latest.target = 23` in the next dump and
`target:23` in `GET /api/status`.

## 4. Debug-only hub endpoint

```bash
adb -s emulator-5554 forward tcp:18080 tcp:8080
curl -s http://127.0.0.1:18080/debug/health
curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1:18080/debug/nope     # 404
```

Observed:

```json
{"ok":true,"node":"node0","hubId":"b9ab51d6-…","hubEnabled":true,"remoteEnabled":false,"pollSeconds":20,
 "uptimeSec":37,"threads":24,"serviceRunning":true,"traceEnabled":true,
 "bleLock":{"holder":null,"waiters":0,"heldMs":null},
 "heaters":[{"label":"Living room","busy":false,"lastError":null,"failures":0,"ageSec":12,"room":19.4,
             "target":21,"mode":2,"owner":"node0"}],
 "db":{"readings":2,"rssi":11,"events":36,"telemetry":4}}
```

`/api/status` served by the same server returned the same heater with `"target":23` after the
`ui_event` command, so the seam, the controller, the database and the hub API all agree.

## 5. Traces

```bash
adb -s emulator-5554 logcat -s DIMTRACE:I
```

One poll cycle observed (abridged, one line per event):

```
{"t":…,"n":…,"node":"node0","th":"main","k":"b","name":"poll.heater","id":33,"p":25,"kv":{"heater":"Living room"}}
{"t":…,"n":…,"node":"node0","th":"main","k":"b","name":"ble.session","id":34,"p":33,"kv":{"heater":"Living room","addr":"AA:BB:CC:DD:EE:01"}}
{"t":…,"n":…,"node":"node0","th":"main","k":"ev","name":"ble.op","id":0,"p":null,"kv":{"heater":"Living room","op":"read","uuid":"00000008-0000-1000-8000-00805f9b34fb","hex":"013c","ms":4.018}}
{"t":…,"n":…,"node":"node0","th":"main","k":"ev","name":"cmd.stage","id":0,"p":null,"kv":{"heater":"Living room","stage":"queued"}}
{"t":…,"n":…,"node":"node0","th":"main","k":"ev","name":"ble.lock","id":0,"p":null,"kv":{"op":"release","name":"Living room","ms":126.605}}
{"t":…,"n":…,"node":"node0","th":"main","k":"e","name":"ble.session","id":34,"p":33,"kv":{"ms":108.476}}
{"t":…,"n":…,"node":"node0","th":"main","k":"e","name":"poll.heater","id":33,"p":25,"kv":{"ms":110.774}}
{"t":…,"n":…,"node":"node0","th":"main","k":"ev","name":"poll.cycle","id":0,"p":null,"kv":{"polled":1,"ok":1,"failed":0,"skippedBackoff":0,"skippedOwner":0,"ms":112}}
{"t":…,"n":…,"node":"node0","th":"DefaultDispatcher-worker-2","k":"ev","name":"ble.adv","id":0,"p":null,"kv":{"addr":"AA:BB:CC:DD:EE:01","rssi":-55}}
{"t":…,"n":…,"node":"node0","th":"DefaultDispatcher-worker-9","k":"ev","name":"owner.eval","id":0,"p":null,"kv":{"heaters":1,"peersReachable":0,"stale":false,"owners":"living room=node0","changed":true,"ms":1.599}}
{"t":…,"n":…,"node":"node0","th":"DefaultDispatcher-worker-9","k":"st","name":"hub.owners","id":0,"p":null,"kv":{"v":"living room=node0"}}
```

## 6. stop / reset

```
stop  -> {"ok":true,"state":"stopped"}            (hub server stops; /debug/health unreachable)
reset -> {"ok":true,"db":{"readings":0,"rssi":0,"events":0,"telemetry":0},"heaters":0}
dump  -> db all 0, heaters 0, hubEnabled false, traceEnabled false, service false
```

After `reset` a fresh `configure` + `start` polls again (`lastCycleOk = 1`), so a scenario can
rebuild a node from scratch.

## Not verified here

- Real Bluetooth path (`BluetoothRadio`): this emulator has no heater, so only the TcpRadio side of
  the seam was exercised. The Bluetooth implementation is the pre-existing GattSession/Pairing/scanner
  code moved behind the interface.
- Remote mode (`RemoteRepository` against a real peer hub), hub-to-hub forwarding, and multi-hub
  ownership flips: covered by the Python driver's scenarios, not by this smoke test.
- Android 12/13 behaviour of the FGS/notification path (only API 34 was run).

## Note for the driver

The harness radio endpoint is process state, not a preference: after the app process starts (or is
force-stopped and restarted) `TcpRadio` listens to the default `10.0.2.2:9100` until a `configure`
command sets `radio.host`/`radio.port`. So always send `configure` *after* the process is up (it is
cheap and idempotent), then `start`. A `reset` keeps the endpoint, a process restart does not.
