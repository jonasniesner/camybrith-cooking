#!/usr/bin/env python3
"""Readable timeline of a Camybrith Cooking session file (SessionRecorder JSONL).

    adb pull /sdcard/Android/data/app.toque/files/sessions/2026-12-08.jsonl
    python3 outils/session-report.py 2026-12-08.jsonl [--from 18:30] [--to 20:00] [--temps]

Prints screens, taps, knob turns, commands sent to the base and its replies, machine events and
recipe markers; with --temps also one line per 10 s of bowl temperature/speed/heater while recording.
"""
import argparse
import json
from datetime import datetime


def hhmm(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000).strftime("%H:%M:%S")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("file")
    ap.add_argument("--from", dest="start", default="00:00")
    ap.add_argument("--to", dest="end", default="23:59:59")
    ap.add_argument("--temps", action="store_true")
    args = ap.parse_args()
    state: dict = {}
    last_temp_line = 0
    for raw in open(args.file, encoding="utf-8"):
        try:
            e = json.loads(raw)
        except json.JSONDecodeError:
            continue
        t = e.get("t", 0)
        ts = hhmm(t)
        k = e.get("k")
        if k == "s":
            state.update({x: y for x, y in e.items() if x not in ("t", "k", "full")})
        if not (args.start <= ts <= args.end):
            continue
        if k == "s":
            if args.temps and t - last_temp_line >= 10_000:
                last_temp_line = t
                print(f"{ts}   . {state.get('actualTempC')}°C (soll {state.get('targetTempC')}) "
                      f"stufe {state.get('speedLevel')} rpm {state.get('rpm')} heizung {'an' if state.get('heaterOn') else 'aus'} "
                      f"{state.get('weightG')} g {state.get('jobState') or ''} {round(state.get('elapsedMs', 0) / 1000)}s/{round(state.get('totalMs', 0) / 1000)}s")
            continue
        detail = {x: y for x, y in e.items() if x not in ("t", "k")}
        if k == "cmd" and isinstance(detail.get("args"), dict):
            detail["args"].pop("lang", None)
            detail["args"].pop("config", None)
        print(f"{ts} {k:12} {json.dumps(detail, ensure_ascii=False)}")


if __name__ == "__main__":
    main()
