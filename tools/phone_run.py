#!/usr/bin/env python3
"""
Tests the tuner on a phone: plays measured corpus notes over the laptop's speakers to the
NeckScape debug build, and scores what the app read and what its microphone heard.

  make  CORPUS NAME   picks notes from CORPUS/prepared (tools/tuner_corpus.py) and writes
                      CORPUS/runs/NAME/play.wav: a sync chirp, each note with a gap of
                      silence before it, and a chirp at the end.
  play  CORPUS NAME   with the tuner open in the debug build on a phone over adb: starts the
                      app's recording (AndroidTunerLog), plays play.wav, pulls the recording
                      and the app's log of every reading, then runs `cut`.
  cut   CORPUS NAME   lines the recording up with play.wav by the chirps and writes
                      CORPUS/runs/NAME/prepared like the corpus's own: each note as the phone
                      heard it, its measured pitch, and live.tsv, what the app showed meanwhile.

Then score it with the corpus test, which sees played.txt and scores two ways: `as-heard`
replays each recorded note through the tracker set for its own instrument, and `live` takes
the app's own readings (set for whatever instrument the tuner showed):

  ./gradlew :app:testDebugUnitTest --tests '*CorpusTest*' --rerun -Pneckscape.corpus=CORPUS/runs/NAME

The laptop's speakers barely play below 150 Hz, so the low notes reach the phone without
their fundamental: still a test of hearing a note from its upper partials, not of a real bass.

Run with the corpus's venv (numpy, scipy), adb and PipeWire's pw-play:
  CORPUS/.venv/bin/python -I tools/phone_run.py make CORPUS NAME --per-group 30
  CORPUS/.venv/bin/python -I tools/phone_run.py play CORPUS NAME --system-volume 1.0
"""

import argparse
import csv
import os
import shutil
import subprocess
import sys
import time
import wave
from pathlib import Path

import numpy as np
from scipy import signal

SR = 44100
PACKAGE = "com.crsnow.neckscape.debug"
TAG = "NeckScapeTuner"
CHIRP_SECONDS = 0.4
# Room noise kept before each note when it's cut from the recording: the tracker starts on it.
LEAD = 1.0
FADE = 0.1


def adb_path():
    for p in (os.environ.get("ADB"), shutil.which("adb"), str(Path.home() / "Android/Sdk/platform-tools/adb")):
        if p and Path(p).exists():
            return p
    sys.exit("adb not found: put it on the PATH or set ADB")


def adb(serial, *args, **kw):
    cmd = [adb_path()] + (["-s", serial] if serial else []) + list(args)
    return subprocess.run(cmd, check=True, capture_output=True, **kw).stdout


def chirp():
    t = np.arange(int(CHIRP_SECONDS * SR)) / SR
    return (0.5 * signal.chirp(t, 800, CHIRP_SECONDS, 3000) * signal.windows.tukey(len(t), 0.2)).astype(np.float32)


def read_tsv(path):
    with open(path, newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def write_tsv(path, rows, columns):
    with open(path, "w", newline="") as f:
        w = csv.DictWriter(f, columns, delimiter="\t", extrasaction="ignore", lineterminator="\n")
        w.writeheader()
        w.writerows(rows)


def read_keys(path):
    return dict(line.rstrip("\n").split("=", 1) for line in open(path) if "=" in line)


def loudest_dbfs(x, w=2205):
    if len(x) < w:
        return -240.0
    e = np.convolve(x.astype(float) ** 2, np.ones(w) / w, "valid")
    return 10 * np.log10(e.max() + 1e-24)


# ---------------------------------------------------------------- make

def matches(row, wanted):
    if not wanted:
        return True
    names = {row["instrument"], row["source"], f'{row["source"]}.{row["instrument"]}'}
    return bool(names & wanted)


def make(corpus, name, args):
    prepared = corpus / "prepared"
    rows = read_tsv(prepared / "manifest.tsv")
    wanted = set(args.groups.split(",")) if args.groups else set()
    rows = [r for r in rows if matches(r, wanted) and (args.split == "all" or r["split"] == args.split)]
    picked = []
    groups = {}
    for r in rows:
        groups.setdefault((r["source"], r["instrument"]), []).append(r)
    for key in sorted(groups):
        g = sorted(groups[key], key=lambda r: float(r["ref_hz"]))
        n = min(args.per_group, len(g))
        # Evenly through each instrument's range, low to high.
        picked += [g[int((k + 0.5) * len(g) / n)] for k in range(n)]
    rng = np.random.default_rng(args.seed)
    rng.shuffle(picked)

    out = corpus / "runs" / name
    out.mkdir(parents=True, exist_ok=True)
    c = chirp()
    parts = [np.zeros(int(0.5 * SR), np.float32)]
    at = len(parts[0])
    chirp1 = at
    parts.append(c)
    at += len(c)
    playlist = []
    for r in picked:
        x = np.fromfile(prepared / "notes" / f'{r["id"]}.f32', "<f4")
        onset = float(r["onset_s"])
        x = x[: int((onset + args.seconds) * SR)].copy()
        fade = int(FADE * SR)
        x[-fade:] *= np.linspace(1, 0, fade, dtype=np.float32)
        # The note's loudest 50 ms at TARGET dBFS, but no peak over -0.5 dBFS.
        gain_db = min(args.level - loudest_dbfs(x), -0.5 - 20 * np.log10(np.abs(x).max() + 1e-12))
        x *= np.float32(10 ** (gain_db / 20))
        gap = np.zeros(int(args.gap * SR), np.float32)
        parts += [gap, x]
        at += len(gap)
        playlist.append({"id": r["id"], "clip_start": at, "onset_sample": at + int(round(onset * SR)),
                         "seconds": args.seconds, "gain_db": f"{gain_db:.1f}"})
        at += len(x)
    tail = np.zeros(int(1.0 * SR), np.float32)
    parts.append(tail)
    at += len(tail)
    chirp2 = at
    parts += [c, np.zeros(int(0.5 * SR), np.float32)]
    y = np.concatenate(parts)
    with wave.open(str(out / "play.wav"), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes((np.clip(y, -1, 1) * 32767).astype("<i2").tobytes())
    write_tsv(out / "playlist.tsv", playlist, ["id", "clip_start", "onset_sample", "seconds", "gain_db"])
    with open(out / "run.txt", "w") as f:
        f.write(f"rate={SR}\nchirp1={chirp1}\nchirp2={chirp2}\nseconds={args.seconds}\ngap={args.gap}\n"
                f"level={args.level}\nnotes={len(playlist)}\n")
    counts = {}
    for r in picked:
        counts[f'{r["source"]} {r["instrument"]}'] = counts.get(f'{r["source"]} {r["instrument"]}', 0) + 1
    print(f"{out}/play.wav: {len(playlist)} notes, {len(y) / SR / 60:.1f} min")
    for k in sorted(counts):
        print(f"  {k:20s} {counts[k]}")


# ---------------------------------------------------------------- play

def last_log_age(serial):
    """Seconds since the app last logged a reading, or None."""
    out = adb(serial, "logcat", "-d", "-v", "epoch", "-t", "3", "-s", f"{TAG}:I").decode()
    stamps = [float(line.split()[0]) for line in out.splitlines() if line.strip() and line.split()[0][0].isdigit()]
    if not stamps:
        return None
    now = float(adb(serial, "shell", "date", "+%s.%N").decode().strip())
    return now - stamps[-1]


def wait_for(log, word, timeout):
    end = time.time() + timeout
    while time.time() < end:
        if log.exists() and any(line.split("\t")[0] == word for line in log.read_text().splitlines()):
            return True
        time.sleep(0.2)
    return False


def play(corpus, name, args):
    out = corpus / "runs" / name
    if not (out / "play.wav").exists():
        sys.exit(f"no {out}/play.wav: run `make` first")
    serial = args.serial
    focus = adb(serial, "shell", "dumpsys", "window").decode()
    focus = next((line for line in focus.splitlines() if "mCurrentFocus" in line), "")
    if f"{PACKAGE}/" not in focus:
        sys.exit(f"NeckScape's debug build isn't on screen ({focus.strip()}): open its tuner first")
    age = last_log_age(serial)
    if age is None or age > 2:
        sys.exit("the tuner isn't listening: open it in NeckScape's debug build first")

    volume_before = None
    if args.system_volume is not None:
        volume_before = subprocess.run(["wpctl", "get-volume", "@DEFAULT_AUDIO_SINK@"], capture_output=True, text=True).stdout.split()[1]
        subprocess.run(["wpctl", "set-volume", "@DEFAULT_AUDIO_SINK@", str(args.system_volume)], check=True)
    log_path = out / "log.txt"
    logcat = subprocess.Popen([adb_path()] + (["-s", serial] if serial else []) + ["logcat", "-v", "raw", "-T", "1", "-s", f"{TAG}:I"],
                              stdout=open(log_path, "w"), stderr=subprocess.DEVNULL)
    try:
        adb(serial, "shell", "run-as", PACKAGE, "touch", "files/record-mic")
        if not wait_for(log_path, "rec", 4):
            sys.exit("the app didn't start recording (is it the debug build, with the tuner open?)")
        print(f"playing {out}/play.wav …", flush=True)
        subprocess.run(["pw-play", "--volume", str(args.volume), str(out / "play.wav")], check=True)
        time.sleep(0.5)
    finally:
        adb(serial, "shell", "run-as", PACKAGE, "rm", "-f", "files/record-mic")
        wait_for(log_path, "recstop", 4)
        logcat.terminate()
        if volume_before is not None:
            subprocess.run(["wpctl", "set-volume", "@DEFAULT_AUDIO_SINK@", volume_before], check=True)
    with open(out / "mic.f32", "wb") as f:
        subprocess.run([adb_path()] + (["-s", serial] if serial else []) + ["exec-out", "run-as", PACKAGE, "cat", "files/mic.f32"],
                       stdout=f, check=True)
    adb(serial, "shell", "run-as", PACKAGE, "rm", "-f", "files/mic.f32")
    print(f"recorded {(out / 'mic.f32').stat().st_size / 4 / SR / 60:.1f} min")
    cut(corpus, name, args)


# ---------------------------------------------------------------- cut

def find(x, c, around, radius):
    """Where chirp [c] starts in [x], searching [radius] samples either side of [around]; and how clearly."""
    lo = max(0, around - radius)
    hi = min(len(x), around + radius + len(c))
    seg = x[lo:hi].astype(float)
    r = np.abs(signal.fftconvolve(seg, c[::-1].astype(float), "valid"))
    k = int(np.argmax(r))
    clarity = r[k] / (np.median(r) + 1e-12)
    return lo + k, clarity


def cut(corpus, name, args=None):
    out = corpus / "runs" / name
    run = read_keys(out / "run.txt")
    playlist = read_tsv(out / "playlist.tsv")
    manifest = {r["id"]: r for r in read_tsv(corpus / "prepared" / "manifest.tsv")}
    contours = {r["id"]: r for r in read_tsv(corpus / "prepared" / "contours.tsv")}
    lines = [line.split("\t") for line in (out / "log.txt").read_text().splitlines()]
    rec = next((f for f in lines if f[0] == "rec"), None)
    if rec is None:
        sys.exit("no recording in log.txt")
    rec_start, rate, app_lowest, instrument = int(rec[1]), int(rec[2]), float(rec[3]), rec[4]
    started = lines.index(rec)
    frames = []
    for f in lines[started + 1:]:
        if f[0] in ("recstop", "stop", "start", "rec"):
            break
        if f[0] == "f":
            frames.append((int(f[1]) - rec_start, float(f[6]) if f[6] else None, f[8] if len(f) > 8 else ""))
    x = np.fromfile(out / "mic.f32", "<f4")
    c = chirp()
    c1p, c2p = int(run["chirp1"]), int(run["chirp2"])
    c1, clear1 = find(x, c, 0, int(10 * SR))
    c2, clear2 = find(x, c, c1 + c2p - c1p, int(0.5 * SR))
    ratio = (c2 - c1) / (c2p - c1p)
    print(f"chirps at {c1 / SR:.3f} s and {c2 / SR:.3f} s (clarity {clear1:.0f}, {clear2:.0f}); "
          f"phone clock {1e6 * (ratio - 1):+.0f} ppm against the laptop's")
    if min(clear1, clear2) < 8:
        print("warning: a chirp was hard to find: is the phone near the speakers?")

    prepared = out / "prepared"
    (prepared / "notes").mkdir(parents=True, exist_ok=True)
    rows, cons, live = [], [], []
    room, arrived = [], []
    for p in playlist:
        m = dict(manifest[p["id"]])
        con = contours[p["id"]]
        onset_old = float(m["onset_s"])
        seconds = float(p["seconds"])
        q = c1 + (int(p["onset_sample"]) - c1p) * ratio
        a = int(round(q - LEAD * SR))
        b = int(round(q + seconds * SR))
        if a < 0 or b > len(x):
            continue
        clip = x[a:b]
        clip.tofile(prepared / "notes" / f'{p["id"]}.f32')
        room.append(10 * np.log10(np.mean(clip[: int(0.8 * SR)].astype(float) ** 2) + 1e-24) + 3.01)
        arrived.append(loudest_dbfs(clip[int(LEAD * SR):]) + 3.01)
        shift = LEAD - onset_old
        # The phone's clock runs at its own rate: a pitch measured on the laptop's samples is 1/ratio as many Hz on the phone's.
        m["onset_s"] = f"{LEAD:.4f}"
        m["ref_hz"] = f'{float(m["ref_hz"]) / ratio:.5f}'
        m["steady_from_s"] = f'{float(m["steady_from_s"]) + shift:.3f}'
        m["steady_to_s"] = f'{min(float(m["steady_to_s"]), onset_old + seconds - FADE) + shift:.3f}'
        m["peak_dbfs"] = f"{arrived[-1]:.1f}"
        rows.append(m)
        t0, dt = float(con["t0"]), float(con["dt"])
        hz = [float(v) for v in con["hz"].split(",")]
        hz = ["nan" if (np.isnan(v) or t0 + k * dt > onset_old + seconds - FADE) else f"{v / ratio:.4f}" for k, v in enumerate(hz)]
        cons.append({"id": p["id"], "t0": f"{t0 + shift:.4f}", "dt": con["dt"], "hz": ",".join(hz)})
        for s, shown, sure in frames:
            if a <= s <= b:
                live.append({"id": p["id"], "t": f"{(s - a) / rate:.4f}", "hz": f"{shown:.4f}" if shown else "", "sure": sure})
    columns = list(next(iter(manifest.values())).keys())
    write_tsv(prepared / "manifest.tsv", rows, columns)
    write_tsv(prepared / "contours.tsv", cons, ["id", "t0", "dt", "hz"])
    write_tsv(prepared / "live.tsv", live, ["id", "t", "hz", "sure"])
    with open(prepared / "played.txt", "w") as f:
        f.write(f"app_lowest_hz={app_lowest}\napp_instrument={instrument}\ndrift_ppm={1e6 * (ratio - 1):.1f}\n"
                f"room_dbfs={np.median(room):.1f}\nnote_loudest_dbfs={np.median(arrived):.1f}\n")
    print(f"{len(rows)} notes cut to {prepared}; the app was set for {instrument} (lowest {app_lowest:.2f} Hz)")
    print(f"at the phone: room {np.median(room):.1f} dBFS, each note's loudest 50 ms {np.median(arrived):.1f} dBFS "
          f"(median; {np.percentile(arrived, 10):.1f} to {np.percentile(arrived, 90):.1f})")
    print(f"score: ./gradlew :app:testDebugUnitTest --tests '*CorpusTest*' --rerun -Pneckscape.corpus={out}")


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    sub = ap.add_subparsers(dest="step", required=True)
    for step in ("make", "play", "cut"):
        p = sub.add_parser(step)
        p.add_argument("corpus")
        p.add_argument("name")
        if step == "make":
            p.add_argument("--per-group", type=int, default=30, help="notes from each source's instrument")
            p.add_argument("--groups", help="only these: instrument, source or source.instrument, comma-separated")
            p.add_argument("--split", default="all", choices=["all", "dev", "check"])
            p.add_argument("--seconds", type=float, default=3.0, help="of each note, from its pluck")
            p.add_argument("--gap", type=float, default=1.0, help="silence before each note")
            p.add_argument("--level", type=float, default=-12.0, help="each note's loudest 50 ms, dBFS")
            p.add_argument("--seed", type=int, default=1)
        if step == "play":
            p.add_argument("--serial", help="the phone's adb serial, if more than one is connected")
            p.add_argument("--volume", type=float, default=0.9, help="pw-play's volume")
            p.add_argument("--system-volume", type=float, help="set the speakers to this for the run (put back after)")
    args = ap.parse_args()
    corpus = Path(args.corpus).expanduser()
    {"make": make, "play": play, "cut": cut}[args.step](corpus, args.name, args)


if __name__ == "__main__":
    main()
