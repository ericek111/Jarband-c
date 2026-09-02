# ACARS: Jarband -> acarsdec audio stream

## The seam, and why it is here

acarsdec ([f00b4r0/acarsdec](https://github.com/f00b4r0/acarsdec)) reduces every input to one thing
per channel: `channel_t.dm_buffer`, a float array of **signal magnitude at 12 kHz** (`INTRATE`).
Its MSK matched filter, PI-controller bit-clock PLL, NRZI/framing state machine, CRC recovery,
libacars decoding and all its outputs sit above that buffer; below it there is almost nothing —
its SDR front end mixes to the channel, boxcar-integrates `rateMult` samples and takes the
magnitude (`lib.c:channels_push_and_demod_sample`), with no channel filter at all.

So Jarband fills `dm_buffer` and acarsdec keeps everything above it. That is the same split as
VDL2/dumpvdl2 and for the same reason: the front end is where a real channelizer wins, and the
protocol work is large, already correct, and not worth reimplementing.

Rejected alternatives:

- **Per-channel I/Q** — twice the bandwidth for a `cabsf()` acarsdec already performs.
- **Wideband I/Q into acarsdec's own SDR path** — duplicates the front end and throws away the
  filtering that is the entire point.
- **Bits or symbols** — would mean porting `demodMSK` and its PLL to Java plus a new input path in
  `acars.c`, to save 24 kB/s that costs nothing.

## Transport

A FIFO carrying interleaved channel audio, read by acarsdec's stock `--sndfile` raw input:

```
acarsdec --sndfile 'file=/path/acars-audio.raw,subtype=0x6,channels=4' --output oneline:file:path=-
```

`subtype=0x6` is float32 (48 kB/s per channel), `subtype=0x2` is s16 (24 kB/s). libsndfile reads
raw formats from a pipe without seeking. **No acarsdec patch is required.**

Opening a FIFO blocks until both ends are present, so `AcarsFifoSink` does the open and every write
on its own thread; audio produced while no decoder is attached is dropped rather than stalling the
demodulator, and a decoder restart shows up as a write failure after which the sink reopens.

`scripts/acars_run.sh` is a launcher; `[acars]` in `airband-recorder.toml` is the Jarband side.

## Signal chain

Per SDR block, on the `jarband-acars` thread:

1. One shared wideband resample (`Vdl2WidebandResampler`, mode-neutral despite the name) from the
   SDR rate to a 480 kHz window centred on the channel group.
2. Per channel: NCO downmix, 67-tap decimating FIR to 48 kHz, `channel_filter_*` FIR at 48 kHz,
   decimate by 4 to 12 kHz, magnitude.
3. Interleave and write.

The envelope is passed through **unmodified — no AGC, no DC blocker, no limiter**, unlike the
airband voice path. acarsdec derives its signal level and noise floor from this magnitude and
normalises per bit; reshaping it here only corrupts its reporting.

A rational resample is unavoidable somewhere: 8 MHz factors as 2^9 · 5^6 and 12 kHz carries a
factor 3, so **no integer decimation from 8 MHz can land on a multiple of 12 kHz**. Running the SDR
at 8.4 MHz would make both this chain (`/700`) and VDL2 (`/80`) exact integer decimations.

## Testing

`AcarsFileReplay` replays a CS16 capture into one raw-audio file per configuration, so channel
filter settings can be ranked by decoded-message count on identical samples:

```
java ... eu.lixko.jarband.dsp.acars.AcarsFileReplay \
    file=capture.cs16 rate=8000000 center=133500005 out=/tmp/acars cutoffs=4500,5500,6500
acarsdec --sndfile 'file=/tmp/acars_fir5500.f32,subtype=0x6,channels=4' --output oneline:file:path=-
```

### Tuning from a remote receiver: the window dump

Tuning wants real air, and the receiver with the SDR is usually not the machine doing the tuning.
Copying an 8 MHz capture is 32 MB/s of it; the fix is to capture the **shared resampled window**
instead — the 480 kHz stream `AcarsProcessor` hands to the channel processors — which is 1.92 MB/s
as cs16 and is bit-for-bit what the live chain sees downstream of the resampler. This is a
temporary facility (`AcarsWindowDump`), off unless `acars.window_dump_path` is set.

On the receiver, in `airband-recorder.toml`:

```toml
[acars]
enabled = true
window_dump_path = "/var/tmp/acars"   # gets _c<center>_s<rate>.cs16 appended
window_dump_format = "cs16"           # or cf32 -- exactly the chain's floats, twice the size
window_dump_seconds = 900             # 15 minutes -> ~1.65 GiB; 0 records until shutdown
```

The dump stops itself at the limit and prints the file; the receiver keeps running. Progress shows
up in the periodic ACARS status block. Then copy `acars_c131687500_s480000.cs16` over and replay
it with no resample at all:

```
java ... eu.lixko.jarband.dsp.acars.AcarsFileReplay \
    window=acars_c131687500_s480000.cs16 out=/tmp/acars cutoffs=4500,5500,6500
```

Rate, center and format come from the file name. What such a file **cannot** re-tune is the
resample ahead of it: window center, window width and msresamp quality are baked in, so changing
those still needs a fresh dump (or a raw capture). Everything after — cutoff, taps, boxcar
baseline — is exactly as faithful as replaying the raw capture, and about 5x faster.

`windowout=<prefix>` on a `file=` replay writes the same format, which reduces a raw capture once
to the small file every later A/B reads. Verified round trip on the synthetic capture: window-mode
and raw-mode arms decode the identical 7 messages at identical reported levels, residual −99 dBrms
(cs16 quantisation).

The `boxcar` arm reproduces acarsdec's own front end on the identical window and is the baseline
the FIR arms have to beat — acarsdec cannot be pointed at an 8 MHz capture itself, since its SDR
inputs demand a rate that is a multiple of 12 kHz. `fifo=<path>` streams one arm into a live
acarsdec instead, which exercises the production sink.

An end-to-end check without live traffic: `scripts/acars_gen_test_iq.py` upconverts acarsdec's own
`test.wav` (4 channels, 12 kHz, 7 messages) onto the four RF channels of an 8 MHz CS16 capture.
Running that through the chain must yield the same 7 messages.

## Optional acarsdec patch

`scripts/acarsdec-sndfile-freqs.patch` adds `freqs=` to the sndfile input (a `;`-separated list of
per-channel MHz frequencies) and makes the text outputs print a frequency whenever one is known.
Without it, sndfile-mode messages carry no frequency — channel numbers only — which matters for
`json`/`statsd` feeds. It is cosmetic; the audio path needs no patch.
