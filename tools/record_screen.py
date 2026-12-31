"""
Minimal ADB screen recorder for capturing iOS volume HUD enter/retract animations.

Usage:
    uv run --project tools python tools/record_screen.py
    uv run --project tools python tools/record_screen.py wide_retract --duration 5
    uv run --project tools python tools/record_screen.py narrow_retract --duration 4

Optional flags:
    --duration 5          Recording length in seconds (default: 5, range: 1..180)
    --bit-rate 12000000   Video bitrate in bps (default: 12000000)
    --out recordings      Output directory (default: recordings)
    --no-prompt           Start recording immediately without waiting for Enter
    --serial <id>         Target a specific adb device serial
"""

from __future__ import annotations

import argparse
import datetime as dt
import subprocess
import sys
import time
from pathlib import Path


def run_adb(serial: str | None, *args: str, timeout: float = 20.0) -> subprocess.CompletedProcess[str]:
    cmd = ["adb"]
    if serial:
        cmd.extend(["-s", serial])
    cmd.extend(args)
    return subprocess.run(
        cmd,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
    )


def ensure_device(preferred_serial: str | None) -> str:
    res = run_adb(None, "devices")
    devices = [
        ln.split("\t")[0].strip()
        for ln in res.stdout.splitlines()[1:]
        if ln.strip() and "\tdevice" in ln
    ]
    if not devices:
        print("错误：未检测到已连接的 adb 设备。", file=sys.stderr)
        sys.exit(1)
    if preferred_serial:
        if preferred_serial not in devices:
            print(f"错误：未找到设备 {preferred_serial}，当前在线：{devices}", file=sys.stderr)
            sys.exit(1)
        serial = preferred_serial
    else:
        serial = devices[0]
    print(f"已连接设备：{serial}")
    return serial


def main() -> None:
    parser = argparse.ArgumentParser(description="Capture high-bitrate MP4 screen recording via adb")
    parser.add_argument("label", nargs="?", default="wide_retract", help="Output filename prefix label")
    parser.add_argument("--duration", type=int, default=5, help="Recording duration in seconds (default: 5)")
    parser.add_argument("--bit-rate", type=int, default=12_000_000, help="MP4 bitrate in bps (default: 12000000)")
    parser.add_argument("--out", type=Path, default=Path("recordings"), help="Output directory (default: recordings)")
    parser.add_argument("--no-prompt", action="store_true", help="Start recording immediately")
    parser.add_argument("--serial", default=None, help="Specific adb device serial")
    args = parser.parse_args()

    duration = max(1, min(180, args.duration))
    serial = ensure_device(args.serial)

    args.out.mkdir(parents=True, exist_ok=True)
    stamp = dt.datetime.now().strftime("%Y%m%d_%H%M%S")
    remote_mp4 = f"/sdcard/iui_rec_{args.label}_{stamp}.mp4"
    local_mp4 = args.out / f"{args.label}_{stamp}.mp4"

    if not args.no_prompt:
        input(f"\n准备就绪，将录制 {duration}s。\n请按回车开始录制，随后在手机上操作（例如单按音量键并等待宽药丸自动收回）...")

    adb_prefix = ["adb", *(["-s", serial] if serial else [])]
    print(f">>> 开始录屏（{duration}s，{args.bit_rate // 1_000_000} Mbps）...")
    proc = subprocess.Popen(
        [
            *adb_prefix,
            "shell",
            "screenrecord",
            "--time-limit",
            str(duration),
            "--bit-rate",
            str(args.bit_rate),
            remote_mp4,
        ],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )

    try:
        proc.wait(timeout=duration + 10)
    except KeyboardInterrupt:
        print("\n收到中断信号，正在结束录屏...")
        # Send SIGINT to screenrecord on device so the MP4 moov atom finalizes cleanly
        run_adb(serial, "shell", "pkill", "-2", "screenrecord")
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.terminate()
    except subprocess.TimeoutExpired:
        run_adb(serial, "shell", "pkill", "-2", "screenrecord")
        proc.kill()

    time.sleep(0.8)  # wait for MP4 moov atom flush
    pull = run_adb(serial, "pull", remote_mp4, str(local_mp4), timeout=30.0)
    run_adb(serial, "shell", "rm", "-f", remote_mp4)

    if pull.returncode != 0 or not local_mp4.exists():
        print(f"错误：拉取录屏失败：{pull.stderr.strip() or pull.stdout.strip()}", file=sys.stderr)
        sys.exit(1)

    print(f"录屏已保存：{local_mp4} ({local_mp4.stat().st_size:,} bytes)")


if __name__ == "__main__":
    main()
