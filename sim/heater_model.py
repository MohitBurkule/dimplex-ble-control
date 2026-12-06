#!/usr/bin/env python3
"""Dimplex heater model: pure Python, no Bluetooth, no dbus.

Two layers live here:

`Heater`          the protocol/state machine (mode, setpoint, schedule, element state, room
                  temperature) exactly as the real PLX units behave. Used by sim/heater_sim.py,
                  which adds the BlueZ GATT peripheral around it.
`GattPeripheral`  the GATT layer of one heater: MTU negotiation, long-read/long-write refusal,
                  one connection at a time, advertising state. It speaks the characteristic ids and
                  byte strings and is what harness/radio.py serves over TCP.

Behaviour notes for the protocol (all confirmed on real PLX200E/PLX125E units, see README protocol
notes):
- 0x1001 mode [mode, sub, ...]: 1 Timer, 2 Manual, 3 Eco, 4 Frost; anything else ignored.
  Manual/Eco are one family: reads 3 when setpoint <= 19, 2 when >= 20.
- 0x1023 target LE16; in Timer it is the current slot's temp, or 0 outside slots (= off).
- 0x1002 schedule: write [0,3,day] selects, read returns 31 bytes; write [1,3,day,+24 slot bytes,+4]
  stores it (rejected if any slot is all zeros, like the real heater).
- 0x0002 selector [n,0,0] -> [n, active, demand%] for elements 1..2 (0 and 3 read 000000).
- 0x0008 selector [1,0,0] -> [1, whole, tenths] room temperature.
- 0x0006 clock [20,YY,MM,DD,hh,mm,flag], writable. Day 0 of the schedule = Monday (assumption).
- 0x000a rated power LE16 (2000 W).

Real-hardware quirks reproduced:
- Packet length: writes longer than MTU-3 (i.e. needing a prepared/"long" write) fail, and long
  reads (offset > 0) fail. With Android's default MTU 23 the 31-byte schedule write fails with
  GATT status 133 until the app negotiates a bigger MTU, exactly as with the real heaters. Reads
  longer than MTU-1 come back truncated.
- One connection at a time: advertising stops while a central is connected.
- Unpaired access is refused (authenticated encryption required), triggering passkey pairing.
- No standby: mode 6 (and other unknown modes) are accepted but ignored.
- Empty schedule slots are rejected silently (write succeeds, schedule unchanged).
- Element selector 0 (and 3) read 000000; only 1 and 2 report heating.
- Clock starts 1-4 h slow; heater picks Eco/Manual from the setpoint; Timer target 0 between slots.
"""
import datetime as dt
import random


def cu(x):
    """Canonical 128-bit UUID text for a Dimplex 16-bit characteristic id."""
    return f"0000{x:04x}-0000-1000-8000-00805f9b34fb"


def svc_uuid(n):
    return f"00000000-000{n}-1000-8000-00805f9b34fb"


def short_id(uuid):
    """Inverse of cu(): '00001023-...' -> 0x1023. None for foreign UUIDs (e.g. OTA services)."""
    s = (uuid or "").strip().lower()
    if not s.endswith("-0000-1000-8000-00805f9b34fb"):
        return None
    if not s.startswith("0000"):
        return None
    try:
        return int(s[4:8], 16)
    except ValueError:
        return None


# Real layout: service index -> characteristic ids (so the app sees the same shape as hardware)
LAYOUT = {
    0: [0x0006, 0x1001, 0x1002, 0x1003, 0x1005, 0x1006, 0x1007, 0x1008, 0x100d, 0x1011, 0x1016,
        0x1017, 0x1023, 0x1027, 0x1028, 0x102a],
    1: [0x0001, 0x0002, 0x0007, 0x0008, 0x100e, 0x1010, 0x1020],
    2: [0x0005, 0x100a, 0x100b, 0x100c, 0x100f, 0x1019],
    3: [0x000a, 0x000b, 0x000c, 0x1022, 0x1029, 0x1050, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005,
        0x2009, 0x200a, 0x200b, 0x200c, 0x200d],
}
READ_ONLY = {0x1011, 0x2002, 0x2004, 0x2005, 0x2009, 0x200a, 0x200b, 0x200c, 0x200d, 0x1029, 0x1050, 0x0007}
CHARACTERISTICS = {cid for chars in LAYOUT.values() for cid in chars}


class Heater:
    """Pure state machine; no Bluetooth here so it can be unit-tested."""

    # Thermal constants, °C and seconds of simulated time.
    LOSS = 0.0004     # envelope loss to ambient, 1/s (unchanged from the first simulator)
    PULL = 0.004      # approach rate toward the target while the elements are on, 1/s
    POWER = 0.004     # °C/s per 1000 W of element power at full demand
    HYSTERESIS = 0.2  # elements switch off this far below the target

    def __init__(self, model="PLX200E;C;", watts=2000, room=18.0, ambient=10.0, seed=None):
        self.model, self.watts, self.room, self.ambient = model, watts, room, ambient
        self.mode, self.sub, self.setpoint = 3, 0, 18
        rnd = random.Random(seed)
        self.clock_offset = rnd.randint(-4 * 3600, -3600)  # real heaters' clocks drift badly
        self.preemptive, self.open_window = 0, bytearray(b"\x01" + b"\x00" * 8)
        default = [6, 30, 9, 30, 21, 0, 11, 0, 13, 0, 21, 0, 15, 0, 17, 0, 21, 0, 18, 0, 22, 0, 21, 0]
        self.schedule = {d: list(default) for d in range(7)}
        self.sched_sel, self.trac_sel, self.temp_sel, self.ver_sel = 0, 0, 0, 0
        self.elements_on = False

    # ---- time / target ----
    def now(self):
        return dt.datetime.now() + dt.timedelta(seconds=self.clock_offset)

    def slot_temp(self):
        n = self.now(); m = n.hour * 60 + n.minute
        s = self.schedule[n.weekday()]
        for i in range(4):
            sh, sm, eh, em, t, _ = s[i * 6:i * 6 + 6]
            if sh * 60 + sm <= m < eh * 60 + em:
                return t
        return 0

    def target(self):
        if self.mode == 1:
            return self.slot_temp()
        if self.mode == 4:
            return 7
        return self.setpoint

    def heating(self):
        """Element demand now: a thermostat with a little hysteresis, as on the real unit."""
        return self.target() > 0 and self.room < self.target() - self.HYSTERESIS

    def tick(self, dt_s, time_scale=1.0):
        """Advance the room temperature. Cooling goes to ambient, heating to the target, first
        order both ways, so histories look real without ever overshooting the setpoint.
        `time_scale` > 1 speeds up a long run (the harness uses it for history scenarios)."""
        delta = max(0.0, dt_s * time_scale)
        self.elements_on = self.heating()
        cool = (self.ambient - self.room) * self.LOSS
        heat = 0.0
        if self.elements_on:
            gain = self.POWER * self.watts / 1000.0
            heat = min(gain, (self.target() - self.room) * self.PULL)
        self.room += delta * (cool + heat)
        return self.room

    # ---- GATT reads ----
    def read(self, x):
        if x == 0x1001:
            m = self.mode
            if m in (2, 3):
                m = 3 if self.setpoint <= 19 else 2
            return [m, self.sub if m == 1 else 0, 0, 0, 0, 0]
        if x in (0x1023, 0x1003):
            return [self.target(), 0]
        if x == 0x1006: return [7, 0, 30, 0]
        if x == 0x1002:
            return [0, 3, self.sched_sel] + self.schedule[self.sched_sel] + [0, 0, 0, 0]
        if x == 0x0002:
            self.elements_on = self.room < self.target() - 0.2  # thermostat reacts immediately
            n = self.trac_sel
            on = n in (1, 2) and self.elements_on
            return [n, 1 if on else 0, 100 if on else 0] if n in (1, 2) else [n, 0, 0]
        if x == 0x0008:
            r = round(self.room, 1)
            return [self.temp_sel, int(r), int(round((r - int(r)) * 10))] if self.temp_sel == 1 else [self.temp_sel, 0, 0]
        if x == 0x0006:
            n = self.now(); return [20, n.year % 100, n.month, n.day, n.hour, n.minute, 1]
        if x == 0x000a: return [self.watts & 0xff, self.watts >> 8, 0x98, 0x08, 0, 0, 0, 0]
        if x == 0x1008: return [self.preemptive]
        if x == 0x1007: return list(self.open_window)
        if x == 0x1011: return [0]
        if x == 0x2005: return list(self.model.encode().ljust(32, b"\0"))
        if x == 0x2004: return list(b"<Dimplex>")
        if x == 0x2001: return [self.ver_sel, 1, 18]
        return [0]

    # ---- GATT writes ----
    def write(self, x, v):
        v = list(v)
        if x == 0x1001 and v and v[0] in (1, 2, 3, 4):
            self.mode, self.sub = v[0], v[1] if len(v) > 1 else 0
            if v[0] == 2: self.setpoint = 21   # presets, as on the real heater
            if v[0] == 3: self.setpoint = 18
        elif x == 0x1023 and v and self.mode in (2, 3) and 7 <= v[0] <= 30:
            self.setpoint = v[0]
        elif x == 0x1002 and len(v) >= 3:
            day = v[2] % 7
            if v[0] == 0:
                self.sched_sel = day
            elif v[0] == 1 and len(v) >= 27:
                slots = v[3:27]
                if all(any(slots[i * 6:i * 6 + 5]) for i in range(4)):  # empty slots are rejected
                    self.schedule[day] = slots
        elif x == 0x0002 and v: self.trac_sel = v[0]
        elif x == 0x0008 and v: self.temp_sel = v[0]
        elif x == 0x2001 and v: self.ver_sel = v[0]
        elif x == 0x0006 and len(v) >= 6:
            try:
                want = dt.datetime(2000 + v[1], v[2], v[3], v[4], v[5])
                self.clock_offset = (want - dt.datetime.now().replace(second=0, microsecond=0)).total_seconds()
            except ValueError:
                pass
        elif x == 0x1008 and v: self.preemptive = v[0]
        elif x == 0x1007 and v: self.open_window[: len(v)] = bytes(v[:9])


class GattError(Exception):
    """A GATT-level failure, carrying the error code the radio protocol uses.

    `code` is one of gatt_133 (real Android status 133 / not-supported), not_found,
    not_bonded, busy, out_of_range or disconnected.
    """

    def __init__(self, code="gatt_133", detail=""):
        super().__init__(f"{code}: {detail}" if detail else code)
        self.code = code
        self.detail = detail


class GattPeripheral:
    """One heater as a BLE peripheral: bonding, connections, MTU and byte-level quirks.

    The radio server owns the fleet of these; each is the single source of truth for "who is
    connected to this heater" and for what the bytes look like on the wire. No I/O here.
    """

    DEFAULT_MTU = 23
    MAX_MTU = 247

    def __init__(self, heater, addr="", pin="000000", quirks=True):
        self.heater = heater
        self.addr = addr
        self.pin = pin
        self.quirks = quirks
        self.mtu = self.DEFAULT_MTU
        self.connection = None      # name of the hub holding the link, or None
        self.bonded = set()         # hub names with a bonded link

    # ---- link lifecycle ----
    @property
    def advertising(self):
        return self.connection is None

    @property
    def connected_hub(self):
        return self.connection

    def connect(self, hub):
        if self.connection is not None and self.connection != hub:
            raise GattError("busy", f"{self.addr} already connected to {self.connection}")
        self.connection = hub
        self.mtu = self.DEFAULT_MTU       # every new link starts at the default MTU
        return self

    def disconnect(self):
        was = self.connection
        self.connection = None
        self.mtu = self.DEFAULT_MTU
        return was

    def bond(self, hub, pin):
        if str(pin) != str(self.pin):
            raise GattError("bad_pin", f"wrong pin for {self.addr}")
        self.bonded.add(hub)
        return True

    def is_bonded(self, hub):
        return not self.quirks or hub in self.bonded

    def request_mtu(self, hub, mtu=None):
        self._require_connection(hub)
        self.mtu = self.MAX_MTU if not mtu else max(self.DEFAULT_MTU, min(int(mtu), self.MAX_MTU))
        return self.mtu

    # ---- data path ----
    def char_id(self, uuid):
        if isinstance(uuid, int):
            cid = uuid
        else:
            cid = short_id(uuid)
        if cid is None or cid not in CHARACTERISTICS:
            raise GattError("not_found", f"no characteristic {uuid}")
        return cid

    def read(self, hub, uuid, offset=0):
        cid = self.char_id(uuid)
        self._require_connection(hub)
        if self.quirks and offset > 0:
            # Real heaters don't serve Read Blob: the read comes back truncated instead
            raise GattError("gatt_133", "long read not supported")
        value = bytes(self.heater.read(cid))
        if self.quirks and self.mtu:
            value = value[: max(0, self.mtu - 1)]
        return value

    def write(self, hub, uuid, value):
        cid = self.char_id(uuid)
        self._require_connection(hub)
        value = bytes(value)
        if self.quirks and len(value) > self.mtu - 3:
            # needs a prepared write, which the unit refuses: the app sees status 133
            raise GattError("gatt_133", f"{len(value)} bytes over mtu {self.mtu}")
        if cid in READ_ONLY:
            raise GattError("gatt_133", f"characteristic {cid:04x} is read-only")
        self.heater.write(cid, value)
        return None

    def _require_connection(self, hub):
        if self.connection != hub:
            raise GattError("disconnected", f"{self.addr} not connected to {hub}")
