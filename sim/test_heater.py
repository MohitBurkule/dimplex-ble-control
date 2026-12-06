"""Model tests for the simulator (no Bluetooth):
    uv run --with dbus-fast --with pytest python -m pytest sim -q
"""
import importlib

import pytest

from heater_model import CHARACTERISTICS, GattError, GattPeripheral, Heater, cu, short_id

OFF = [b for i in range(4) for b in (3, i, 3, i + 1, 7, 0)]


def test_manual_eco_by_setpoint():
    h = Heater(); h.write(0x1001, [2, 0, 0, 0, 0, 0])
    assert h.read(0x1001)[0] == 2 and h.read(0x1023) == [21, 0]
    h.write(0x1023, [18, 0]); assert h.read(0x1001)[0] == 3


def test_no_standby():
    h = Heater(); before = h.read(0x1001); h.write(0x1001, [6, 3, 0, 0, 0, 0]); assert h.read(0x1001) == before


def test_off_schedule_and_empty_slots_rejected():
    h = Heater()
    h.write(0x1002, [1, 3, 0] + [3, 0, 3, 1, 7, 0] + [0] * 18 + [0] * 4)  # empty slots: ignored
    h.write(0x1002, [0, 3, 0]); assert h.read(0x1002)[3:27] != [3, 0, 3, 1, 7, 0] + [0] * 18
    for d in range(7): h.write(0x1002, [1, 3, d] + OFF + [0] * 4)
    h.write(0x1001, [1, 3, 0, 0, 0, 0])
    h.write(0x1002, [0, 3, 0]); assert h.read(0x1002)[3:27] == OFF and len(h.read(0x1002)) == 31
    if not (h.now().hour == 3 and h.now().minute < 4):
        assert h.read(0x1023) == [0, 0]


def test_elements_and_room():
    h = Heater(room=15); h.write(0x1001, [2, 0, 0, 0, 0, 0]); h.tick(1)
    h.write(0x0002, [0, 0, 0]); assert h.read(0x0002) == [0, 0, 0]
    h.write(0x0002, [1, 0, 0]); assert h.read(0x0002) == [1, 1, 100]
    h.write(0x0008, [1, 0, 0]); assert h.read(0x0008)[0] == 1
    t0 = h.room; h.tick(600); assert h.room > t0


# ---- thermal physics (harness addition) ----

def test_tick_moves_toward_ambient_when_idle():
    h = Heater(room=20.0, ambient=10.0)
    h.write(0x1001, [4, 0, 0, 0, 0, 0])   # frost: target 7 -> elements off at 20 degrees
    for _ in range(600):
        h.tick(1)
    assert h.room < 20.0 and h.room > 10.0
    assert not h.elements_on


def test_tick_moves_toward_target_when_heating_never_overshoots():
    h = Heater(room=15.0, ambient=10.0)
    h.write(0x1001, [2, 0, 0, 0, 0, 0]); h.write(0x1023, [21, 0])
    for _ in range(3600):
        h.tick(1)
        assert h.room <= 21.0 + 1e-9
    assert 19.9 < h.room <= 21.0  # settles just below the setpoint, no overshoot


def test_time_scale_speeds_up_the_simulation():
    slow, fast = Heater(room=15.0), Heater(room=15.0)
    for h in (slow, fast):
        h.write(0x1001, [2, 0, 0, 0, 0, 0])
    for _ in range(60):
        slow.tick(1, time_scale=1.0)
        fast.tick(1, time_scale=30.0)
    assert fast.room > slow.room


# ---- GATT peripheral ----

def test_short_id_roundtrip():
    assert short_id(cu(0x1023)) == 0x1023
    assert short_id("00060000-f8ce-11e4-abf4-0002a5d5c51b") is None
    assert short_id("nonsense") is None
    assert len(CHARACTERISTICS) == sum(len(v) for v in __import__("heater_model").LAYOUT.values())


def test_gatt_mtu_default_truncates_reads_and_refuses_long_writes():
    p = GattPeripheral(Heater()); p.connect("hub-a")
    assert p.mtu == 23
    # 31-byte schedule read comes back truncated to mtu-1 = 22 bytes
    assert len(p.read("hub-a", cu(0x1002))) == 22
    with pytest.raises(GattError) as e:
        p.write("hub-a", cu(0x1002), bytes([1, 3, 0] + [3, 0, 3, 1, 7, 0] + [0] * 18 + [0] * 4))
    assert e.value.code == "gatt_133"
    assert p.request_mtu("hub-a", 247) == 247
    assert len(p.read("hub-a", cu(0x1002))) == 31
    p.write("hub-a", cu(0x1002), bytes([1, 3, 0] + [3, 0, 3, 1, 7, 0] + [0] * 18 + [0] * 4))


def test_gatt_one_connection_and_bonding():
    p = GattPeripheral(Heater(), addr="AA:BB", pin="1234")
    assert p.advertising
    p.connect("hub-a"); assert not p.advertising and p.connected_hub == "hub-a"
    with pytest.raises(GattError) as e:
        p.connect("hub-b")
    assert e.value.code == "busy"
    with pytest.raises(GattError) as e:
        p.bond("hub-a", "0000")
    assert e.value.code == "bad_pin"
    assert p.bond("hub-a", "1234")
    p.disconnect(); assert p.advertising and p.mtu == 23
    p.connect("hub-b")   # second hub may take the free link


def test_gatt_unknown_uuid_and_long_read_and_disconnected():
    p = GattPeripheral(Heater())
    with pytest.raises(GattError) as e:
        p.read("hub-a", cu(0x1023))
    assert e.value.code == "disconnected"
    p.connect("hub-a")
    with pytest.raises(GattError) as e:
        p.read("hub-a", "00060000-f8ce-11e4-abf4-0002a5d5c51b")
    assert e.value.code == "not_found"
    with pytest.raises(GattError) as e:
        p.read("hub-a", cu(0x1002), offset=22)
    assert e.value.code == "gatt_133"


def test_heater_sim_imports_the_same_model_when_dbus_is_present():
    pytest.importorskip("dbus_fast")
    sim = importlib.import_module("heater_sim")
    assert sim.Heater is Heater
