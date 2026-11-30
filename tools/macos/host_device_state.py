"""Collect the read-only device state used by Stone's APK session."""

import ctypes
import os
import re
import subprocess


UNKNOWN = 255


def _pmset(option):
    try:
        return subprocess.run(
            ["/usr/bin/pmset", "-g", option] if option else ["/usr/bin/pmset", "-g"],
            check=True, capture_output=True, text=True, timeout=2,
            env=dict(os.environ, LC_ALL="C"),
        ).stdout
    except (OSError, subprocess.SubprocessError):
        return ""


def _power_fields(status):
    source = re.search(r"^Now drawing from '(AC Power|Battery Power)'", status, re.MULTILINE)
    external_power = int(source[1] == "AC Power") if source else UNKNOWN
    battery = re.search(r"^[ \t]*-InternalBattery-.*?(\d{1,3})%;[ \t]*([^;\n]+)", status, re.MULTILINE)
    absent = "present: false" in status or (
        external_power == 1 and len(status.strip().splitlines()) == 1 and not battery
    )
    if absent:
        return external_power, 128, UNKNOWN
    if not battery or int(battery[1]) > 100:
        return external_power, UNKNOWN, UNKNOWN
    return external_power, 8 if battery[2].strip() == "charging" else 0, int(battery[1])


def battery_snapshot():
    """Return external power, battery flags, charge percent and Low Power Mode."""
    external_power, flags, percent = _power_fields(_pmset("batt"))
    setting = re.search(r"^[ \t]*lowpowermode[ \t]+([01])[ \t]*$", _pmset(None), re.MULTILINE)
    saver = int(setting[1]) if setting else UNKNOWN
    return ",".join(str(field) for field in (external_power, flags, percent, saver))


def thermal_snapshot():
    """Return the macOS ProcessInfo thermal state, or an unknown value."""
    try:
        foundation = ctypes.CDLL("/System/Library/Frameworks/Foundation.framework/Foundation")
        objc = ctypes.CDLL("/usr/lib/libobjc.A.dylib")
        lookup = objc.objc_getClass
        selector = objc.sel_registerName
        for function in (lookup, selector):
            function.argtypes = [ctypes.c_char_p]
            function.restype = ctypes.c_void_p
        address = ctypes.cast(objc.objc_msgSend, ctypes.c_void_p).value
        process_info = ctypes.CFUNCTYPE(ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p)(address)
        thermal_state = ctypes.CFUNCTYPE(ctypes.c_ssize_t, ctypes.c_void_p, ctypes.c_void_p)(address)
        info = process_info(lookup(b"NSProcessInfo"), selector(b"processInfo"))
        value = thermal_state(info, selector(b"thermalState")) if info else UNKNOWN
        return str(value if value in range(4) else UNKNOWN)
    except (OSError, AttributeError):
        return str(UNKNOWN)
