"""Measure real pill inner core width & fit 1st/2nd/3rd-order curve to stretch trajectory."""

from __future__ import annotations

import math
import pathlib
import av

rec = pathlib.Path(r"c:\repos\iUI\recordings")


def measure_real_core_width(mp4_path: pathlib.Path, frame_indices: list[int], y_frac: float) -> None:
    c = av.open(str(mp4_path))
    vs = c.streams.video[0]
    w, h = vs.codec_context.width, vs.codec_context.height
    frames = {}
    for i, f in enumerate(c.decode(video=0)):
        if i == 0 or i in frame_indices:
            frames[i] = f.to_image().convert("RGB")
        if i > max(frame_indices):
            break
    c.close()

    base = frames[0].load()
    y = int(h * y_frac)
    print(f"\n=== Core pixel profile: {mp4_path.name} @ y={y_frac:.3f}H ({y}px) ===")
    for i in frame_indices:
        if i not in frames:
            continue
        px = frames[i].load()
        # Print luminance profile for x=0..65 where pill sits (and bright core >190 vs halo)
        core = [x for x in range(18, 160) if sum(px[x, y]) / 3 > 195]
        diff = [x for x in range(18, 160) if abs(sum(px[x, y]) / 3 - sum(base[x, y]) / 3) > 40]
        # Take contiguous run from first hit
        def first_run(xs):
            if not xs:
                return None
            r = [xs[0]]
            for v in xs[1:]:
                if v <= r[-1] + 2:
                    r.append(v)
                else:
                    break
            return r[0], r[-1], r[-1] - r[0] + 1
        cr = first_run(core)
        dr = first_run(diff)
        print(f"  f={i:3d}: brightCore(>195)={cr} ({cr[2]/w:.4f}W if cr)  diff(>40)={dr} ({dr[2]/w:.4f}W)" if cr and dr else f"  f={i:3d}: core={cr} diff={dr}")


# Check exact core widths on real iOS video frames:
# - 082215: f=60 (holding before wall), f=100 (at wall), f=190 (mid stretch), f=235 (max stretch)
measure_real_core_width(rec / "0to100_20261231_082215.mp4", [60, 100, 190, 235], 0.36)
# - 081615: f=60 (holding down), f=210 (max mute stretch — dark pill!)
measure_real_core_width(rec / "100to0_20261231_081615.mp4", [60, 210, 240], 0.36)
# - 082027: f=45 (wide tap), f=101 (wide swell peak), f=180 (relaxed wide)
measure_real_core_width(rec / "99to100_20261231_082027.mp4", [45, 101, 180], 0.36)

# Fit 1st-order exp vs 2nd-order critically damped vs 2nd-order underdamped vs 3rd-order to 082215 stretch!
# Observed topY(t) from 082215 f=174..246 (normalized y=0 at t0=1468.5ms, y=1 at peak 0.2442)
obs = [
    (0.000, 0.2692),
    (0.033, 0.2679),
    (0.041, 0.2667),
    (0.049, 0.2658),
    (0.058, 0.2646),
    (0.066, 0.2637),
    (0.074, 0.2629),
    (0.082, 0.2621),
    (0.093, 0.2612),
    (0.099, 0.2604),
    (0.108, 0.2596),
    (0.116, 0.2592),
    (0.124, 0.2583),
    (0.140, 0.2571),
    (0.148, 0.2567),
    (0.157, 0.2562),
    (0.165, 0.2554),
    (0.173, 0.2550),
    (0.182, 0.2546),
    (0.190, 0.2542),
    (0.206, 0.2533),
    (0.231, 0.2521),
    (0.256, 0.2512),
    (0.281, 0.2504),
    (0.322, 0.2492),
    (0.330, 0.2487),
    (0.379, 0.2483),
    (0.421, 0.2475),
    (0.470, 0.2467),
    (0.511, 0.2458),
    (0.544, 0.2450),
    (0.594, 0.2442),
]
# Shift t so actual motion starts at t=0.025 (onset), normalize y: (0.2692 - y) / (0.2692 - 0.2442)
t_pts = [max(0.0, t - 0.025) for t, _ in obs]
y_pts = [(0.2692 - y) / (0.2692 - 0.2442) for _, y in obs]

def rmse(fn):
    err = sum((fn(t) - y) ** 2 for t, y in zip(t_pts, y_pts)) / len(t_pts)
    return math.sqrt(err)

# Grid search best parameters for:
# 1st order: 1 - exp(-t/tau)
best1 = min(((rmse(lambda t, tau=tau: 1.0 - math.exp(-t / tau)), tau) for tau in [i * 0.005 for i in range(10, 80)]))
# 2nd order critically damped: 1 - (1 + w*t) * exp(-w*t)
best2 = min(((rmse(lambda t, w=w: 1.0 - (1.0 + w * t) * math.exp(-w * t)), w) for w in [i * 0.25 for i in range(12, 80)]))
# 3rd order critically damped: 1 - (1 + w*t + 0.5*(w*t)^2) * exp(-w*t)
best3 = min(((rmse(lambda t, w=w: 1.0 - (1.0 + w * t + 0.5 * (w * t) ** 2) * math.exp(-w * t)), w) for w in [i * 0.25 for i in range(16, 100)]))
# 2nd order OVERDAMPED (fast launch, long viscoelastic creep!): 1 - c1*exp(-r1*t) + c2*exp(-r2*t)
best_od = (999.0, 0, 0)
for r1 in [i * 0.5 for i in range(16, 60)]:
    for r2 in [i * 0.25 for i in range(8, 30)]:
        if r1 <= r2 + 1.0:
            continue
        def fn(t, r1=r1, r2=r2):
            return 1.0 - (r1 * math.exp(-r2 * t) - r2 * math.exp(-r1 * t)) / (r1 - r2)
        e = rmse(fn)
        if e < best_od[0]:
            best_od = (e, r1, r2)

print("\n=== Curve Fit to 120fps iOS Max-Stretch (082215) ===")
print(f"  1st-order exp:            RMSE={best1[0]:.4f}  tau={best1[1]:.3f}s")
print(f"  2nd-order crit-damped:    RMSE={best2[0]:.4f}  w={best2[1]:.2f} rad/s (k={best2[1]**2:.0f})")
print(f"  3rd-order crit-damped:    RMSE={best3[0]:.4f}  w={best3[1]:.2f} rad/s")
print(f"  2nd-order OVERDAMPED:     RMSE={best_od[0]:.4f}  r1={best_od[1]:.2f}, r2={best_od[2]:.2f}")

# Convert best overdamped (r1, r2) to equivalent spring (k, dampingRatio)!
_, r1, r2 = best_od
k_eq = r1 * r2
zeta_eq = (r1 + r2) / (2.0 * math.sqrt(k_eq))
print(f"  => Equivalent spring:     stiffness={k_eq:.1f}, dampingRatio={zeta_eq:.3f}")
# Print predicted vs actual at key instants
print("\n  t(ms) | actual | 1st-ord | 2nd-crit | overdamped")
for t, y in zip(t_pts[::4], y_pts[::4]):
    p1 = 1.0 - math.exp(-t / best1[1])
    p2 = 1.0 - (1.0 + best2[1] * t) * math.exp(-best2[1] * t)
    po = 1.0 - (r1 * math.exp(-r2 * t) - r2 * math.exp(-r1 * t)) / (r1 - r2)
    print(f"  {t*1000:5.0f} | {y:6.3f} | {p1:7.3f} | {p2:8.3f} | {po:10.3f}")

# Now ALSO fit 99->100 "咕咚" onset & settle from 082027!
obs99 = [
    (0.000, 0.3004),
    (0.007, 0.2971),
    (0.015, 0.2946),
    (0.024, 0.2921),
    (0.033, 0.2904),
    (0.041, 0.2888),
    (0.049, 0.2875),
    (0.057, 0.2863),
    (0.065, 0.2850),
    (0.073, 0.2842),
    (0.082, 0.2821),
    (0.091, 0.2812),
    (0.098, 0.2804),
    (0.115, 0.2792),
    (0.132, 0.2779),
    (0.149, 0.2767),
    (0.164, 0.2758),
    (0.182, 0.2750),
    (0.198, 0.2742),
    (0.247, 0.2721),
    (0.271, 0.2712),
    (0.304, 0.2704),
    (0.371, 0.2692),
    (0.494, 0.2683),
]
t99 = [t for t, _ in obs99]
y99 = [(0.3004 - y) / (0.3004 - 0.2683) for _, y in obs99]
b1_99 = min(((math.sqrt(sum((1 - math.exp(-t/tau) - y)**2 for t, y in zip(t99, y99))/len(t99)), tau) for tau in [i * 0.005 for i in range(10, 60)]))
b2_99 = min(((math.sqrt(sum((1 - (1 + w*t)*math.exp(-w*t) - y)**2 for t, y in zip(t99, y99))/len(t99)), w) for w in [i * 0.5 for i in range(12, 60)]))
print(f"\n=== Curve Fit to 99->100 Swell (082027) ===")
print(f"  1st-order exp:            RMSE={b1_99[0]:.4f}  tau={b1_99[1]:.3f}s")
print(f"  2nd-order crit-damped:    RMSE={b2_99[0]:.4f}  w={b2_99[1]:.2f} rad/s (k={b2_99[1]**2:.0f})")
