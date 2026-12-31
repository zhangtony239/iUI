"""
Pure-Python 400Hz accelerometer haptic sweep using `adb shell dumpsys sensorservice`.
Measures the exact physical acceleration (X, Y, Z, peak |Δa|, impulse, energy, ring-down)
of the device's 179.6Hz X-axis linear motor directly while it sits on a stand.

Note: Requires any listener keeping bmi26x Accelerometer at 400Hz (e.g. HapticProbe ON).
"""

from __future__ import annotations

import math
import re
import subprocess
import time

SAMPLE_PAT = re.compile(
    r"\(ts=([0-9.]+),\s*wall=([0-9:.]+)\)\s+(-?[0-9.]+),\s*(-?[0-9.]+),\s*(-?[0-9.]+)"
)


def run_adb(*args: str) -> str:
    return subprocess.run(
        ["adb", *args],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    ).stdout


def read_accel_window() -> list[tuple[int, str, float, float, float]]:
    out = run_adb("shell", "dumpsys sensorservice")
    marker = "bmi26x Accelerometer Non-wakeup: last 50 events"
    idx = out.find(marker)
    if idx < 0:
        return []
    lines = out[idx + len(marker) :].splitlines()
    samples = []
    for ln in lines:
        s = ln.strip()
        if not s:
            continue
        if not s[0].isdigit():
            break
        m = SAMPLE_PAT.search(s)
        if m:
            samples.append(
                (int(float(m.group(1)) * 1e9), m.group(2), float(m.group(3)), float(m.group(4)), float(m.group(5)))
            )
    return samples


def measure_baseline(n_reads: int = 3) -> tuple[float, float, float]:
    xs, ys, zs = [], [], []
    for _ in range(n_reads):
        for _, _, ax, ay, az in read_accel_window():
            xs.append(ax)
            ys.append(ay)
            zs.append(az)
        time.sleep(0.05)
    return sum(xs) / len(xs), sum(ys) / len(ys), sum(zs) / len(zs)


def analyze_samples(
    samples: list[tuple[int, str, float, float, float]],
    base: tuple[float, float, float],
    noise_thresh: float = 0.08,
) -> dict:
    bx, by, bz = base
    mags = []
    dts = []
    for i, (ts, _, ax, ay, az) in enumerate(samples):
        dx, dy, dz = ax - bx, ay - by, az - bz
        mags.append(math.sqrt(dx * dx + dy * dy + dz * dz))
        if i == 0:
            dts.append(0.00251)
        else:
            dts.append(max(0.0005, min(0.01, (ts - samples[i - 1][0]) / 1e9)))
    peak = max(mags) if mags else 0.0
    active_idx = [i for i, m in enumerate(mags) if m >= noise_thresh]
    if active_idx:
        dur_ms = (samples[active_idx[-1]][0] - samples[active_idx[0]][0]) / 1e6
    else:
        dur_ms = 0.0
    imp = sum(m * dt for m, dt in zip(mags, dts) if m >= noise_thresh)
    eng = sum((m * m) * dt for m, dt in zip(mags, dts) if m >= noise_thresh)
    return {
        "peak": peak,
        "dur_ms": dur_ms,
        "imp": imp,
        "eng": eng,
        "n_active": len(active_idx),
        "samples": len(samples),
        "mags": mags,
    }


def capture_after_trigger(cmd_str: str, base: tuple[float, float, float]) -> dict:
    # Execute trigger + sleep + dumpsys inside ONE adb shell call so USB latency
    # never pushes the 125ms accelerometer buffer past the motor pulse!
    shell_cmd = (
        f"{cmd_str}; sleep 0.055; "
        "dumpsys sensorservice | grep -A 52 'bmi26x Accelerometer Non-wakeup: last 50'"
    )
    out = run_adb("shell", shell_cmd)
    lines = out.splitlines()
    samples = []
    started = False
    for ln in lines:
        if "last 50 events" in ln:
            started = True
            continue
        if not started:
            continue
        s = ln.strip()
        if not s:
            continue
        if not s[0].isdigit():
            break
        m = SAMPLE_PAT.search(s)
        if m:
            samples.append(
                (int(float(m.group(1)) * 1e9), m.group(2), float(m.group(3)), float(m.group(4)), float(m.group(5)))
            )
    return analyze_samples(samples, base)


def capture_idroid_live(base: tuple[float, float, float], timeout_s: float = 20.0) -> list[dict]:
    print(f">>> 开始监听 {timeout_s:.0f}s：请在 iDroid 中按几次音量键（轻按即可，已启用 180Hz 差分滤波忽略手碰支架）...")
    t_end = time.time() + timeout_s
    seen_vib = set(
        ln.strip()
        for ln in run_adb("shell", "dumpsys vibrator_manager").splitlines()
        if "dev.idroid.panel" in ln
    )
    captured = []
    while time.time() < t_end:
        time.sleep(0.05)
        cur_vib = [
            ln.strip()
            for ln in run_adb("shell", "dumpsys vibrator_manager").splitlines()
            if "dev.idroid.panel" in ln
        ]
        new_v = [ln for ln in cur_vib if ln not in seen_vib]
        if new_v:
            # Wait 60ms so the pulse sits cleanly inside the 125ms 400Hz window
            time.sleep(0.06)
            samples = read_accel_window()
            # High-pass (1st-order diff across 2.51ms): passes 180Hz motor, kills <20Hz finger bump!
            hp_mags = []
            for i in range(1, len(samples)):
                dx = samples[i][2] - samples[i - 1][2]
                dy = samples[i][3] - samples[i - 1][3]
                dz = samples[i][4] - samples[i - 1][4]
                hp_mags.append(0.5 * math.sqrt(dx * dx + dy * dy + dz * dz))
            hp_peak = max(hp_mags) if hp_mags else 0.0
            m = analyze_samples(samples, base, noise_thresh=0.09)
            for ln in new_v:
                seen_vib.add(ln)
            m["hp_peak"] = hp_peak
            captured.append(m)
            print(
                f"  [iDroid HIT #{len(captured)}] peak={m['peak']:.3f}m/s² hp180={hp_peak:.3f}m/s² "
                f"dur={m['dur_ms']:.1f}ms imp={m['imp']:.4f} eng={m['eng']:.4f} (n={m['n_active']})"
            )
            time.sleep(0.15)
    return captured


def main() -> None:
    import sys

    base = measure_baseline()
    print(f"Baseline: bx={base[0]:.3f} by={base[1]:.3f} bz={base[2]:.3f}")

    mode = sys.argv[1] if len(sys.argv) > 1 else "sweep"
    if mode == "idroid":
        hits = capture_idroid_live(base, timeout_s=15.0)
        if hits:
            avg = {k: sum(h[k] for h in hits) / len(hits) for k in ("peak", "dur_ms", "imp", "eng")}
            print(f"\n>>> iDroid AVG ({len(hits)}): peak={avg['peak']:.3f} dur={avg['dur_ms']:.1f}ms imp={avg['imp']:.4f} eng={avg['eng']:.4f}")
        else:
            print("未捕获到 iDroid 脉冲。")
        return

    print("\n=== Sweeping oneshot(dur, amp) on 400Hz bmi26x ===")
    print("  cfg              | peak m/s² | dur ms | imp     | eng     | active")
    rows = []
    for dur in (2, 3, 4, 5, 6, 8):
        for amp in (30, 50, 75, 110, 150, 200):
            m = capture_after_trigger(
                f"cmd vibrator_manager synced -f -B oneshot -a {dur} {amp}",
                base,
            )
            rows.append((f"oneshot({dur},{amp:3d})", m))
            print(
                f"  oneshot({dur},{amp:3d}) | {m['peak']:9.3f} | {m['dur_ms']:6.1f} | "
                f"{m['imp']:7.4f} | {m['eng']:7.4f} | {m['n_active']:3d}"
            )
            time.sleep(0.16)

    print("\n=== Testing prebaked EFFECT_TICK / CLICK ===")
    for name, eid in [("TICK(2)", 2), ("CLICK(0)", 0), ("POP(4)", 4), ("THUD(3)", 3)]:
        m = capture_after_trigger(
            f"cmd vibrator_manager synced -f -B prebaked -b {eid}",
            base,
        )
        print(
            f"  {name:16s} | {m['peak']:9.3f} | {m['dur_ms']:6.1f} | "
            f"{m['imp']:7.4f} | {m['eng']:7.4f} | {m['n_active']:3d}"
        )
        time.sleep(0.20)


if __name__ == "__main__":
    main()
