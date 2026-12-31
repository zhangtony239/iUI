"""Sub-pixel analyzer for iOS black recessed mask timing & shoulder bevel curve."""

from __future__ import annotations

import math
import pathlib
import av

rec = pathlib.Path(r"c:\repos\iUI\recordings")


def analyze_mask_timing_and_shape(mp4_path: pathlib.Path, mask_y_frac: float, label: str) -> None:
    c = av.open(str(mp4_path))
    vs = c.streams.video[0]
    w, h = vs.codec_context.width, vs.codec_context.height
    frames = []
    for i, f in enumerate(c.decode(video=0)):
        t_ms = float(f.time * 1000.0) if f.time is not None else i * 8.333
        frames.append((t_ms, f.to_image().convert("RGB")))
    c.close()

    base = frames[0][1].load()
    yc = int(h * mask_y_frac)
    print(f"\n================ {label}: {mp4_path.name} ({w}x{h}) @ y={mask_y_frac:.3f}H ================")

    # Sub-pixel horizontal depth at mask center y using linear luminance drop (bg -> 0 black)
    def subpixel_depth(px, y):
        # Reference background just past max mask (~x=20)
        bg = sum(base[20, y]) / 3.0
        if bg < 30:
            bg = 120.0
        # Walk x=0..22 summing coverage = clamp((bg - lum)/bg, 0, 1)
        cov = 0.0
        for x in range(22):
            lum = sum(px[x, y]) / 3.0
            frac = max(0.0, min(1.0, (bg - lum) / max(bg, 1.0)))
            if frac < 0.05 and x > 2:
                break
            cov += frac
        return cov

    # 1. Track depth(t) across all frames
    series = []
    for i, (t, img) in enumerate(frames):
        px = img.load()
        # Average 5 rows around center for ultra-clean sub-pixel precision
        d = sum(subpixel_depth(px, yc + dy) for dy in (-4, -2, 0, 2, 4)) / 5.0
        series.append((i, t, d))

    max_d = max(s[2] for s in series)
    print(f"  Peak sub-pixel depth = {max_d:.2f}px ({max_d/w:.4f}*W)")

    # Print attack segment (first rise from 0.2px to >98% max)
    attack = []
    in_atk = False
    for i, t, d in series:
        if not in_atk and d > 0.25:
            in_atk = True
            # Include one frame prior
            if i > 0:
                attack.append(series[i - 1])
        if in_atk:
            attack.append((i, t, d))
            if d >= max_d * 0.985:
                break

    print("\n  [ATTACK — slide IN]")
    if attack:
        t0 = attack[0][1]
        for i, t, d in attack:
            print(f"    dt={t - t0:6.1f}ms | depth={d:5.2f}px | norm={d / max_d:.3f}")

        # Fit 1st-order exp vs 2nd-order crit-damped vs cubic ease-out
        pts = [((t - t0) / 1000.0, min(1.0, d / max_d)) for _, t, d in attack]
        def rmse(fn):
            return math.sqrt(sum((fn(t) - y) ** 2 for t, y in pts) / len(pts))
        b1 = min((rmse(lambda t, tau=tau: 1.0 - math.exp(-t / tau)), tau) for tau in [i * 0.002 for i in range(5, 60)])
        b2 = min((rmse(lambda t, w=w: 1.0 - (1.0 + w * t) * math.exp(-w * t)), w) for w in [i * 0.5 for i in range(10, 120)])
        b_eo3 = min((rmse(lambda t, T=T: 1.0 - (1.0 - min(1.0, t / T)) ** 3), T) for T in [i * 0.005 for i in range(10, 60)])
        print(f"    Fit 1st-exp:       RMSE={b1[0]:.4f}  tau={b1[1]*1000:.1f}ms")
        print(f"    Fit 2nd-crit:      RMSE={b2[0]:.4f}  w={b2[1]:.1f} rad/s (k={b2[1]**2:.0f})")
        print(f"    Fit cubic easeOut: RMSE={b_eo3[0]:.4f}  dur={b_eo3[1]*1000:.0f}ms")

    # Print release segment (drop from >95% max down to <0.25px)
    peak_idx = max(range(len(series)), key=lambda k: series[k][2])
    rel_start = None
    for k in range(peak_idx, len(series) - 1):
        if series[k][2] >= max_d * 0.92 and series[k + 1][2] < max_d * 0.92:
            rel_start = k
            break
    if rel_start is not None:
        release = []
        for k in range(rel_start, len(series)):
            release.append(series[k])
            if series[k][2] < 0.25:
                break
        print("\n  [RELEASE — slide OUT]")
        t0 = release[0][1]
        for i, t, d in release:
            print(f"    dt={t - t0:6.1f}ms | depth={d:5.2f}px | norm={d / max_d:.3f}")
        pts = [((t - t0) / 1000.0, max(0.0, d / max_d)) for _, t, d in release]
        def rmse(fn):
            return math.sqrt(sum((fn(t) - y) ** 2 for t, y in pts) / len(pts))
        b1 = min((rmse(lambda t, tau=tau: math.exp(-t / tau)), tau) for tau in [i * 0.002 for i in range(5, 60)])
        b2 = min((rmse(lambda t, w=w: (1.0 + w * t) * math.exp(-w * t)), w) for w in [i * 0.5 for i in range(10, 120)])
        print(f"    Fit 1st-exp:       RMSE={b1[0]:.4f}  tau={b1[1]*1000:.1f}ms")
        print(f"    Fit 2nd-crit:      RMSE={b2[0]:.4f}  w={b2[1]:.1f} rad/s (k={b2[1]**2:.0f})")

    # 2. Sub-pixel shoulder bevel profile x(y) at FULL peak frame!
    peak_px = frames[peak_idx][1].load()
    y_start = max(0, yc - int(h * 0.08))
    y_end = min(h - 1, yc + int(h * 0.08))
    prof = []
    for y in range(y_start, y_end + 1, 2):
        d = subpixel_depth(peak_px, y)
        if d >= 0.15:
            prof.append((y, d))

    if not prof:
        return
    p_top = prof[0][0]
    p_bot = prof[-1][0]
    p_mid = (p_top + p_bot) / 2.0
    p_half = (p_bot - p_top) / 2.0
    p_max = max(d for _, d in prof)
    print(f"\n  [BEVEL SHAPE x(y) at peak frame {peak_idx}]")
    print(f"    top={p_top}px ({p_top/h:.4f}H), bot={p_bot}px ({p_bot/h:.4f}H), totalH={p_bot-p_top}px ({(p_bot-p_top)/h:.4f}H), halfH={p_half:.1f}px ({p_half/h:.4f}H)")
    print(f"    depth={p_max:.2f}px ({p_max/w:.4f}W)")

    # Print normalized bevel from edge (|y-mid|/halfH = 1.0 -> 0.0) in top shoulder
    top_pts = []
    for y, d in prof:
        if y <= p_mid:
            u = (p_mid - y) / p_half  # 0 at center, 1 at outer tip
            top_pts.append((u, min(1.0, d / p_max)))
    # Show every ~3rd point on the shoulder (where d/max < 0.99)
    print("    u(|y-c|/halfH) | normDepth | slope dx/dy")
    for k in range(0, len(top_pts), 2):
        u, nd = top_pts[k]
        if nd < 0.985 or k % 16 == 0:
            slope = 0.0
            if k + 1 < len(top_pts):
                du = abs(top_pts[k][0] - top_pts[k + 1][0]) * p_half
                dx = abs(top_pts[k][1] - top_pts[k + 1][1]) * p_max
                slope = dx / du if du > 0 else 0.0
            print(f"      u={u:.3f}       |  {nd:.3f}    |   {slope:.3f} px/px (≈{math.degrees(math.atan(slope)):.1f}°)")

    # Fit flatHalf fraction f for:
    # A) Quintic smootherstep: 1 - t^3(t(6t-15)+10)
    # B) Cubic smoothstep:     1 - t^2(3-2t)
    # C) Raised cosine:        0.5 + 0.5*cos(pi*t)
    # D) Superellipse (n):     (1 - u^n)^(1/n)
    # E) Rounded ramp (power): 1 - pow(t, p)
    def fit_shoulder(name, fn):
        best = (999.0, 0.0)
        for fi in range(0, 75):
            f = fi * 0.01
            def eval_u(u, f=f):
                if u <= f:
                    return 1.0
                if u >= 1.0:
                    return 0.0
                t = (u - f) / max(1.0 - f, 1e-4)
                return fn(t)
            err = math.sqrt(sum((eval_u(u) - nd) ** 2 for u, nd in top_pts) / len(top_pts))
            if err < best[0]:
                best = (err, f)
        print(f"    Fit {name:22s}: RMSE={best[0]:.4f}  flatFrac={best[1]:.2f} (shoulder={(1-best[1])*p_half:.1f}px = {(1-best[1])*p_half/h:.4f}H)")

    fit_shoulder("quintic smootherstep", lambda t: 1.0 - t**3 * (t * (t * 6.0 - 15.0) + 10.0))
    fit_shoulder("cubic smoothstep",     lambda t: 1.0 - t * t * (3.0 - 2.0 * t))
    fit_shoulder("raised cosine",        lambda t: 0.5 + 0.5 * math.cos(math.pi * t))
    fit_shoulder("cos^1.5",              lambda t: (0.5 + 0.5 * math.cos(math.pi * t)) ** 1.5)
    fit_shoulder("cos^0.8",              lambda t: (0.5 + 0.5 * math.cos(math.pi * t)) ** 0.8)
    # Also fit super-ellipse/tanh-like pure continuous curve with NO flat segment
    best_se = min(
        (math.sqrt(sum((max(0.0, 1.0 - u**n) ** (1.0 / n) - nd) ** 2 for u, nd in top_pts) / len(top_pts)), n)
        for n in [i * 0.25 for i in range(8, 36)]
    )
    print(f"    Fit {'superellipse':22s}: RMSE={best_se[0]:.4f}  n={best_se[1]:.2f}")
    # Also check symmetric cosine^p (no flat segment) or Gaussian-flat
    best_sg = min(
        (math.sqrt(sum((math.exp(-(u / s) ** p) - nd) ** 2 for u, nd in top_pts) / len(top_pts)), s, p)
        for s in [0.55 + i * 0.02 for i in range(20)]
        for p in [3.0, 3.5, 4.0, 5.0, 6.0, 8.0, 10.0]
    )
    print(f"    Fit {'super-Gaussian':22s}: RMSE={best_sg[0]:.4f}  sigma={best_sg[1]:.2f}, power={best_sg[2]:.1f}")

    # Measure REAL slope angle at mid-shoulder (nd ≈ 0.50)
    mid_idx = min(range(len(top_pts)), key=lambda k: abs(top_pts[k][1] - 0.5))
    lo = max(0, mid_idx - 2)
    hi = min(len(top_pts) - 1, mid_idx + 2)
    dy_px = abs(top_pts[lo][0] - top_pts[hi][0]) * p_half
    dx_px = abs(top_pts[lo][1] - top_pts[hi][1]) * p_max
    ang = math.degrees(math.atan2(dx_px, max(dy_px, 1e-4)))
    print(f"    REAL mid-shoulder angle (nd=0.5): {dx_px:.2f}px / {dy_px:.1f}px => {ang:.1f}° from vertical bezel!")


analyze_mask_timing_and_shape(rec / "0to100_20261231_082215.mp4", 0.300, "VOLUME UP")
analyze_mask_timing_and_shape(rec / "100to0_20261231_081615.mp4", 0.402, "VOLUME DOWN")
