"""Live 100->0 and 0->100 hold capture on iDroid with continuous 400Hz accel polling."""

from __future__ import annotations

import math
import re
import subprocess
import time

SAMPLE_PAT = re.compile(
    r"\(ts=([0-9.]+),\s*wall=([0-9:.]+)\)\s+(-?[0-9.]+),\s*(-?[0-9.]+),\s*(-?[0-9.]+)"
)


def adb_sh(cmd: str) -> str:
    return subprocess.run(
        ["adb", "shell", cmd],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    ).stdout


def read_accel() -> dict[int, tuple[str, float, float, float]]:
    out = adb_sh("dumpsys sensorservice | grep -A 52 'bmi26x Accelerometer Non-wakeup: last 50'")
    res = {}
    for ln in out.splitlines():
        if "last 50" in ln:
            continue
        s = ln.strip()
        if not s or not s[0].isdigit():
            break
        m = SAMPLE_PAT.search(s)
        if m:
            res[int(float(m.group(1)) * 1e9)] = (
                m.group(2),
                float(m.group(3)),
                float(m.group(4)),
                float(m.group(5)),
            )
    return res


def run_hold(label: str, dev: str, code: int, hold_s: float, base: tuple[float, float, float]) -> None:
    print(f"\n=== {label} ({dev} code={code} hold={hold_s}s) ===")
    adb_sh(f"sendevent {dev} 1 {code} 1; sendevent {dev} 0 0 0")
    merged: dict[int, tuple[str, float, float, float]] = {}
    t_end = time.time() + hold_s
    while time.time() < t_end:
        merged.update(read_accel())
        time.sleep(0.05)
    adb_sh(f"sendevent {dev} 1 {code} 0; sendevent {dev} 0 0 0")
    t_tail = time.time() + 0.35
    while time.time() < t_tail:
        merged.update(read_accel())
        time.sleep(0.05)

    ordered = sorted(merged.items(), key=lambda kv: kv[0])
    # Compute true 180Hz high-pass AC amplitude (completely immune to baseline/stand shift!)
    hp_spikes = []
    max_hp = 0.0
    for i in range(1, len(ordered)):
        t0, (_, x0, y0, z0) = ordered[i - 1]
        t1, (w1, x1, y1, z1) = ordered[i]
        dt_ms = (t1 - t0) / 1e6
        if dt_ms > 8.0:
            continue
        hp = 0.5 * math.sqrt((x1 - x0) ** 2 + (y1 - y0) ** 2 + (z1 - z0) ** 2)
        if hp > max_hp:
            max_hp = hp
        if hp >= 0.065:
            hp_spikes.append((t1, w1, hp, x1 - x0, y1 - y0, z1 - z0))
    print(f"  captured {len(ordered)} unique 400Hz samples, max hp180 = {max_hp:.3f} m/s², spikes(>=0.065) = {len(hp_spikes)}")
    if hp_spikes:
        pulses = [[hp_spikes[0]]]
        for sp in hp_spikes[1:]:
            if (sp[0] - pulses[-1][-1][0]) / 1e6 > 25.0:
                pulses.append([sp])
            else:
                pulses[-1].append(sp)
        print(f"  detected {len(pulses)} motor pulses:")
        for i, p in enumerate(pulses):
            pk = max(p, key=lambda x: x[2])
            dur = (p[-1][0] - p[0][0]) / 1e6
            dt_prev = (p[0][0] - pulses[i - 1][0][0]) / 1e6 if i > 0 else 0.0
            print(f"    #{i+1:2d} wall={p[0][1]} (+{dt_prev:5.1f}ms) dur={dur:4.1f}ms hp180_peak={pk[2]:.3f}m/s² (dx={pk[3]:+.2f} dy={pk[4]:+.2f} dz={pk[5]:+.2f})")
    return pulses if hp_spikes else []


def measure_oneshot_hp180(dur: int, amp: int) -> tuple[float, float, float]:
    out = adb_sh(
        f"cmd vibrator_manager synced -f -B oneshot -a {dur} {amp}; sleep 0.055; "
        "dumpsys sensorservice | grep -A 52 'bmi26x Accelerometer Non-wakeup: last 50'"
    )
    pts = []
    for ln in out.splitlines():
        if "last 50" in ln:
            continue
        s = ln.strip()
        if not s or not s[0].isdigit():
            continue
        m = SAMPLE_PAT.search(s)
        if m:
            pts.append((int(float(m.group(1)) * 1e9), float(m.group(3)), float(m.group(4)), float(m.group(5))))
    pts.sort(key=lambda x: x[0])
    hps = []
    for i in range(1, len(pts)):
        dt_ms = (pts[i][0] - pts[i - 1][0]) / 1e6
        if dt_ms > 8.0:
            continue
        hp = 0.5 * math.sqrt((pts[i][1] - pts[i - 1][1]) ** 2 + (pts[i][2] - pts[i - 1][2]) ** 2 + (pts[i][3] - pts[i - 1][3]) ** 2)
        hps.append((pts[i][0], hp))
    act = [t for t, h in hps if h >= 0.065]
    pk = max((h for _, h in hps), default=0.0)
    d = (act[-1] - act[0]) / 1e6 if len(act) >= 2 else 0.0
    imp = sum(h * 0.00251 for _, h in hps if h >= 0.065)
    return pk, d, imp


def main() -> None:
    b_map = read_accel()
    if not b_map:
        print("NO ACCEL DATA!")
        return
    vals = list(b_map.values())
    base = (
        sum(v[1] for v in vals) / len(vals),
        sum(v[2] for v in vals) / len(vals),
        sum(v[3] for v in vals) / len(vals),
    )
    print(f"Baseline: bx={base[0]:.3f} by={base[1]:.3f} bz={base[2]:.3f} (n={len(vals)})")

    adb_sh("logcat -c")
    before_v = adb_sh("dumpsys vibrator_manager")
    before_cnt = before_v.count("dev.idroid.panel")

    # Warm up iDroid volume haptic relay with +-+- taps first
    print(">>> Warming up iDroid with +-+- ...")
    for dev, code in [
        ("/dev/input/event0", 115),
        ("/dev/input/event2", 114),
        ("/dev/input/event0", 115),
        ("/dev/input/event2", 114),
    ]:
        adb_sh(f"sendevent {dev} 1 {code} 1; sendevent {dev} 0 0 0; sleep 0.08; sendevent {dev} 1 {code} 0; sendevent {dev} 0 0 0")
        time.sleep(0.22)
    time.sleep(0.5)

    # Capture 100 -> 0 -> 100 with generous hold so we catch multiple real iOS ticks
    run_hold("100 -> 0 (clean down)", "/dev/input/event2", 114, 1.5, base)
    time.sleep(1.0)
    run_hold("0 -> 100 (clean up)", "/dev/input/event0", 115, 1.5, base)
    time.sleep(0.8)

    # Also measure our candidate oneshots on the EXACT same hp180 metric!
    print("\n=== Apples-to-apples oneshot hp180 comparison ===")
    for dur, amp in [(2, 30), (3, 50), (4, 75), (5, 75), (6, 90), (6, 110), (6, 140), (6, 180), (8, 120)]:
        pk, d, imp = measure_oneshot_hp180(dur, amp)
        print(f"  oneshot({dur},{amp:3d}) -> hp180_peak={pk:.3f} m/s²  dur={d:4.1f}ms  hp_imp={imp:.5f}")
        time.sleep(0.18)

    after_v = adb_sh("dumpsys vibrator_manager")
    after_cnt = after_v.count("dev.idroid.panel")
    print(f"\n=== vibrator_manager count: {before_cnt} -> {after_cnt} ===")
    new_lines = [ln.strip() for ln in after_v.splitlines() if "dev.idroid.panel" in ln and ln not in before_v]
    for ln in new_lines[-20:]:
        print(" ", ln)

    print("\n=== AudioFlinger speaker volume ===")
    logs = adb_sh("logcat -d")
    for ln in logs.splitlines():
        if "audio_volume_stream_music_device_speaker" in ln:
            print(" ", ln.strip())


if __name__ == "__main__":
    main()
