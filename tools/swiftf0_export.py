#!/usr/bin/env python3
"""Writes app/src/main/resources/swiftf0.bin, SwiftF0's weights as SwiftF0Model.load reads them, from
the swift-f0 package's published ONNX model (pip install swift-f0 onnx; MIT, github.com/lars76/swift-f0).
Also checks a plain numpy version of the network against the ONNX runtime, and with --fixture DIR writes
fixture-audio.f32 / fixture-expected.f64 for SwiftF0Test (-Pneckscape.swiftf0.fixture=DIR).

    python3 tools/swiftf0_export.py [--fixture DIR] [--out FILE]
"""

import math, struct, numpy as np, onnx
from onnx import numpy_helper as nh

SR, HOP, N_BINS, MIN_HZ, MAX_HZ = 16000, 256, 95, 46.875, 2093.75
WINDOWS = (1024, 2048, 512)
import os, swift_f0
MODEL = os.path.join(os.path.dirname(swift_f0.__file__), "model.onnx")

eff_bpo = (N_BINS - 1) / math.log2(MAX_HZ / MIN_HZ)
n_log = math.ceil(eff_bpo * math.log2(SR / 2 / MIN_HZ))
centers = MIN_HZ * 2.0 ** (np.arange(n_log) / eff_bpo)

def filters(n_fft):
    n_lin = n_fft // 2 + 1
    lin = np.linspace(0.0, SR / 2.0, n_lin)
    fb = np.zeros((n_log, n_lin), np.float32)
    for i, fc in enumerate(centers):
        lo = centers[i - 1] if i > 0 else fc * fc / centers[1]
        hi = centers[i + 1] if i < n_log - 1 else fc * fc / centers[-2]
        tri = np.clip(np.minimum((lin - lo) / (fc - lo + 1e-9), (hi - lin) / (hi - fc + 1e-9)), 0.0, None)
        s = float(tri.sum())
        if s < 1e-6:
            tri = np.zeros(n_lin); tri[int(np.argmin(np.abs(lin - fc)))] = 1.0; s = 1.0
        fb[i] = tri / s
    return fb

FB = [filters(w) for w in WINDOWS]
WIN = [(0.5 - 0.5 * np.cos(2 * np.pi * np.arange(w) / w)).astype(np.float32) for w in WINDOWS]

m = onnx.load(MODEL)
init = {t.name: nh.to_array(t) for t in m.graph.initializer}
convs = []
for n in m.graph.node:
    if n.op_type == "Conv":
        a = {x.name: onnx.helper.get_attribute_value(x) for x in n.attribute}
        convs.append(dict(w=init[n.input[1]].astype(np.float32), b=init[n.input[2]].astype(np.float32), pads=list(a["pads"]), dil=list(a["dilations"])))
assert len(convs) == 18
pitch_centers = centers[:N_BINS].astype(np.float32)

def features(x):
    n_frames = max(1, len(x) // HOP)
    out = []
    for w, win, fb in zip(WINDOWS, WIN, FB):
        p = np.concatenate([np.zeros(w // 2, np.float32), x, np.zeros(w // 2 + HOP, np.float32)])
        fr = np.stack([p[t * HOP:t * HOP + w] for t in range(n_frames)])
        mag = np.abs(np.fft.rfft(fr * win, axis=1))
        out.append(np.log(mag @ fb.T + 1e-8).T)           # (n_log, T)
    return np.stack(out).astype(np.float32)               # (3, n_log, T)

def conv2d(x, c):  # x (C, F, T)
    w, b = c["w"], c["b"]; O, C, KF, KT = w.shape
    pf0, pt0, pf1, pt1 = c["pads"]; df, dt = c["dil"]
    xp = np.pad(x, ((0, 0), (pf0, pf1), (pt0, pt1)))
    F = xp.shape[1] - df * (KF - 1); T = xp.shape[2] - dt * (KT - 1)
    y = np.zeros((O, F, T), np.float64)
    for i in range(KF):
        for j in range(KT):
            y += np.einsum("oc,cft->oft", w[:, :, i, j], xp[:, i * df:i * df + F, j * dt:j * dt + T])
    return (y + b[:, None, None]).astype(np.float32)

def conv1d(x, c):  # x (C, T)
    w, b = c["w"], c["b"]; O, C, K = w.shape
    p0, p1 = c["pads"]; xp = np.pad(x, ((0, 0), (p0, p1))); T = xp.shape[1] - (K - 1)
    y = sum(np.einsum("oc,ct->ot", w[:, :, j], xp[:, j:j + T]) for j in range(K))
    return (y + b[:, None]).astype(np.float32)

relu = lambda a: np.maximum(a, 0)

def network(f):
    h = relu(conv2d(f, convs[0]))
    for k in range(6):
        h = relu(h + conv2d(relu(conv2d(h, convs[1 + 2 * k])), convs[2 + 2 * k]))
    h = relu(conv2d(h[:, :96], convs[13]))                 # (4, 95, T)
    logits = conv2d(h, convs[15])[0]                       # (95, T)
    c = np.concatenate([conv2d(h, convs[14]).max(axis=1), f.mean(axis=(0, 1))[None]], axis=0)
    conf = conv1d(relu(conv1d(c, convs[16])), convs[17])[0]
    return logits, conf

def decode(logits, conf, fmin=MIN_HZ, fmax=MAX_HZ):
    band = (pitch_centers >= fmin) & (pitch_centers <= fmax)
    L = np.where(band[:, None], logits, -np.inf)
    T = L.shape[1]; pitch = np.zeros(T); out = np.zeros(T)
    for t in range(T):
        k = int(np.argmax(L[:, t])); pos = np.array([k - 1, k, k + 1])
        sel = np.array([L[p, t] if 0 <= p < N_BINS else -np.inf for p in pos], np.float64)
        wts = np.exp(sel - sel.max()); wts /= wts.sum()
        pitch[t] = math.exp(float((wts * np.log(pitch_centers[np.clip(pos, 0, N_BINS - 1)].astype(np.float64))).sum()))
        out[t] = 1 / (1 + math.exp(-conf[t])) if band[int(np.argmax(logits[:, t]))] else 0.0
    return pitch, out

def detect(x, fmin=MIN_HZ, fmax=MAX_HZ):
    f = features(x.astype(np.float32))
    lg, cf = network(f)
    return decode(lg, cf, fmin, fmax), f

def write_bin(path):
    with open(path, "wb") as fh:
        fh.write(struct.pack("<4sii", b"SF0\x01", n_log, len(convs)))
        for fb in FB:   # each filter row as (first bin, count, weights)
            for row in fb:
                nz = np.flatnonzero(row); a, z = int(nz[0]), int(nz[-1]) + 1
                fh.write(struct.pack("<ii", a, z - a)); fh.write(row[a:z].astype("<f4").tobytes())
        for c in convs:
            w = c["w"]
            fh.write(struct.pack("<i", w.ndim)); fh.write(struct.pack(f"<{w.ndim}i", *w.shape))
            fh.write(struct.pack(f"<{len(c['pads'])}i", *c["pads"])); fh.write(struct.pack(f"<{len(c['dil'])}i", *c["dil"]))
            fh.write(w.astype("<f4").tobytes()); fh.write(c["b"].astype("<f4").tobytes())

if __name__ == "__main__":
    import argparse, os, onnxruntime as ort
    ap = argparse.ArgumentParser()
    ap.add_argument("--fixture"); ap.add_argument("--out", default=os.path.join(os.path.dirname(__file__), "..", "app/src/main/resources/swiftf0.bin"))
    args = ap.parse_args()
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])
    rng = np.random.default_rng(1)
    t = np.arange(32000) / SR
    x = (0.2 * sum(np.sin(2 * np.pi * 110 * h * t) / h for h in range(1, 9)) * np.exp(-t)).astype(np.float32)
    x += rng.normal(0, 3e-4, len(x)).astype(np.float32)
    band = {"fmin": np.array(MIN_HZ, np.float32), "fmax": np.array(MAX_HZ, np.float32)}
    p_on, c_on = sess.run(["pitch", "confidence"], {"audio": x[None], **band})
    (p, c), _ = detect(x)
    print("numpy vs ONNX: pitch", np.abs(1200 * np.log2(p / p_on[0])).max(), "cents, confidence", np.abs(c - c_on[0]).max())
    write_bin(args.out); print(args.out, os.path.getsize(args.out), "bytes")
    if args.fixture:
        x.astype("<f4").tofile(os.path.join(args.fixture, "fixture-audio.f32"))
        np.stack([p_on[0], c_on[0].astype(np.float64)], 1).astype("<f8").tofile(os.path.join(args.fixture, "fixture-expected.f64"))

