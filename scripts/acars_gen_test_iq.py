#!/usr/bin/env python3
"""Upconvert acarsdec's 4-channel 12 kHz test envelope into an 8 MHz CS16 I/Q capture.

The result is a synthetic but end-to-end-honest input for the Jarband ACARS chain: the same
messages acarsdec decodes natively from test.wav, placed on the four configured RF channels of
the receiver's own capture geometry. Whatever comes out of the chain must decode to the same set.
"""
import numpy as np, wave, sys

SRC = sys.argv[1] if len(sys.argv) > 1 else "test.wav"
DST = sys.argv[2] if len(sys.argv) > 2 else "synth_c133500005_s8000000.cs16"
FS = 8_000_000.0
FC = 133_500_005.0
FREQS = [131_525_000.0, 131_550_000.0, 131_725_000.0, 131_850_000.0]
NOISE = 0.0008          # per-sample complex noise sigma, roughly the capture's own floor
AMPL = 0.12             # per-channel envelope scale before summing
CARRIER = 1.0           # DC term: test.wav is DC-blocked audio, real AM carries a carrier

w = wave.open(SRC)
nch, rate, n = w.getnchannels(), w.getframerate(), w.getnframes()
assert nch == len(FREQS) and rate == 12000, (nch, rate)
audio = np.frombuffer(w.readframes(n), dtype='<i2').reshape(-1, nch).astype(np.float64) / 32768.0
print(f"{SRC}: {nch} ch, {rate} Hz, {n} frames ({n/rate:.1f} s), envelope range "
      f"{audio.min():.4f}..{audio.max():.4f}")

up = int(FS / rate)                     # 666.67 -> resample by interpolation onto the 8 MHz grid
total = int(n / rate * FS)
chunk = 4_000_000
rng = np.random.default_rng(1)
written = 0
with open(DST, "wb") as out:
    while written < total:
        m = min(chunk, total - written)
        idx = np.arange(written, written + m, dtype=np.float64)
        t = idx / FS
        src_pos = t * rate
        acc = np.zeros(m, dtype=np.complex128)
        for c, f in enumerate(FREQS):
            env = (CARRIER + np.interp(src_pos, np.arange(len(audio)), audio[:, c])) * AMPL
            phase = 2.0 * np.pi * np.mod((f - FC) / FS * idx, 1.0)
            acc += env * np.exp(1j * phase)
        acc += rng.normal(0, NOISE, m) + 1j * rng.normal(0, NOISE, m)
        iq = np.empty(m * 2, dtype=np.float64)
        iq[0::2] = acc.real
        iq[1::2] = acc.imag
        np.clip(iq * 32768.0, -32768, 32767).astype('<i2').tofile(out)
        written += m
        print(f"  {written/FS:.2f}s", end="\r", flush=True)
print(f"\nwrote {DST}: {written} samples ({written/FS:.1f} s)")
