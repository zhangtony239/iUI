"""Frame-by-frame analyzer for iDroid volume HUD recordings."""

from __future__ import annotations

import pathlib
import av


def analyze_video(mp4_path: pathlib.Path) -> None:
    container = av.open(str(mp4_path))
    stream = container.streams.video[0]
    w, h = stream.width, stream.height
    print(f"\n================ {mp4_path.name} ({w}x{h}) ================")

    # Reference baseline frame (very first frame before user touches volume)
    frames = []
    for frame in container.decode(video=0):
        t_ms = float(frame.time * 1000.0) if frame.time is not None else len(frames) * (1000.0 / 60.0)
        img = frame.to_image().convert("RGB")
        frames.append((t_ms, img))
    container.close()

    if not frames:
        print("  (no frames)")
        return
    dur_ms = frames[-1][0] - frames[0][0]
    avg_fps = (len(frames) - 1) / (dur_ms / 1000.0) if dur_ms > 0 else 0
    print(f"  frames={len(frames)}, dur={dur_ms:.1f}ms, avg_fps={avg_fps:.2f}")

    # Pick quietest baseline frame (frame 0)
    base_px = frames[0][1].load()

    # Scan left 16% of width, y in [0.22*H, 0.48*H]
    x_scan_end = int(w * 0.16)
    y_scan_start = int(h * 0.22)
    y_scan_end = int(h * 0.48)
    mask_x_end = int(w * 0.025)

    active_rows = []
    for idx, (t_ms, img) in enumerate(frames):
        px = img.load()
        # 1. Measure black recessed mask depth at x=0..mask_x_end
        mask_ys = []
        max_mask_d = 0
        for y in range(y_scan_start, y_scan_end, 2):
            d = 0
            for x in range(0, mask_x_end):
                r, g, b = px[x, y]
                br, bg, bb = base_px[x, y]
                lum = (r + g + b) / 3
                blum = (br + bg + bb) / 3
                if lum < 22 and (blum - lum) > 35:
                    d += 1
                else:
                    break
            if d >= 2:
                mask_ys.append(y)
                if d > max_mask_d:
                    max_mask_d = d

        # 2. Detect pill bounding box via diff from baseline at x in [mask_x_end-4 .. x_scan_end]
        pill_x_start = int(w * 0.018)
        xs = []
        ys = []
        bright_ys = []
        # Count per-row active pixels
        row_bounds = []
        for y in range(y_scan_start, y_scan_end, 2):
            r_xs = []
            bright_cnt = 0
            for x in range(pill_x_start, x_scan_end, 2):
                r, g, b = px[x, y]
                br, bg, bb = base_px[x, y]
                diff = abs(r - br) + abs(g - bg) + abs(b - bb)
                if diff > 55:
                    r_xs.append(x)
                    if (r + g + b) / 3 > 195:
                        bright_cnt += 1
            if len(r_xs) >= 2:
                row_bounds.append((y, min(r_xs), max(r_xs), bright_cnt, len(r_xs)))

        if not row_bounds and max_mask_d == 0:
            continue

        if row_bounds:
            # Find widest consistent contiguous vertical span
            p_top = row_bounds[0][0]
            p_bot = row_bounds[-1][0]
            widths = [rb[2] - rb[1] + 2 for rb in row_bounds]
            mid_widths = sorted(widths)
            med_w = mid_widths[len(mid_widths) // 2]
            # Use central rows to measure pill left/right/center
            c_rows = [rb for rb in row_bounds if (rb[2] - rb[1] + 2) >= med_w * 0.8]
            p_left = sum(rb[1] for rb in c_rows) / len(c_rows)
            p_right = sum(rb[2] for rb in c_rows) / len(c_rows)
            p_cx = (p_left + p_right) / 2
            p_w = p_right - p_left + 2
            p_h = p_bot - p_top + 2

            # Estimate bright fill ratio from top-most bright row to bottom of pill
            b_rows = [rb[0] for rb in row_bounds if rb[3] >= max(1, rb[4] * 0.45)]
            if b_rows:
                fill_top = min(b_rows)
                fill_ratio = max(0.0, min(1.0, (p_bot - fill_top) / max(1.0, p_h)))
            else:
                fill_ratio = 0.0
        else:
            p_top = p_bot = p_left = p_right = p_cx = p_w = p_h = 0.0
            fill_ratio = 0.0

        m_cy = (min(mask_ys) + max(mask_ys)) / 2 if mask_ys else -1
        m_h = (max(mask_ys) - min(mask_ys) + 2) if mask_ys else 0
        active_rows.append(
            (idx, t_ms, p_left / w, p_cx / w, p_w / w, p_top / h, p_bot / h, p_h / h, fill_ratio, max_mask_d / w, m_cy / h, m_h / h)
        )

    print(f"  active frames: {len(active_rows)}")
    # Print compact sample focusing on transitions (print every frame when active < 95, else thin steady idle)
    print("  idx |   t_ms | leftW  | ctrXW  | widthW | topH   | botH   | hgtH   | fill  | maskD | maskCY | maskH")
    prev_sig = None
    printed = 0
    for row in active_rows:
        idx, t_ms, pl, pcx, pw, pt, pb, ph, fill, md, mcy, mh = row
        sig = (round(pw, 3), round(pt, 3), round(pb, 3), round(fill, 2), round(md, 3))
        if sig == prev_sig and printed > 0:
            continue
        prev_sig = sig
        print(
            f"  {idx:3d} | {t_ms:6.1f} | {pl:.4f} | {pcx:.4f} | {pw:.4f} | {pt:.4f} | {pb:.4f} | {ph:.4f} | {fill:.3f} | {md:.3f} | {mcy:+.3f} | {mh:.3f}"
        )
        printed += 1
        if printed >= 110:
            print("  ... (truncated)")
            break


def main() -> None:
    rec = pathlib.Path(r"c:\repos\iUI\recordings")
    targets = [
        "0to100_20261231_082121.mp4",
        "0to100_20261231_082215.mp4",
        "100to0_20261231_081615.mp4",
        "99to100_20261231_082027.mp4",
    ]
    for name in targets:
        p = rec / name
        if p.exists():
            analyze_video(p)


if __name__ == "__main__":
    main()
