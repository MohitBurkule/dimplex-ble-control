"""Thin helpers over sim/heater_model.py for the harness.

The model is not a package (sim/heater_sim.py imports it by plain module name), so put sim/ on
sys.path once here and re-export what the rest of the harness needs.
"""
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SIM = ROOT / "sim"
for p in (str(ROOT), str(SIM)):
    if p not in sys.path:
        sys.path.insert(0, p)

from heater_model import (  # noqa: E402  (path juggling above)
    CHARACTERISTICS,
    GattError,
    GattPeripheral,
    Heater,
    cu,
    short_id,
)

MODE_NAMES = {1: "timer", 2: "manual", 3: "eco", 4: "frost"}
MODE_IDS = {name: num for num, name in MODE_NAMES.items()}


def mode_name(mode):
    return MODE_NAMES.get(mode, f"mode{mode}")


def uuid_of(value):
    """Accept 0x1023, '1023', '00001023-...' and return the canonical 128-bit text."""
    if isinstance(value, int):
        return cu(value)
    s = str(value).strip().lower()
    if s.startswith("0x"):
        return cu(int(s, 16))
    if len(s) <= 4 and all(c in "0123456789abcdef" for c in s):
        return cu(int(s, 16))
    return s


__all__ = [
    "ROOT", "SIM", "CHARACTERISTICS", "GattError", "GattPeripheral", "Heater", "cu", "short_id",
    "MODE_NAMES", "MODE_IDS", "mode_name", "uuid_of",
]
