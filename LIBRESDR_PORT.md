# Running Jarband on the LibreSDR

A plan for moving the airband voice recorder and VDL2 onto a LibreSDR (AD9361 + Xilinx XC7Z020),
with nothing left on a host but a browser. The FPGA fabric carries the filterbanks and the
always-on detection; the two Cortex-A9 cores carry Opus, the recordings and the web UI.

The question is not "can a 7020 channelize the airband" — the numbers below say it can, with room
to spare. It is where the boundary between fabric and CPU goes, and whether the A9 can carry what
is left. Everything that can be settled on a host, before any HDL exists, is listed that way on
purpose.

## The target

| | |
| --- | --- |
| PL | XC7Z020: 220 DSP48E1, 140 BRAM36 (4.9 Mb), 85K logic cells |
| PS | 2x Cortex-A9 @ ~667 MHz, 512 MB - 1 GB DDR3, gigabit Ethernet |
| RF | AD9361, no preselector |

## What is already settled

Three things that were open at the start of this and are not any more.

**`java.lang.foreign` works on armhf.** `CABI.computeCurrent()` has no ARM32 branch, but it falls
through to the libffi-based `FallbackLinker` before returning `UNSUPPORTED`, and Debian enables it:
`debian/rules` adds `--enable-fallback-linker` for every architecture outside
`amd64 arm64 ppc64el riscv64 s390x`. No JNI port is needed. Downcall dispatch is dearer than a
native linker and irrelevant here -- the analyser runs once per frame, Opus once per 80 ms.

**Use openjdk-21, not openjdk-25.** Debian's `hotspot_archs` includes armhf on 21 and drops it on
25, over the unresolved ARM32 HotSpot regression in JDK-8321125. `default_vm` falls to Zero when an
architecture is off that list, so **openjdk-25 on armhf is an interpreter**. 21 is a full C2 build
with the fallback linker. The downgrade from the current `release 26` is shallow: the only thing
past 21 in the tree is `jdk.incubator.vector`, reached from `WaterfallPanel` alone, which does not
run headless.

**Opus is not the constraint it looked like.** Measured on libopus 1.5.2 with the recorder's own
settings (8 kHz mono, VOIP, VBR, `OPUS_SIGNAL_VOICE`, 16 kbps, 80 ms), speech-shaped input,
1000 s of audio per point:

| complexity | core-s/s, one stream | avg bitrate |
| --- | --- | --- |
| 8 (shipping) | 0.00292 | 12.8 kbps |
| 3 | 0.00176 | 13.7 kbps |
| 0 | 0.00103 | 14.3 kbps |

Complexity 0 is **2.8x cheaper for 11% more bits**. Those are x86 figures; the A9 multiplier is
somewhere near 40-70x, which still leaves tens of concurrent streams on two cores. Confirm by ear
on real air before adopting -- at 16 kbps narrowband over a squelched AM channel the difference may
not exist, but that is a listening test, not a table.

## The rate, and why 19.2 MHz

**19,200,000 Hz = 2304 x 25000/3.** Centred on 127.5 MHz it covers 117.9 - 137.1, so the whole
airband sits inside one window on the existing 8 1/3 kHz raster.

The branch count is the reason to pick it. 2304 = 256 x 9, and 256 and 9 are coprime, so a
Good-Thomas prime-factor FFT decomposes it into nine radix-4 256-point transforms plus 256
nine-point DFTs **with no twiddle multiplies between stages**. The 25 kHz bank gets the same
treatment: 19.2 MHz / 25 kHz = 768 = 256 x 3, also coprime.

Do not pad to 4096 to get a power of two. It wastes half the band and costs more than the PFA.

## Axis A -- where the boundary goes

The deciding number is in `AirbandFrameProcessor.process()`, which runs two passes over every
channel every frame. At today's 900 channels that is 7.5 M channel-updates/s, which is why a
desktop does not notice it. At 2304 channels it is **19.2 M updates/s**, each 20-40 branchy
operations over ~100 KB of state arrays that will not stay in the A9's 32 KB L1.

**So the all-channel per-frame loop has to leave the CPU, not just the channelizer.** That is the
whole of axis A.

- **A0 -- channelize in the PL, gate on the PS.** Fails on the number above, and saves nothing on
  the link either: a maximally decimated bank is rate-preserving, so 2304 bins at 8333 Hz is the
  same 32 MB/s as the raw stream.
- **A1 -- PL does bank, per-bin power and a pre-trigger threshold; PS does everything after.**
  **Adopted.** The PL never decides anything that was tuned against air; it only says which
  channels are worth looking at.
- **A2 -- PL does the whole squelch and hands the PS finished utterances.** Less PS work, but it
  freezes `open_db`, `close_db`, `open_confirm_millis`, `close_lookahead_millis` and the pre-roll
  into synthesis runs, and it still needs the DDR ring that A1 needs. More HDL for a worse
  position. Rejected.

### The lookback ring lives in DDR

The pre-roll has to reach back before the carrier rise: `openGate()` starts at
`candidateStartSequence - prerollFrames`, so ~100 ms of every channel must exist somewhere when a
pre-trigger fires. That is 2304 x 833 x 4 bytes = **7.7 MB**, impossible in 630 KB of BRAM and a
non-event in DDR3: **77 MB/s** of sustained write through one HP port, against a controller doing
over a GB/s.

Keep the ring in complex IQ rather than demodulated audio. It costs 77 MB/s instead of 38, which is
free either way, and it keeps three things: `emitRange()`'s trick of demodulating only once a range
has been proven useful, `AirbandAmDemodulator`'s carrier AGC and post-envelope filter in Java where
they can be changed, and one ring that can also feed VDL2, ACARS and the 25 kHz voice channels.

### What crosses into the PS

| stream | rate | consumer |
| --- | --- | --- |
| power vector, 2304 bins, int16, 520 Hz | 2.4 MB/s | `median()` band noise floor, UI levels |
| pre-triggered voice IQ, ~80 ch x 8333 Hz x 4 B | 2.7 MB/s | gate, demod, Opus |
| VDL2 bins, 7 x 25 kHz x 4 B | 0.7 MB/s | `DumpVdl2ChannelProcessor` |

Under 6 MB/s. The power vector is exported at the noise-floor update rate so `median()` stays
bit-identical to what ships; note `sampledMedian` is sitting unused at
`AirbandFrameProcessor.java:346` if that ever needs to get cheaper.

The pre-trigger threshold is the one genuinely new tuning knob in the design. It must sit below
`squelch.open_db = 16.0` by enough that no carrier rise is missed; 8 dB is a starting guess and
wants measuring against a capture, counting missed utterances against streamed-channel count.

## Axis B -- prototype half-length, and why it is a gate

`RasterFrontEnd.DEFAULT_SEMI_LENGTH` is already 8 and the airband bank is 16. On the board that
choice is not free, because both banks have to fit:

| block | m=8 | m=16 |
| --- | --- | --- |
| voice delay line, 2304 x 2m complex, 16+16 bit | 33 | 66 |
| voice coefficients (prototype is symmetric) | 10 | 19 |
| voice FFT core | ~16 | ~16 |
| 25 kHz bank, m=8, delay + coefficients + FFT | ~20 | ~20 |
| channel state, DMA burst buffers | ~16 | ~16 |
| **total, of 140 BRAM36** | **~95** | **~137** |

**m=16 with both banks will not route.** So axis B has to be settled before any HDL is written, and
it is a host-side measurement on an existing capture.

At 8333 Hz bin spacing m=8 is flat to ~2.9 kHz and -0.5 dB at ~3.3 kHz; m=16 reaches 3.3 and 3.8.
`AirbandAmDemodulator` low-passes at 3750 Hz regardless, so m=8 may cost nothing audible. Measure
it the way the ACARS cutoff was measured -- paired, on one recording, both arms -- rather than off
the response curve.

DSPs are not a constraint either way: the two banks together are ~3 G real ops/s, or **20-30 of
220** at a 200 MHz fabric clock.

## Axis C -- VDL2

Channelization is settled: a second 768-branch bank on the 25 kHz raster, mirroring
`RasterFrontEnd` exactly. ~20 BRAM36, ~10 DSPs, and every 25 kHz channel in the band comes with it.

Do not try synthesising 25 kHz from three voice bins (axis A3 of `RASTER_TEST.md`). It is still an
unsolved filterbank problem and HDL is the wrong place to solve it.

The demodulator is the open part. Production is **42 kHz**, not the 105 kHz the `[vdl2]` comments
in `airband-recorder.toml` still claim -- `DumpVdl2ChannelProcessor.SAMPLES_PER_SYMBOL` is 4. Seven
channels is 294 ksps. Take the measured host cost, multiply by 40-70, and decide:

- **C0 -- demod stays in Java.** If it fits, take it. Nothing to build.
- **C1 -- preamble correlator in the PL, burst tracker in Java.** The correlator is what burns CPU
  on an idle channel; bursts are a tiny duty cycle. A fixed 16-symbol sliding correlation is pure
  dataflow and leaves `sync_threshold`, the matched filter, the phase reference and the fractional
  decision instant editable.
- **C2 -- whole demodulator in the PL.** Entirely feasible: seven channels at 42 kHz against a
  200 MHz clock is ~680 cycles per input sample, so one time-multiplexed datapath would idle, at
  maybe 5-10 DSPs. The cost is not resources, it is that every parameter settled by A/B against
  real air becomes a synthesis run, and the fixed-point precision and decode yield all need
  re-deriving. Only if C1 is not enough.

## What does not go on the board

Being explicit, because "everything on the SDR board" does not survive contact with an A9.

- **VOR and ILS.** Different bands, needs the second AD9361 channel, and each receiver is its own
  resampler down from the full rate. Out of scope.
- **The Swing GUI.** Web UI only. Run with `-Djava.awt.headless=true`; `module-info` keeps
  `requires java.desktop`, which is fine, and `jdk.incubator.vector` only has to stay unloaded.
- **ACARS.** Envelope detection into acarsdec at 12 kHz is much lighter than VDL2 and plausibly
  fits. Measure it with the same multiplier before assuming either way.
- **The `webui` build.** Build on a host, ship the static bundle.

## Changes to Jarband

The seams are mostly already in the right place.

- **`ChannelizedFrameRing`** -- the real rewrite. Dense today: `capacityFrames x branches x 2`
  floats, which at 2304 bins and one second is 153 MB. Becomes a sparse ring over streaming
  channels only, ~5 MB. `replay()` keeps its signature.
- **`AirbandFrameProcessor.process()`** -- splits into a 520 Hz noise-floor and status path and a
  per-streaming-channel path at 8333 Hz. `updateGate`, `openGate`, `closeGate` and `emitRange` are
  untouched, which is the point.
- **`SoapyCaptureReader`** -- a reader over the PL's DMA buffer beside it. `NativeSampleBlock` is
  already a `MemorySegment` wrapper, so an mmap'd buffer drops in.
- **`LiquidPfbAnalyzer`, `PfbConfig`** -- unused on the board. `ChannelPlan` stays: it is what names
  channels and maps frequencies to bins, and the fabric needs that mapping too.

## Order of work

Steps 0-2 need no hardware, and each is useful on its own.

0. **Axis B on an existing capture.** m=8 against m=16, paired, decode and audio. Gates the BRAM
   budget and therefore the whole fabric design.
1. **Jarband on openjdk-21 armhf, headless**, on any armhf machine. Retires the runtime question
   for good and shakes out the `--enable-preview` and incubator-module fallout.
2. **Sparse ring plus split frame processor, host-side**, still fed by the liquid channelizer.
   Prove it produces byte-identical utterances from a recorded capture. This is the bulk of the
   Java work and it de-risks everything after it: if the refactored gate path is identical, the
   only thing left to get wrong is HDL.
3. **VDL2 cost on the A9.** Decides C0/C1/C2.
4. **Vivado**: voice bank, 25 kHz bank, per-bin power, pre-trigger, DDR lookback ring, DMA.

## Open questions

- **No preselector.** 19 MHz of airband with FM broadcast and pagers nearby will desense the
  AD9361. Budget a 118-137 bandpass and measure the noise floor with and without.
- **Timestamping across the DMA boundary.** `capturedNanos` currently comes from the capture
  thread. On the board it has to be derived from a PL sample counter, or the pre-roll and the
  close lookahead drift against wall clock.
- **DDR contention.** 77 MB/s of ring writes plus PS traffic on one controller. Expected to be
  nothing; worth a measurement rather than an assumption.
- **Storage.** Put the history database on a USB SSD, not the microSD, for the write pattern.
- **Pre-trigger threshold.** New knob, no prior art in this tree. Wants the same treatment the
  squelch thresholds got.
