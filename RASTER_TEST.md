# 25 kHz raster: what to build and what to measure

A plan for deciding whether Jarband's two mode-specific wideband front ends should be replaced by
one 25 kHz-raster channelizer, and what the back ends behind it should look like. Everything here
is to be settled on **one full-band 8 MSps recording**, so that every arm sees identical air.

The question is not "does a channelizer work" — the measurements below already say it does. It is
which of four front-end shapes and five back-end variants is worth the rewrite, and whether VDL2
can share the raster without losing decode yield.

## What is already measured

From the ACARS tuning session of 2026-09-02, on this machine, 8 MSps synthetic input for cost and
a 20-minute 480 kHz window capture for decode yield. These are the numbers the plan builds on;
they are the baseline every new arm has to beat.

Wideband cost, in core-seconds per second of signal at 8 MSps:

| stage | core-s/s |
| --- | --- |
| `msresamp` 8 MHz -> 480 kHz (ACARS today) | 0.177 |
| `msresamp` 8 MHz -> 420 kHz (VDL2 today) | 0.176 |
| `firpfbch` 960 branches (airband, already running) | 0.184 |
| `firpfbch` 320 branches, 25 kHz raster, full band | 0.169 |
| polyphase /16 8 MHz -> 500 kHz, 257 taps | 0.102 |
| `firpfbch` 20 branches at 500 kHz | 0.011 |
| ACARS 5-channel chain from the 480 kHz window | 0.031 |
| 5x resample 25 kHz bin -> 12 kHz | 0.003 |

Per-bin response of a 25 kHz `firpfbch` bin, measured by tone sweep, as a function of the
prototype half-length `m`:

| m | flat to | -0.5 dB | neighbour leak at 8.75 kHz | carries |
| --- | --- | --- | --- | --- |
| 4 | ~7 kHz | 8.4 kHz | -21 dB | ACARS only |
| 8 | 8.75 kHz | 9.8 kHz | -66 dB | ACARS + VDL2 |
| 16 | 10 kHz | 11.4 kHz | -85 dB | ACARS + VDL2, with margin |

Cost is nearly flat in both branch count (320: 0.169, 960: 0.184) and `m` (4: 0.142, 16: 0.167),
and the Java-side copies in `LiquidPfbAnalyzer.execute` account for 1%. The bottleneck is inside
liquid — one dot-product call per branch per frame, i.e. one call per input sample — so `m` and the
raster are effectively free design choices. **Pick them for the DSP, not the budget.**

Channel alignment, both modes, against a 25 kHz raster with the SDR at 133.500005 MHz:

| mode | channels | f / 25 kHz | bin-centre error |
| --- | --- | --- | --- |
| ACARS | 131.525 / .550 / .725 / .825 / .850 | 15783, 15786, 15807, 15819, 15822 | +5 Hz |
| VDL2 | 136.725 / .775 / .875 / .975 | 5469, 5471, 5475, 5479 | +5 Hz |

Every channel of both modes is an exact multiple of 25 kHz. The 5 Hz is the deliberate SDR centre
offset and is irrelevant to both detectors.

## The capture

One recording, 8 MSps CS16, centre 133.500005 MHz, **15 minutes minimum**, taken at a time of day
with traffic on both bands. At 32 MB/s that is **28.8 GB** for 15 minutes; check free space before
starting and budget the transfer from the remote receiver.

Two things must be true of it or the whole plan is wasted:

- **Both clusters present.** ACARS spans 131.525-131.850 (325 kHz), VDL2 spans 136.725-136.975
  (250 kHz); they sit 5.45 MHz apart, so only a full-band capture holds both. This is exactly why
  the window dump added for ACARS tuning is not sufficient here.
- **Enough messages to resolve a difference.** The ACARS window capture yielded ~315 messages in
  20 minutes and that was barely enough: sane configurations differed by a handful of decodes, and
  only the paired SNR statistic separated them. Expect to need the paired statistic again, and
  check the VDL2 frame count early — if it is in the tens, extend the recording rather than draw
  conclusions from it.

Take it with `rx_sdr` as in the VDL2 capture notes. Verify before transferring: sample count,
absence of clipping, and a spectrum showing carriers in both clusters.

## Axis A — wideband front-end shape

What turns 8 MSps into channels. This is the axis the rewrite is actually about.

- **A0 — baseline, as shipped.** Two `msresamp` passes, one per mode. 0.353 core-s/s combined.
- **A1 — full-band 320-branch `firpfbch`, 25 kHz raster.** One pass, 0.169, serves both modes and
  every legacy 25 kHz voice channel anywhere in the band. Replaces 0.353 with 0.169.
- **A2 — integer decimation plus a small channelizer.** 8 MHz -> 500 kHz is an exact /16, and
  500 kHz is exactly 20 x 25 kHz, so a polyphase decimator plus a 20-branch channelizer gives the
  raster for 0.113 per window. Two windows are needed (the clusters are 5.45 MHz apart), so 0.226
  — cheaper than A0, dearer than A1, and it does **not** cover voice channels outside the two
  windows. Only wins if the raster stays mode-specific.
- **A3 — ride the existing 960-branch airband PFB.** A 25 kHz channel is exactly three 8333 Hz
  bins, and the measured crossover is power-complementary (-6.02 dB from each of two adjacent
  bins). If three bins can be synthesised into one 25 kHz stream, both modes come for **zero extra
  wideband cost**. Highest payoff, least certain: `AirbandFrameProcessor` currently *averages* the
  three bins at the 8333 Hz frame rate, which does not widen anything, and a correct 3-of-960
  partial synthesis is a filterbank design job, not a plumbing change.

**Measure first, build second.** A3 is worth a half-day spike before A1 or A2 is implemented,
because if it works it makes both of them pointless.

## Axis B — prototype half-length `m`

Only meaningful for A1/A2/A3. Test `m` in {4, 8, 16}. The response table above predicts m=8 is the
smallest that carries VDL2's +/-8.4 kHz; confirm that against decode yield rather than against the
response curve, since the bin response becomes part of the receive filter chain.

## Axis C — ACARS back end

The channel filter is already tuned on real air: **4000 Hz cutoff, 63 taps**, a flat 3600-4500
optimum worth ~0.45 dB over the old 5500 default, collapsing below 3200. Do not re-derive it; carry
it over and check it still holds behind a different front end.

- **C0** — baseline: 480 kHz window -> /10 -> 48 kHz -> FIR -> /4 -> 12 kHz.
- **C1** — 25 kHz bin -> x48/25 -> 48 kHz -> the same FIR -> /4 -> 12 kHz. **Adopted.** Note this is
  not what this plan first wrote (`x12/25` straight to 12 kHz): going to the chain's existing 48 kHz
  intermediate rate instead means the channel filter behind it is bit-identical to C0's, so the
  comparison isolates the front end and nothing else. The first decimation stage, a /10 in C0,
  becomes a /1 and is skipped outright -- a 67-tap no-op at a cutoff of half Nyquist. The second
  stage still rejects everything from 6 kHz up, so nothing that would fold reaches the envelope
  detector unfiltered.

The comparison to watch is not just decode count but **cross-channel ghosts**: the FIR chain
produced zero on 20 minutes of air where acarsdec's own boxcar front end produced seven. Any arm
that reintroduces ghosts is disqualified regardless of its decode count.

**Measured and adopted.** Over the first 600 s of the full-band capture, five channels, m=8, 4000 Hz
/ 63 taps carried across unchanged: **raster 100 real decodes against the window arm's 96, zero
ghosts on both, paired dSNR +0.01 +/- 0.04 dB on the 92 messages both decoded.** That reproduces the
earlier -0.03 +/- 0.01 dB over the full 20 minutes within error, and it is the arm with the first
decimation stage skipped, so bypassing that /1 costs nothing. ACARS now runs off the shared bank and
its own `msresamp` window is gone from the default path. Runs in `acarstune/raster2/`.

## Axis D — VDL2 back end

**Settled 2026-09-02 on the full-band capture. The rate does not matter; what the plan expected to
be free is not, and the reason is not in this document's cost model.** Definitions first, then the
numbers.

The demodulator runs at 105 kHz, 10 samples/symbol. D1 -- keeping the fractional part of the
`gotSync()` parabola and interpolating the decision instant -- is measured, adopted and shipped:
+0.27%, holding on both halves. Everything below is against that as the baseline, 18102 frames on
1200 s.

- **D0** — 420 kHz -> /4 -> 105 kHz, integer symbol clock. Superseded by D1.
- **D1** — fractional decision instant at 105 kHz. **Shipped.**
- **D2** — 25 kHz bin -> x21/5 -> 105 kHz, timing unchanged. **Neutral, adopted as part of A1.**
- **D3** — the bare 25 kHz bin at 50/21 samples/symbol, no resampler anywhere. **Neutral on
  decodes, 16% dearer on CPU after optimising the search. Not adopted, and the code is gone.**
- **D4** — 21 kHz, 2 samples/symbol. **Neutral on decodes with a 16-tap interpolator, dearer still.
  Not adopted, and the code is gone.**

**What shipped out of this: D2, plus the polynomial atan2.** The recorder now runs VDL2 off the
shared 25 kHz raster bank at 105 kHz, with the fast atan2 unconditional. The fractional symbol
clock, the selectable interpolator, the grid search and the per-rate demodulator were removed once
they were measured -- they were the experiment, not a configuration, and leaving them as live
options is exactly the placebo surface this codebase strips. Everything needed to re-derive them is
in this section; the runs are in `abtest_d1234_{full,grid,h1,h2}` and `abtest_d3opt_{full,h1,h2}`.

### What the rate is worth: nothing measurable

| arm | rate | interp | frames | vs D1 | halves |
| --- | --- | --- | --- | --- | --- |
| `os4_f63` | 105 kHz | — | 18102 | baseline | — |
| `a1m8_f63` (D2) | 105 kHz | — | 18110 | +0.04% | sign splits |
| `d3c_f63` (D3) | 25 kHz | cubic | 18124 | +0.12% | sign splits |
| `d3s_f63` (D3) | 25 kHz | sinc | 18090 | -0.07% | sign splits |
| `d4c_f63` (D4) | 21 kHz | cubic | 18076 | -0.14% | agrees, weak |
| `d4s_f63` (D4) | 21 kHz | sinc | 18087 | -0.08% | sign splits |

**Every arm within +/-0.25% of baseline reverses sign between the two 600 s halves, and every arm
at 0.9% or beyond agrees on both.** That is the harness's resolution stated by the data rather than
assumed: about +/-0.2% on a half, and the whole D axis sits under it. Preamble acquisitions are flat
too (24597 at 105 kHz against 24627 at the bin rate), so the low-rate arms are neither hearing nor
missing bursts -- they are decoding the same ones equally well.

This is the expected answer and it is worth saying why, because the eye-loss table below made it
look otherwise. A 25 kHz complex rate is 1.49x the occupied 16.8 kHz, so the bin already holds the
entire signal; resampling it to 105 kHz adds no information, and the bank's own roll-off and folding
happen upstream of the choice. Once the decision instant is interpolated properly, the sample rate
is a container, not a quality.

### The eye-loss table is superseded, and it is what made D3/D4 look attractive

| samples/symbol | quantisation | predicted worst-case eye loss | measured |
| --- | --- | --- | --- |
| 2 (21 kHz) | +/-0.250 T | 3.17 dB | ~0 with a 16-tap interpolator |
| 4 (42 kHz) | +/-0.125 T | 1.32 dB | not run |
| 10 (105 kHz) | +/-0.050 T | 0.47 dB | +0.27% (D1) |

The table ranks the options correctly and overstates every magnitude by about an order of
magnitude. Its real subject is timing *quantisation*, which interpolation removes at any rate; it
says nothing about the rate itself, and reading it as a rate argument is what put D3 and D4 on the
list. The 105 kHz row was already known to be soft -- D1 recovered a tenth of what it predicts --
and the 2-samples/symbol row is now measured at essentially zero.

### The interpolator is a real lever, exactly where the band edge says

VDL2 occupies +/-8.4 kHz, which is 8% of the sample rate at 105 kHz, 34% at the 25 kHz bin and 40%
at 21 kHz. A four-point cubic is exact at the first, adequate at the second and not at the third:

- 25 kHz, cubic vs sinc: 18124 vs 18090, both inside the noise floor. **Cubic is enough here.**
- 21 kHz with a short (13-tap, span-matched) filter: cubic 17931 (**-0.94%, agreeing on both
  halves**), sinc 18105 (+0.02%, splits). **The 16-tap sinc recovers the whole loss.**

So the interpolator only starts to bite once the band edge passes ~40% of the sample rate, and below
105 kHz it must be selectable rather than assumed.

### The channel filter, re-swept at each rate as required

The cutoff is in Hz and carries across rates unchanged, as a property of the signal should: 6500
costs 1.26% at 105 kHz, 1.28% behind the raster, 2.39% at 25 kHz and 3.55% at 21 kHz, while 7800 is
neutral everywhere. **7100 stands at every rate.**

The tap count does not carry, and it moved the opposite way from the prediction in this plan. Held
at 63 taps the filter spans 6.3 symbols at 105 kHz but 26 at the bin rate, and the long one is
*better*: `d3c_f63` +0.12% against `d3c_span` (15 taps, span-matched) -0.25%, and the span-matched
loss is one of the few small deltas that agrees on both halves. The low rate gets a sharper filter
out of the same tap count and that is a small win, not a confound. Carry the cutoff across rates;
re-sweep the taps.

### Cost, which is what actually decides D3 — and the term this plan was missing

**Measure the assembled chain, not the parts.** Adding a standalone channelizer figure to a
standalone demodulator figure gets D2 wrong by 17% (0.267 predicted against 0.228 measured); the
isolated bank bench is memory-bound on its output buffers in a way it is not when demodulators
consume them. The per-stage table below is for attribution only. This is the table that decides:

| whole chain, 7 channels, 8 MSps | core-s/s | vs D2 |
| --- | --- | --- |
| **D2 — bank -> 105 kHz** | **0.228** | 1.00x |
| D2 + fast atan2 | 0.218 | 0.96x |
| D3 — bare 25 kHz bin, as first built | 0.302 | 1.33x |
| D3 + fast atan2 | 0.253 | 1.11x |
| D4 — bank -> 21 kHz + fast atan2 | 0.282 | 1.24x |

**With the same optimisation applied to both, D3 is 16% dearer than D2.** It deletes a resampler and
pays more than it saves.

Per stage, one channel, demodulator on noise (the SEARCHING state, where a channel spends nearly all
its time). Within a session these are reproducible to 1-2%; across sessions the absolute level moves
30-50% with CPU boost state, so only same-session ratios mean anything:

| stage | core-s/s | note |
| --- | --- | --- |
| demod, 105 kHz shipped | 0.0153 | trials are 1.5% of it; the per-sample atan2 another ~10% |
| demod, 105 kHz, fast atan2 | 0.0137 | 0.90x, and decode-identical |
| demod, 25 kHz, as first built | 0.0287 | 1.88x |
| demod, 25 kHz, fast atan2 | 0.0213 | 1.39x |
| demod, 25 kHz, everything but the search | 0.0024 | 0.16x |
| demod, 21 kHz, everything but the search | 0.0020 | 0.13x |

**The cost is the preamble search, and this document has no term for it.** Strip the search out and
the bin-rate demodulator is 0.0024 -- six times cheaper than 105 kHz, exactly as fewer samples and a
shorter filter should be. Put it back and it is 0.0287. At 105 kHz the search is nearly free because
one atan2 per sample is written to a ring and every trial reads sixteen entries back out. At a
fractional rate no two trials want the same point, so nothing caches: sixteen interpolations and
sixteen atan2 per trial, and trials outnumber samples because the stride is a fraction of a symbol
rather than three whole samples. **Any future arm that moves the sample rate must bench the
demodulator; sample counts will mislead.**

### Two optimisations of the search, one of which works

**Polynomial atan2 in the search: free, and worth adopting on its own.** Max error ~1e-5 rad against
a 4 rad^2 trigger threshold and a pi/8 decision margin. On the shipped 105 kHz path it is
**decode-identical -- 18102 frames and 24597 acquisitions, both exactly unchanged** -- and cuts the
whole chain 4%. At the bin rate it is 18126 against 18124, inside the noise floor. This is the same
argument that made the sin/cos LUT irrelevant, and it holds. **It is independent of the raster
question and can be taken whether or not anything else here is.**

**Coarser trial stride: does not work, and the optimum is sharper than the 105 kHz sweep suggested.**
Trial count scales as 1/stride, so this is the only large lever on search cost, and spending it
would have made D3 the cheapest shape available (0.0106, 0.69x the shipped demodulator). Measured
against the 0.30 symbols tuned at 105 kHz, all agreeing on both halves:

| stride (symbols) | frames | vs D1 |
| --- | --- | --- |
| 0.30 | 18126 | +0.13% |
| 0.40 | 17687 | -2.29% |
| 0.50 | 16186 | **-10.58%** |
| 0.70 | 16906 | -6.61% |

**Non-monotonic**, which is the useful part: 0.50 is four points worse than 0.70. This is not graceful
degradation that could be traded against CPU, it is a commensurability effect between the trial
spacing and the symbol grid, and it means the stride cannot be tuned by hill-climbing from 0.30
either. Leave it alone.

**The grid search fails for a different reason and is not a stride effect.** Whole-sample trials
reading each preamble symbol from the nearest sample, with the vertex still sub-sample and the
acquisition and every data decision still exactly interpolated, restore the cache at 0.46x the
shipped demodulator -- and lose **-3.0% at 25 kHz and -9.7% at 21 kHz**, agreeing on the halves, with
acquisitions falling 24627 -> 23464. Rounding puts each preamble symbol up to 0.21 of a symbol out of
place at the bin rate and 0.25 at 21 kHz, and the sync trigger *is* a coherence test, so a
mis-sampled preamble stops triggering rather than merely scoring worse. The loss scales with the
rounding error, which is the signature that confirms the mechanism.

**Unexplored, and the only remaining route to a cheap D3:** a two-stage detector -- a coarse grid
search deliberately over-triggering into fractional confirmation. It would need the coarse stage's
threshold swept low enough to stop missing bursts, and it must not occlude on coarse triggers the
way the current detector occludes on a sync. That is a new detector architecture, not a parameter,
and nothing on this axis is adoptable without measuring it.

## Order of work

1. ~~Take the capture.~~ Done: `vdl2_c133500005_s8000000.cs16`, 20 minutes, 8 MSps.
2. ~~Generalise the window dump off `AcarsProcessor`~~ so a VDL2 window can be pulled off the
   receiver too. Dropped, not done: with A1 adopted the receiver has no window to dump. Both
   replay harnesses derive whatever window they need from the full-band capture instead, which is
   what the capture is for.
3. ~~D1 alone, against A0/D0.~~ Done, +0.27%, shipped.
4. ~~A3 spike.~~ Done: works only with an oversampled `firpfbch2` bank, and costed out it loses to
   A1 because 900 voice channels would each need the channel filter the bank gives them free today.
5. ~~A1 with B in {8, 16}, then C1 and D2.~~ Done: A1 at m=8 adopted, C1 adopted, D2 neutral.
6. ~~D3, then D4.~~ Done, and both closed: decode-neutral, and dearer than what they replace. See
   Axis D above.
7. **A2** only if the decision lands on a mode-specific raster after all. Still moot.

The wideband window front end has since been removed from the receiver outright. It had survived
A1's adoption only as a fallback for three debug features defined on a window rather than a
channel; two of those are gone with it and the third, the raw-I/Q TCP stream, now resamples its own
window and no longer drags the decode path onto it.

## Metrics and decision rules

Cost and per-bin response were measured by `PfbCostBench` and `PfbResponseBench`, and the A3
synthesis spike by `PfbSynthBench` / `Pfb2SynthBench` / `Pfb2ChannelFilterBench`. All five were
deleted once the raster shipped: the geometry they were sweeping is now fixed in `RasterFrontEnd`
(320 branches, m=8), so re-running them would only re-derive a decision already made. Recover them
from history if a future change reopens the bank geometry.

Yield for ACARS from `AcarsFileReplay` plus `acarstune/score.py` (decodes minus cross-channel
ghosts), `compare.py` (paired delta-SNR against a reference arm, SE ~0.03 dB at n~305) and
`pair.py` (which messages each arm won and lost). Yield for VDL2 from `Vdl2FileReplay`.

Decision rules, fixed in advance so the numbers are not read after the fact:

- **Decode counts alone do not decide anything.** On 20 minutes of air, sane ACARS arms landed
  within 308-318 of each other and only ~15 messages differed across the entire cutoff range. Rank
  on the paired statistic; use counts only to confirm that margin turned into messages.
- **A ghost is worse than a miss.** Any arm reporting a transmission on the wrong frequency is out.
- **Adopt a front end** only if it is cheaper than A0 *and* costs no measurable decode yield in
  either mode. Cheaper-but-worse is not a trade worth making here; the CPU is not the constraint.
- **Adopt a back end** on the paired margin, with the count as a sanity check, and re-run the ACARS
  cutoff A/B behind any new front end before trusting the carried-over 4000 Hz.

## Known gaps in the numbers above

To be closed during the work, not assumed away:

- **The NCO is missing from every wideband cost figure.** Both the `msresamp` and the /16 arms were
  benched with input and output centres equal, so neither includes the mix that real operation
  needs. A2 in particular pays it per window at the full 8 MSps. Re-bench with offset tuning on
  before comparing A0 and A2.
- **Cost was measured on synthetic noise**, which is correct for throughput but says nothing about
  cache behaviour with the real block sizes and thread layout of the running recorder.
- **A3's reconstruction quality is entirely unmeasured.** The power-complementary crossover is
  suggestive, not proof; critically-sampled bins are individually aliased and only cancel against a
  matched synthesis.
- ~~**The eye-loss table is analytic**, not measured against this demodulator.~~ Closed, and it
  overstates by roughly 10x at every row -- see Axis D. It should not be used to argue for a rate.
- **The cost model has no term for the preamble search**, which is what decided axis D. Every
  wideband and per-channel figure in this document counts filtering and resampling; the search is
  the largest single cost in a low-rate demodulator and appears nowhere. Any future arm that moves
  the sample rate must bench the demodulator, not infer it from sample counts.
