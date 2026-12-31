"""
Record real iOS volume HUD, key press timing, and haptic events inside iDroid
for pixel- and millisecond-accurate calibration of iUI.

Usage:
    uv run python tools/record_idroid_volume.py 0to100
    uv run python tools/record_idroid_volume.py 100to0
    uv run python tools/record_idroid_volume.py 99to100

Optional flags:
    --duration 6      Recording length in seconds (default: 6)
    --no-video        Skip screenrecord mp4 capture
    --out recordings  Output directory (default: recordings)
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import re
import subprocess
import sys
import threading
import time
from pathlib import Path


def run_adb(*args: str, timeout: float = 15.0) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["adb", *args],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
    )


def ensure_device() -> str:
    res = run_adb("devices")
    lines = [
        ln.strip()
        for ln in res.stdout.splitlines()[1:]
        if ln.strip() and "\tdevice" in ln
    ]
    if not lines:
        print("错误：未检测到已连接的 adb 设备。", file=sys.stderr)
        sys.exit(1)
    serial = lines[0].split("\t")[0]
    print(f"已连接设备：{serial}")
    return serial


def parse_vibrator_events(dumpsys_text: str) -> list[str]:
    events: list[str] = []
    in_recent = False
    for raw in dumpsys_text.splitlines():
        line = raw.strip()
        if line.startswith("Recent vibrations:"):
            in_recent = True
            continue
        if in_recent and line.startswith("VibratorControlService:"):
            break
        if in_recent and "|" in line and ("dev.idroid.panel" in line or "dev.iui.overlay" in line):
            events.append(line)
    return events


def parse_key_events(getevent_text: str) -> list[dict]:
    parsed: list[dict] = []
    pat = re.compile(
        r"\[\s*([0-9.]+)\]\s+(/dev/input/\S+):\s+EV_KEY\s+(KEY_VOLUMEUP|KEY_VOLUMEDOWN)\s+(DOWN|UP)"
    )
    for line in getevent_text.splitlines():
        m = pat.search(line)
        if m:
            parsed.append(
                {
                    "t": float(m.group(1)),
                    "dev": m.group(2),
                    "key": m.group(3),
                    "state": m.group(4),
                }
            )
    return parsed


def extract_idroid_timestamps_ms(lines: list[str]) -> list[int]:
    ts_list: list[int] = []
    pat = re.compile(r"(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3})")
    for ln in lines:
        if "dev.idroid.panel" not in ln:
            continue
        m = pat.search(ln)
        if not m:
            continue
        # Convert HH:MM:SS.mmm to ms within day
        hms = m.group(1).split()[1]
        hh, mm, sms = hms.split(":")
        ss, ms = sms.split(".")
        total_ms = ((int(hh) * 60 + int(mm)) * 60 + int(ss)) * 1000 + int(ms)
        ts_list.append(total_ms)
    return sorted(set(ts_list))


def main() -> None:
    parser = argparse.ArgumentParser(description="Capture iDroid volume + haptic telemetry")
    parser.add_argument("label", choices=["0to100", "100to0", "99to100"], nargs="?", default="0to100")
    parser.add_argument("--duration", type=float, default=None, help="Seconds to record (default: 6s, or 3s for 99to100)")
    parser.add_argument("--no-video", action="store_true", help="Skip MP4 screen recording")
    parser.add_argument("--dmesg", action="store_true", help="Also capture kernel dmesg lines (requires adb root on most ROMs)")
    parser.add_argument("--out", type=Path, default=Path("recordings"))
    args = parser.parse_args()
    if args.duration is None:
        args.duration = 3.0 if args.label == "99to100" else 6.0

    ensure_device()
    args.out.mkdir(parents=True, exist_ok=True)
    stamp = dt.datetime.now().strftime("%Y%m%d_%H%M%S")
    prefix = args.out / f"{args.label}_{stamp}"

    # Snapshot baseline vibrator history so we can isolate strictly new events
    before_vib = set(parse_vibrator_events(run_adb("shell", "dumpsys vibrator_manager").stdout))

    # Clear logcat for clean capture
    run_adb("logcat", "-c")

    hints = {
        "0to100": "按住音量+ 从 0 一路拉满到 100 再保持 ~0.5 秒",
        "100to0": "按住音量- 从 100 一路拉到 0（静音）再保持 ~0.5 秒",
        "99to100": "在次满格位置轻按一下音量+ 到满格 100（捕获那一下“咕咚”反馈）",
    }
    hint = hints[args.label]
    input(f"\n请确认 iDroid 在前台并处于起始音量。\n回车后将录制 {args.duration:.1f}s —— 请在开始后立即：{hint}\n按回车开始...")

    remote_mp4 = f"/sdcard/iui_cap_{args.label}_{stamp}.mp4"
    stop_flag = threading.Event()

    # 1. Physical key events (getevent -lt)
    key_chunks: list[str] = []
    key_proc = subprocess.Popen(
        ["adb", "shell", "getevent", "-lt"],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )

    def read_stream(proc: subprocess.Popen[str], bucket: list[str]) -> None:
        assert proc.stdout is not None
        for line in proc.stdout:
            bucket.append(line)
            if stop_flag.is_set():
                break

    key_thread = threading.Thread(target=read_stream, args=(key_proc, key_chunks), daemon=True)
    key_thread.start()

    # 2. Logcat capture (filtered to relevant tags + general lines mentioning haptic/vibrat/volume/audio)
    log_chunks: list[str] = []
    log_proc = subprocess.Popen(
        ["adb", "logcat", "-v", "threadtime"],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    log_thread = threading.Thread(target=read_stream, args=(log_proc, log_chunks), daemon=True)
    log_thread.start()

    # 0. Snapshot qcom-haptics sysfs calibration values (best-effort, read-only)
    haptics_sysfs_cmd = (
        "head -n 20 /sys/class/qcom-haptics/lra_frequency_hz "
        "/sys/class/qcom-haptics/mi_f0_check "
        "/sys/class/qcom-haptics/mi_vmax_ctrl "
        "/sys/class/qcom-haptics/mi_custom_vmax_ctrl "
        "/sys/class/qcom-haptics/primitive_duration "
        "/sys/class/qcom-haptics/lra_impedance 2>&1"
    )
    haptics_sysfs = run_adb("shell", haptics_sysfs_cmd).stdout
    sysfs_path = prefix.with_name(f"{prefix.name}_haptics_sysfs.txt")
    sysfs_path.write_text(haptics_sysfs, encoding="utf-8")

    # 3. Optional kernel dmesg stream for low-level qcom-haptics / richtap events
    dmesg_chunks: list[str] = []
    dmesg_proc: subprocess.Popen[str] | None = None
    if args.dmesg:
        dmesg_proc = subprocess.Popen(
            ["adb", "shell", "dmesg", "-w"],
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        dmesg_thread = threading.Thread(target=read_stream, args=(dmesg_proc, dmesg_chunks), daemon=True)
        dmesg_thread.start()

    # 4. Screen recording (optional)
    vid_proc: subprocess.Popen[str] | None = None
    if not args.no_video:
        vid_limit = max(3, int(round(args.duration)))
        vid_proc = subprocess.Popen(
            ["adb", "shell", "screenrecord", "--time-limit", str(vid_limit), "--bit-rate", "8000000", remote_mp4],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )

    print(f">>> 开始录制（{args.duration:.1f}s）... 现在请按住音量键！")
    start_wall = time.time()
    try:
        time.sleep(args.duration)
    finally:
        stop_flag.set()
        for p in (key_proc, log_proc, dmesg_proc):
            if p is None:
                continue
            try:
                p.terminate()
                p.wait(timeout=2)
            except Exception:
                p.kill()

    if vid_proc is not None:
        try:
            vid_proc.wait(timeout=5)
        except Exception:
            vid_proc.terminate()
        time.sleep(0.8)  # allow MP4 moov atom flush
        local_mp4 = prefix.with_suffix(".mp4")
        pull = run_adb("pull", remote_mp4, str(local_mp4), timeout=20.0)
        run_adb("shell", "rm", "-f", remote_mp4)
        if pull.returncode == 0 and local_mp4.exists():
            print(f"已拉取录屏：{local_mp4} ({local_mp4.stat().st_size} bytes)")
        else:
            print(f"警告：录屏拉取失败：{pull.stderr.strip()}")

    # Snapshot vibrator history right after recording
    after_vib_raw = run_adb("shell", "dumpsys vibrator_manager").stdout
    after_vib = parse_vibrator_events(after_vib_raw)
    new_vib = [ln for ln in after_vib if ln not in before_vib]

    # Save raw artifacts
    vib_full_path = prefix.with_name(f"{prefix.name}_vibrator_new.txt")
    vib_full_path.write_text("\n".join(new_vib) + "\n", encoding="utf-8")

    vib_dump_path = prefix.with_name(f"{prefix.name}_vibrator_dump.txt")
    vib_dump_path.write_text(after_vib_raw, encoding="utf-8")

    key_raw_path = prefix.with_name(f"{prefix.name}_keys_raw.txt")
    key_raw_path.write_text("".join(key_chunks), encoding="utf-8")

    # Filter logcat for relevant lines so files stay compact and readable
    pat_log = re.compile(
        r"vibrat|haptic|dynamic|richtap|qcom-hap|audio|volume|idroid|input",
        re.IGNORECASE,
    )
    filtered_logs = [ln for ln in log_chunks if pat_log.search(ln)]
    log_path = prefix.with_name(f"{prefix.name}_logcat_filtered.txt")
    log_path.write_text("".join(filtered_logs), encoding="utf-8")

    dmesg_path_str: str | None = None
    if args.dmesg:
        pat_dm = re.compile(r"haptic|vibrat|qcom|lra|richtap|vmax|f0|awinic", re.IGNORECASE)
        filtered_dm = [ln for ln in dmesg_chunks if pat_dm.search(ln)]
        dm_path = prefix.with_name(f"{prefix.name}_dmesg_haptics.txt")
        dm_path.write_text("".join(filtered_dm), encoding="utf-8")
        dmesg_path_str = str(dm_path)

    key_events = parse_key_events("".join(key_chunks))
    vib_ts = extract_idroid_timestamps_ms(new_vib)
    vib_dts = [vib_ts[i + 1] - vib_ts[i] for i in range(len(vib_ts) - 1)]

    # Key hold duration if captured
    key_summary = {}
    if key_events:
        downs = [e for e in key_events if e["state"] == "DOWN"]
        ups = [e for e in key_events if e["state"] == "UP"]
        key_summary = {
            "events": key_events,
            "hold_ms": round((ups[-1]["t"] - downs[0]["t"]) * 1000, 1) if downs and ups else None,
        }

    summary = {
        "label": args.label,
        "recorded_at": dt.datetime.fromtimestamp(start_wall).isoformat(),
        "duration_s": args.duration,
        "new_vibrator_event_count": len(new_vib),
        "idroid_tick_count": len(vib_ts),
        "idroid_tick_intervals_ms": vib_dts,
        "idroid_tick_mean_ms": round(sum(vib_dts) / len(vib_dts), 2) if vib_dts else None,
        "key_summary": key_summary,
        "files": {
            "vibrator_new": str(vib_full_path),
            "vibrator_dump": str(vib_dump_path),
            "keys_raw": str(key_raw_path),
            "logcat_filtered": str(log_path),
            "haptics_sysfs": str(sysfs_path),
            "dmesg_haptics": dmesg_path_str,
            "video": str(prefix.with_suffix(".mp4")) if not args.no_video else None,
        },
    }
    summary_path = prefix.with_name(f"{prefix.name}_summary.json")
    summary_path.write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")

    print("\n=== 录制完成 ===")
    print(f"新增震动事件数：{len(new_vib)}（iDroid 时间戳：{len(vib_ts)} 条）")
    if vib_dts:
        print(f"iDroid 震动间隔(ms)：{vib_dts}")
        print(f"平均间隔：{summary['idroid_tick_mean_ms']} ms")
    if key_summary.get("hold_ms") is not None:
        print(f"物理按键持续：{key_summary['hold_ms']} ms")
    print(f"汇总文件：{summary_path}")


if __name__ == "__main__":
    main()
