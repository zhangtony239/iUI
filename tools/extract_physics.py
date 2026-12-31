"""Clean sub-pixel extractor for iOS fill curve, mask curve, and polymer overshoot."""

from __future__ import annotations

import pathlib
import av


def extract_clean(mp4_path: pathlib.Path, sample_x_frac: float) -> None:
    c = av.open(str(mp4_path))
    vstream = c.streams.video[0]
    w, h = vstream.codec_context.width, vstream.codec_context.height
    frames = []
    for f in c.decode(video=0):
        t_ms = float(f.time * 1000.0) if f.time is not None else 0.0
        frames.append((t_ms, f.to_image().convert("RGB")))
    c.close()

    print(f"\n=== {mp4_path.name} ({w}x{h}, {len(frames)} frames) ===")
    base_px = frames[0][1].load()
    sx = int(w * sample_x_frac)
    y0, y1 = int(h * 0.23), int(h * 0.47)

    # First print black mask attack & release timing (x=0..22)
    mask_events = []
    for i, (t, img) in enumerate(frames):
        px = img.load()
        # Sample near mask center y (0.30H for up, 0.402H for down)
        d_up = 0
        for x in range(22):
            if sum(px[x, int(h * 0.30)]) / 3 < 20 and sum(base_px[x, int(h * 0.30)]) / 3 - sum(px[x, int(h * 0.30)]) / 3 > 30:
                d_up += 1
            else:
                break
        d_dn = 0
        for x in range(22):
            if sum(px[x, int(h * 0.402)]) / 3 < 20 and sum(base_px[x, int(h * 0.402)]) / 3 - sum(px[x, int(h * 0.402)]) / 3 > 30:
                d_dn += 1
            else:
                break
        # Find bright fill top & bottom at sample_x_frac (for narrow/overshoot pill)
        bright = [y for y in range(y0, y1) if sum(px[sx, y]) / 3 > 215]
        # Track pill top edge specifically using any |diff| > 40 from baseline at sx
        diff_ys = [y for y in range(y0, y1) if abs(sum(px[sx, y]) / 3 - sum(base_px[sx, y]) / 3) > 35]
        p_top = diff_ys[0] / h if diff_ys else -1
        p_bot = diff_ys[-1] / h if diff_ys else -1
        b_top = bright[0] / h if bright else -1
        b_bot = bright[-1] / h if bright else -1
        mask_events.append((i, t, d_up, d_dn, p_top, p_bot, b_top, b_bot))

    # Print mask attack window
    print("  [Mask Up/Down + Pill Top/Bot + Bright Fill Top/Bot]")
    prev = None
    for i, t, du, dd, pt, pb, bt, bb in mask_events:
        if du == 0 and dd == 0 and bt < 0 and (i < 5 or i > len(mask_events) - 5):
            continue
        key = (du, dd, round(pt, 3), round(pb, 3), round(bt, 3))
        if key == prev:
            continue
        prev = key
        # Filter to interesting windows for readability
        if ("082215" in mp4_path.name and (35 <= i <= 265)) or \
           ("081615" in mp4_path.name and (34 <= i <= 268)) or \
           ("082027" in mp4_path.name and (42 <= i <= 205)):
            if i % 2 == 0 or du in range(1, 14) or dd in range(1, 14) or abs(bt - 0.27) < 0.03:
                print(f"    f={i:3d} t={t:6.1f}ms  mUp={du:2d}px mDn={dd:2d}px  pill=({pt:.4f}..{pb:.4f})  fillTop={bt:.4f} fillBot={bb:.4f}")


rec = pathlib.Path(r"c:\repos\iUI\recordings")
extract_clean(rec / "0to100_20261231_082215.mp4", 0.037)
extract_clean(rec / "100to0_20261231_081615.mp4", 0.037)
extract_clean(rec / "99to100_20261231_082027.mp4", 0.060)
