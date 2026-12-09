#!/usr/bin/env python3
"""
Builds the tuner's test corpus: real plucked notes, each with its pitch measured.

Reads the downloads under CORPUS/raw (see the README's "Tuner corpus" section), splits
them into single notes, measures each note's actual pitch, and writes CORPUS/prepared:

  notes/<id>.f32   the note, mono float32 little-endian at 44.1 kHz, from PREROLL before
                   the pluck to at most NOTE_SECONDS after it
  manifest.tsv     one row per note: its source, label and measured pitch
  contours.tsv     each note's measured pitch over time, every CONTOUR_HOP seconds
  report.txt       what was measured, relabelled or dropped, and why

The labels that come with the recordings only name the note, and players aren't exactly
in tune, so every note is measured here, in two independent ways:

- phase: each partial is mixed down to near 0 Hz, low-passed, and its frequency read
  from how fast its phase turns (a least-squares slope over the steady part). This is
  the reference, and the same method run over short windows gives the pitch contour.
- fft:   a long Hann-windowed FFT of the steady part, zero-padded 8x, with parabolic
  peak interpolation. Only a cross-check: a note whose two answers differ by more
  than CROSS_CHECK_CENTS is dropped as unmeasurable.

Both fit the stiff-string series f_h = h f0 sqrt(1 + B h^2) by weighted least squares,
so the pitch is f0, the same quantity the app's tuner reports.

Run with the corpus's own venv (numpy, scipy) and ffmpeg on the PATH:
  CORPUS/.venv/bin/python -I tools/tuner_corpus.py CORPUS
"""

import hashlib
import multiprocessing
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

import numpy as np
from scipy import signal

SR = 44100
PREROLL = 0.3
NOTE_SECONDS = 5.0
CONTOUR_HOP = 0.01
CROSS_CHECK_CENTS = 3.0
MAX_HZ = 12000.0

NOTE_NAMES = {"C": 0, "D": 2, "E": 4, "F": 5, "G": 7, "A": 9, "B": 11}
# Lowest open string of the instrument the tuner would be set to.
LOWEST = {"guitar": 40, "bass": 28, "doublebass": 28, "cello": 36, "viola": 48, "violin": 55}


def midi_hz(m):
    return 440.0 * 2 ** ((m - 69) / 12)


def hz_midi(f):
    return 69 + 12 * np.log2(f / 440.0)


def cents(a, b):
    return 1200 * np.log2(a / b)


def parse_note(s):
    """'Bb4' -> 70, 'C#3' -> 49."""
    m = re.fullmatch(r"([A-G])(b|#)?(-?\d)", s)
    if not m:
        raise ValueError(s)
    n = NOTE_NAMES[m.group(1)] + {"b": -1, "#": 1, None: 0}[m.group(2)]
    return 12 * (int(m.group(3)) + 1) + n


def decode(src):
    """Mono float64 at SR from a path or bytes, mixing channels down."""
    args = ["ffmpeg", "-v", "error", "-i", "pipe:0" if isinstance(src, bytes) else str(src),
            "-ac", "1", "-ar", str(SR), "-f", "f32le", "-"]
    out = subprocess.run(args, input=src if isinstance(src, bytes) else None,
                         capture_output=True, check=True).stdout
    return np.frombuffer(out, dtype="<f4").astype(np.float64)


def envelope_db(x, hop):
    n = len(x) // hop
    if n == 0:
        return np.array([-200.0])
    return 20 * np.log10(np.sqrt((x[: n * hop].reshape(n, hop) ** 2).mean(1)) + 1e-12)


# ---------------------------------------------------------------- onsets

ENV_HOP = 220  # 5 ms
FLUX_N, FLUX_HOP = 2048, 441
ONSET_STRENGTH = 15.0
ONSET_GAP = 0.8


def onsets(x):
    """
    Sample indices of plucks, by spectral flux: the summed rise of the log spectrum from one
    10 ms frame to the next, which a pluck makes across the whole band even while the last
    note rings, and a beat or a creak doesn't. A peak counts if it's ONSET_STRENGTH times the
    median rise, at least ONSET_GAP after a stronger one.
    """
    if len(x) < 2 * FLUX_N:
        return []
    frames = 1 + (len(x) - FLUX_N) // FLUX_HOP
    window = np.hanning(FLUX_N)
    f = np.fft.rfftfreq(FLUX_N, 1 / SR)
    band = (f >= 30) & (f <= 6000)
    logs = np.empty((frames, band.sum()))
    for start in range(0, frames, 512):
        idx = np.arange(FLUX_N)[None, :] + FLUX_HOP * np.arange(start, min(frames, start + 512))[:, None]
        logs[start : start + len(idx)] = np.abs(np.fft.rfft(x[idx] * window, axis=1))[:, band]
    logs = np.log1p(1000 * logs / (logs.max() + 1e-12))
    flux = np.concatenate(([0.0], np.maximum(0, np.diff(logs, axis=0)).sum(1)))
    typical = np.median(flux[flux > 0]) if (flux > 0).any() else 1.0
    gap = int(ONSET_GAP * SR / FLUX_HOP)
    picks = []
    for k in np.argsort(-flux):
        if flux[k] < ONSET_STRENGTH * typical:
            break
        if all(abs(k - p) >= gap for p in picks):
            picks.append(k)
    # Each to the start of its rise: the first 5 ms within 20 dB of where the frame gets to.
    found = []
    for k in sorted(picks):
        lo = max(0, k * FLUX_HOP - FLUX_N // 2)
        e = envelope_db(x[lo : lo + 2 * FLUX_N], ENV_HOP)
        top = e.max()
        found.append(lo + int(np.argmax(e > top - 20)) * ENV_HOP)
    return found


# ---------------------------------------------------------------- measuring


def spectrum(seg):
    nfft = 1 << int(np.ceil(np.log2(len(seg) * 8)))
    mag = np.abs(np.fft.rfft(seg * np.hanning(len(seg)), nfft))
    return 20 * np.log10(mag + 1e-20), SR / nfft


def peak_near(db, bin_hz, f, tol):
    """(Hz, dB) of the loudest local maximum within f +- tol, parabola-interpolated."""
    k0 = max(2, int((f - tol) / bin_hz))
    k1 = min(len(db) - 3, int((f + tol) / bin_hz) + 1)
    if k1 - k0 < 2:
        return None
    k = k0 + int(np.argmax(db[k0 : k1 + 1]))
    if k in (k0, k1):
        return None
    a, b, c = db[k - 1], db[k], db[k + 1]
    curve = a - 2 * b + c
    off = 0.5 * (a - c) / curve if curve < 0 else 0.0
    return (k + off) * bin_hz, b - 0.25 * (a - c) * off


def local_floor(db, bin_hz, f, half):
    k0 = max(1, int((f - half) / bin_hz))
    k1 = min(len(db) - 1, int((f + half) / bin_hz))
    return float(np.median(db[k0 : k1 + 1]))


INLIER_CENTS = 4.0


def _fit_from(hs, f, w, f0):
    """Refines a series from a starting f0: refit to the partials within INLIER_CENTS of it, 8 times."""
    b = 0.0
    for _ in range(8):
        keep = np.abs(cents(f, hs * f0 * np.sqrt(1 + b * hs**2))) <= INLIER_CENTS
        if keep.sum() == 0:
            return None
        if keep.sum() < 4:
            # Too few to see the stiffness.
            f0 = float((w[keep] * f[keep] / hs[keep]).sum() / w[keep].sum())
            b = 0.0
            continue
        x = hs[keep].astype(float) ** 2
        y = (f[keep] / hs[keep]) ** 2
        ww = w[keep]
        sw, sx, sy = ww.sum(), (ww * x).sum(), (ww * y).sum()
        sxx, sxy = (ww * x * x).sum(), (ww * x * y).sum()
        den = sw * sxx - sx * sx
        if den <= 0:
            return None
        slope = (sw * sxy - sx * sy) / den
        icpt = (sy - slope * sx) / sw
        if icpt <= 0:
            return None
        b = max(0.0, slope / icpt)
        f0 = float(np.sqrt(icpt))
    keep = np.abs(cents(f, hs * f0 * np.sqrt(1 + b * hs**2))) <= INLIER_CENTS
    return f0, b, keep


def fit_series(parts):
    """
    (f0, B, inliers) from {h: (hz, weight)}: the stiff-string series that the most partials
    lie within INLIER_CENTS of, tried from each of the first 12 partials. Single partials get
    pulled off the series by an open string ringing in sympathy or by the body's resonance,
    the lowest ones most, and a plain least-squares fit follows the loudest of them.
    """
    if not parts:
        return None
    hs = np.array(sorted(parts))
    f = np.array([parts[h][0] for h in hs])
    w = np.array([parts[h][1] for h in hs])
    best, best_key = None, None
    for i in range(len(hs)):
        if hs[i] > 12:
            break
        r = _fit_from(hs, f, w, f[i] / hs[i])
        if r is None:
            continue
        key = (int(r[2].sum()), float(w[r[2]].sum()))
        if best_key is None or key > best_key:
            best, best_key = r, key
    if best is None:
        return None
    f0, b, keep = best
    return f0, b, {h: parts[h] for h, k in zip(hs, keep) if k}


def fft_partials(seg, f0, b, max_h):
    db, bin_hz = spectrum(seg)
    parts = {}
    for h in range(1, max_h + 1):
        pred = h * f0 * np.sqrt(1 + b * h * h)
        if pred > MAX_HZ:
            break
        p = peak_near(db, bin_hz, pred, min(0.25 * f0, max(3 * bin_hz, 0.01 * pred)))
        if p and p[1] > local_floor(db, bin_hz, pred, f0 / 2) + 15:
            parts[h] = (p[0], 10 ** (p[1] / 20))
    return parts


def coarse_f0(seg, lo_midi, hi_midi):
    """
    The best harmonic match from 2 semitones under lo_midi to 2 over hi_midi: harmonic
    summation, B = 0, each partial counting less the further it is from h f (up to 50
    cents, which allows for the stiffness sharpening the 8th partial by up to 30).
    """
    db, bin_hz = spectrum(seg)
    floor = np.median(db[int(20 / bin_hz) : int(MAX_HZ / bin_hz)])
    best, best_score = None, -1.0
    for c in np.arange(100 * (lo_midi - 2), 100 * (hi_midi + 2) + 1, 2):
        f = midi_hz(c / 100)
        score = 0.0
        for h in range(1, 9):
            p = peak_near(db, bin_hz, h * f, max(2 * bin_hz, 0.03 * h * f))
            if p:
                near = max(0.0, 1 - abs(cents(p[0], h * f)) / 50)
                score += near * max(0.0, p[1] - floor) / np.sqrt(h)
        if score > best_score:
            best, best_score = f, score
    return best


def demod(x, fc, bw):
    """Complex baseband of x around fc, low-passed to bw, decimated: (samples, rate)."""
    t = np.arange(len(x)) / SR
    y = x * np.exp(-2j * np.pi * fc * t)
    sos = signal.butter(4, bw, fs=SR, output="sos")
    y = signal.sosfiltfilt(sos, y.real) + 1j * signal.sosfiltfilt(sos, y.imag)
    step = max(1, int(SR / (8 * bw)))
    return y[::step], SR / step


def phase_slope(z, rate, i0, i1):
    """Frequency offset (Hz) and weight from the phase of baseband z between samples i0 and i1."""
    seg = z[i0:i1]
    if len(seg) < 8:
        return None
    a = np.abs(seg)
    ph = np.unwrap(np.angle(seg))
    t = np.arange(len(seg)) / rate
    w = a * a
    sw = w.sum()
    if sw <= 0:
        return None
    tm = (w * t).sum() / sw
    pm = (w * ph).sum() / sw
    den = (w * (t - tm) ** 2).sum()
    if den <= 0:
        return None
    slope = (w * (t - tm) * (ph - pm)).sum() / den
    return slope / (2 * np.pi), float(np.sqrt(sw / len(seg)))


def sliding_slopes(z, rate, win):
    """Phase-slope frequency offset and RMS amplitude of baseband z over every window of [win] samples."""
    a = np.abs(z)
    ph = np.unwrap(np.angle(z))
    t = np.arange(len(z)) / rate
    w = a * a

    def c(v):
        return np.concatenate(([0.0], np.cumsum(v)))

    sw, st, stt, sp, stp = c(w), c(w * t), c(w * t * t), c(w * ph), c(w * t * ph)
    n = len(z) - win + 1
    if n <= 0:
        return np.zeros(0), np.zeros(0)
    d = lambda cs: cs[win : win + n] - cs[:n]
    W, T, TT, P, TP = d(sw), d(st), d(stt), d(sp), d(stp)
    den = W * TT - T * T
    with np.errstate(divide="ignore", invalid="ignore"):
        slope = np.where(den > 0, (W * TP - T * P) / den, np.nan)
    return slope / (2 * np.pi), np.sqrt(np.maximum(W, 0) / win)


BAND_CAP_CENTS = 10.0


def measure(x, onset, lo_midi, hi_midi):
    """Measures the note starting at sample [onset] of x, somewhere around lo_midi..hi_midi; a dict, or why not."""
    nominal = midi_hz(lo_midi)
    e = envelope_db(x[onset:], 2205)  # 50 ms
    peak_i = int(np.argmax(e[:20])) if len(e) else 0
    peak = e[peak_i]
    below = np.nonzero(e[peak_i:] < peak - 35)[0]
    end = onset + (peak_i + (below[0] if len(below) else len(e) - peak_i)) * 2205
    t0 = onset + int(0.2 * SR)
    t1 = min(end, t0 + int(2.0 * SR))
    if t1 - t0 < max(int(0.15 * SR), int(10 * SR / nominal)):
        t0 = onset + int(0.05 * SR)
        if t1 - t0 < max(int(0.1 * SR), int(8 * SR / nominal)):
            return "too short to measure"
    steady = x[t0:t1]

    f0 = coarse_f0(steady, lo_midi, hi_midi)
    b = 0.0
    found = {}
    for max_h in (4, 8, 16, 32, 64):
        found = fft_partials(steady, f0, b, max_h)
        fit = fit_series(found)
        if not fit:
            return "no harmonic series"
        f0, b, parts = fit
    fft_f0 = f0

    # The phase method on the strongest partials of the series (at most 12, up to the 24th).
    chosen = sorted(sorted((h for h in parts if h <= 24), key=lambda h: -parts[h][1])[:12])
    bw = min(100.0, 0.3 * f0)
    note = x[onset : min(len(x), onset + int(NOTE_SECONDS * SR))]
    base = {}
    phase_parts = {}
    for h in chosen:
        fc = found[h][0]
        z, rate = demod(note, fc, bw)
        base[h] = (z, rate, fc)
        r = phase_slope(z, rate, int((t0 - onset) / SR * rate), int((t1 - onset) / SR * rate))
        if r:
            phase_parts[h] = (fc + r[0], r[1])
    fit = fit_series(phase_parts)
    if not fit:
        return "phase fit failed"
    ref, ref_b, used = fit
    check = cents(fft_f0, ref)
    if abs(check) > CROSS_CHECK_CENTS:
        return f"methods disagree by {check:+.2f} c"

    # Where the two lowest partials put the pitch, if they're within 30 dB of the loudest:
    # from the long FFT, which tells them from a nearby string ringing in sympathy better
    # than the phase method's passband does, looked for up to 50 cents off the series (a
    # plucked cello's or bass's can be 20 off it).
    db, bin_hz = spectrum(steady)
    loudest = max(v[1] for v in found.values())
    low = []
    for h in (1, 2):
        pred = h * ref * np.sqrt(1 + ref_b * h * h)
        p = peak_near(db, bin_hz, pred, pred * (2 ** (50 / 1200) - 1))
        if p and 10 ** (p[1] / 20) > loudest * 10 ** (-30 / 20) and p[1] > local_floor(db, bin_hz, pred, ref / 2) + 15:
            low.append(cents(p[0] / (h * np.sqrt(1 + ref_b * h * h)), ref))
    # The band runs from the series to there, and to the FFT's answer: what the note's pitch
    # can fairly be taken to be.
    band = (min([0.0, check] + low), max([0.0, check] + low))

    # Pitch over time: the series' partials, each from its phase slope over a short window.
    win_s = max(0.08, 10 / ref)
    n_t = int((len(note) / SR - win_s) / CONTOUR_HOP)
    if n_t <= 0:
        return "too short for a contour"
    ests = np.full((len(used), n_t), np.nan)
    amps = np.zeros((len(used), n_t))
    for row, h in enumerate(sorted(used)):
        z, rate, fc = base[h]
        win = max(4, int(round(win_s * rate)))
        slope, amp = sliding_slopes(z, rate, win)
        idx = np.round(np.arange(n_t) * CONTOUR_HOP * rate).astype(int)
        ok = idx < len(slope)
        ests[row, ok] = (fc + slope[idx[ok]]) / (h * np.sqrt(1 + ref_b * h * h))
        amps[row, ok] = amp[idx[ok]]
    strongest = amps.max()
    contour = np.full(n_t, np.nan)
    for k in range(n_t):
        good = (amps[:, k] > strongest * 10 ** (-40 / 20)) & np.isfinite(ests[:, k])
        if not good.any():
            continue
        es, ws = ests[good, k], amps[good, k] ** 2
        order = np.argsort(es)
        cum = np.cumsum(ws[order])
        med = es[order][np.searchsorted(cum, cum[-1] / 2)]
        close = np.abs(cents(es, med)) < 3
        if close.sum() >= max(1, 0.5 * len(es)):
            contour[k] = (es[close] * ws[close]).sum() / ws[close].sum()
    return {
        "ref": ref, "b": ref_b, "partials": len(used), "check": check, "band": band,
        "steady": ((t0 - onset) / SR, (t1 - onset) / SR),
        "contour_t0": win_s / 2, "contour": contour,
    }


# ---------------------------------------------------------------- sources


def iowa_jobs(raw):
    """One job per Iowa file: (key, loader, instrument, detail, nominal midis or None)."""
    jobs = []
    for p in sorted((raw / "iowa").glob("*.aif*")):
        parts = p.name.split(".")
        inst = {"Guitar": "guitar", "Bass": "doublebass", "Cello": "cello",
                "Violin": "violin", "Viola": "viola"}[parts[0]]
        rng = next((s for s in parts if re.fullmatch(r"([A-G][b#]?\d){1,2}", s)), None)
        if rng is None:
            continue
        notes = re.findall(r"[A-G][b#]?\d", rng)
        lo, hi = notes[0], notes[-1]
        detail = ".".join(s for s in parts[1:] if s not in ("mono", "aif", "aiff", "pizz"))
        jobs.append(("iowa", str(p), inst, detail, list(range(parse_note(lo), parse_note(hi) + 1))))
    return jobs


BASS_STYLES = ("PS/FS/", "PS/PK/", "PS/SP/", "PS/ST/")
BASS_OPEN = {1: 28, 2: 33, 3: 38, 4: 43}  # E1 A1 D2 G2


def idmt_bass_jobs(raw):
    """
    IDMT-SMT-Bass single notes, plucked finger-style, with a pick, or slapped (not the
    muted, bent, slid or harmonic ones): BS_[bass]_EQ_[pickup]_[pluck]_[style]_[string]_[fret].wav.
    """
    z = raw / "idmt" / "IDMT-SMT-BASS.zip"
    if not zipfile.is_zipfile(z):
        return []
    jobs = []
    with zipfile.ZipFile(z) as zf:
        for name in zf.namelist():
            if not name.lower().endswith(".wav") or not name.startswith(BASS_STYLES):
                continue
            m = re.search(r"_(\d)_(\d+)\.wav$", name)
            if not m or int(m.group(1)) not in BASS_OPEN:
                continue
            midi = BASS_OPEN[int(m.group(1))] + int(m.group(2))
            jobs.append(("idmt-bass", f"{z}::{name}", "bass", Path(name).stem, [midi]))
    return jobs


def idmt_guitar_jobs(raw):
    """IDMT-SMT-Guitar dataset1/2 single notes, pitch from each file's XML annotation."""
    z = raw / "idmt" / "IDMT-SMT-GUITAR_V2.zip"
    if not zipfile.is_zipfile(z):
        return []
    jobs = []
    with zipfile.ZipFile(z) as zf:
        names = set(zf.namelist())
        for name in sorted(names):
            if not name.lower().endswith(".xml") or "/dataset1/" not in name.lower():
                continue
            root = ET.fromstring(zf.read(name))
            events = root.findall(".//event")
            if len(events) != 1:
                continue
            pitch = events[0].findtext("pitch")
            wav = idmt_audio_for(name, names)
            if pitch is None or wav is None:
                continue
            jobs.append(("idmt-guitar", f"{z}::{wav}", "guitar", Path(wav).stem, [int(pitch)]))
    return jobs


def idmt_audio_for(xml, names):
    stem = Path(xml).stem
    for n in names:
        if n.lower().endswith(".wav") and Path(n).stem == stem:
            return n
    return None


def load(src):
    if "::" in src:
        zpath, member = src.split("::", 1)
        with zipfile.ZipFile(zpath) as zf:
            return decode(zf.read(member))
    return decode(src)


def run_job(args):
    source, src, inst, detail, nominals, out = args
    try:
        x = load(src)
    except Exception as ex:  # noqa: BLE001 - report and carry on
        return [], [f"{src}: can't decode ({ex})"]
    found = onsets(x)
    if not found:
        return [], [f"{src}: no pluck found"]
    lo, hi = min(nominals), max(nominals)
    if len(nominals) == 1:
        # One labelled note: the first pluck, measured within 3 semitones of the label.
        found = found[:1]
        lo, hi = lo - 1, hi + 1
    log = []
    if len(nominals) > 1 and len(found) != len(nominals):
        log.append(f"{src}: {len(found)} plucks for {len(nominals)} labelled notes, named from their pitch")
    rows = []
    last = -1
    for i, onset in enumerate(found):
        nid = re.sub(r"[^A-Za-z0-9._-]+", "_", f"{source}.{inst}.{detail}.{i:02d}")
        end = found[i + 1] - int(0.02 * SR) if i + 1 < len(found) else len(x)
        end = min(end, onset + int(NOTE_SECONDS * SR))
        start = max(0, onset - int(PREROLL * SR))
        clip = x[start:end]
        m = measure(clip, onset - start, lo, hi)
        if isinstance(m, str):
            log.append(f"{nid}: dropped, {m}")
            continue
        label = int(round(hz_midi(m["ref"])))
        # A single note a semitone off its label is relabelled (a whole session of IDMT's
        # Warwick bass, slapped, measures a semitone under its file names): further off, dropped.
        slack = 1 if len(nominals) == 1 else 0
        if not min(nominals) - slack <= label <= max(nominals) + slack:
            log.append(f"{nid}: dropped, measures {m['ref']:.3f} Hz, outside the labelled {min(nominals)}..{max(nominals)}")
            continue
        if len(nominals) > 1 and label <= last:
            log.append(f"{nid}: dropped, measures {label}, not above the note before")
            continue
        last = label
        nominal = nominals[i] if len(nominals) == len(found) or len(nominals) == 1 else label
        if label != nominal:
            log.append(f"{nid}: labelled {nominal} but measures {m['ref']:.3f} Hz, relabelled {label}")
        peak = 20 * np.log10(np.abs(clip).max() + 1e-12)
        split = "check" if int(hashlib.md5(nid.encode()).hexdigest()[:8], 16) % 10 >= 7 else "dev"
        clip.astype("<f4").tofile(out / "notes" / f"{nid}.f32")
        rows.append({
            "id": nid, "split": split, "source": source, "instrument": inst,
            "lowest_hz": f"{midi_hz(LOWEST[inst]):.4f}", "detail": detail,
            "nominal_midi": nominal, "label_midi": label, "ref_hz": f"{m['ref']:.5f}",
            "ref_b": f"{m['b']:.3g}", "cents_from_label": f"{cents(m['ref'], midi_hz(label)):+.2f}",
            "cross_check_cents": f"{m['check']:+.3f}", "partials": m["partials"],
            "band_low_cents": f"{m['band'][0]:+.2f}", "band_high_cents": f"{m['band'][1]:+.2f}",
            "ambiguous": int(m["band"][1] - m["band"][0] > BAND_CAP_CENTS),
            "onset_s": f"{(onset - start) / SR:.4f}",
            "steady_from_s": f"{(onset - start) / SR + m['steady'][0]:.3f}",
            "steady_to_s": f"{(onset - start) / SR + m['steady'][1]:.3f}",
            "peak_dbfs": f"{peak:.1f}",
            "contour": (f"{(onset - start) / SR + m['contour_t0']:.4f}", m["contour"]),
        })
    return rows, log


COLUMNS = ["id", "split", "source", "instrument", "lowest_hz", "detail", "nominal_midi", "label_midi",
           "ref_hz", "ref_b", "cents_from_label", "cross_check_cents", "partials", "band_low_cents", "band_high_cents", "ambiguous", "onset_s",
           "steady_from_s", "steady_to_s", "peak_dbfs"]


def main():
    corpus = Path(sys.argv[1]).expanduser()
    only = sys.argv[2] if len(sys.argv) > 2 else None
    raw, out = corpus / "raw", corpus / "prepared"
    (out / "notes").mkdir(parents=True, exist_ok=True)
    jobs = iowa_jobs(raw) + idmt_bass_jobs(raw) + idmt_guitar_jobs(raw)
    if only:
        jobs = [j for j in jobs if only in j[1]]
    with multiprocessing.Pool() as pool:
        results = pool.map(run_job, [j + (out,) for j in jobs], chunksize=4)
    rows = [r for rs, _ in results for r in rs]
    log = [line for _, ls in results for line in ls]
    with open(out / "manifest.tsv", "w") as f:
        f.write("\t".join(COLUMNS) + "\n")
        for r in rows:
            f.write("\t".join(str(r[c]) for c in COLUMNS) + "\n")
    with open(out / "contours.tsv", "w") as f:
        f.write(f"id\tt0\tdt\thz\n")
        for r in rows:
            t0, c = r["contour"]
            f.write(f"{r['id']}\t{t0}\t{CONTOUR_HOP}\t" + ",".join("nan" if np.isnan(v) else f"{v:.4f}" for v in c) + "\n")
    summary = [f"{len(jobs)} files, {len(rows)} notes measured, {len(log)} remarks"]
    for src in sorted({r["source"] for r in rows}):
        rs = [r for r in rows if r["source"] == src]
        off = np.array([float(r["cents_from_label"]) for r in rs])
        chk = np.array([abs(float(r["cross_check_cents"])) for r in rs])
        summary.append(f"{src}: {len(rs)} notes, tuning {np.median(off):+.1f} c median"
                       f" ({np.percentile(off, 5):+.1f} to {np.percentile(off, 95):+.1f}),"
                       f" methods agree to {np.median(chk):.3f} c median, {chk.max():.3f} c worst")
    (out / "report.txt").write_text("\n".join(summary + [""] + log) + "\n")
    print("\n".join(summary))
    print(f"{len(log)} remarks in {out / 'report.txt'}")


if __name__ == "__main__":
    main()
