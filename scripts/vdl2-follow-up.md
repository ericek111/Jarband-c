# VDL2 changes awaiting verification

These changes have not been built, tested, replayed, or profiled as part of implementation.
Decode-rate and CPU gains remain unmeasured.

## Implemented

- Explicit `Vdl2SymbolSink.endBurst` flushes committed symbols at completion, rejection, external
  reset, and close. Socket batch limits apply immediately after appending, and each batch uses
  one write for its header and payload. The default batch size and wire version are unchanged.
- At oversample 1, the decimation FIR is replaced by a 31-sample complex delay. This retains
  the FIR's group delay; its tiny floating-point off-centre coefficients are no longer evaluated.
- Cubic interpolation weights are computed once per acquisition. Payload interpolation runs
  only at symbol instants, as does symbol power calculation. Integer decisions also use the
  history primed at acquisition. Search power is converted to dB for status reporting, and the noise
  floor used in burst metadata is converted once at acquisition.
- While synced, the demodulator retains the last lookahead interval plus the one-sample decision
  delay. After the local tracker ends or rejects the burst, those filtered samples are searched
  again with their original timestamps. Reset requires a fresh preamble-length history, avoiding
  trials against stale samples from before the burst. Recovery is enabled by default and can
  be disabled in the replay detector configuration.
- The synthetic benchmark defaults to full RC. It stops comparing at the first burst boundary,
  reports missing symbols and missed acquisitions, and includes both in payload loss. It reports
  acquisition, completeness, and exact first-nine-symbol rates separately. Native trial buffers
  are released after each trial instead of accumulating for an entire sweep.

## Later comparison

Use the same full-band capture and decoder build for both revisions. Record the actual runtime
configuration; the older `RASTER_TEST.md` numbers describe a different demodulator rate and tuning.

`Vdl2FileReplay recovery=compare` creates recovery-disabled and recovery-enabled cells for each
front end. Pass the same argument to `list=1` to discover the cells before starting decoders.
`recovery=on` (the default) and `recovery=off` select just one arm. This comparison isolates recovery;
it does not disable the other changes or restore the old stale-history search behavior.

For a full before/after comparison, compare revisions with identical receiver settings. Pair valid
AVLC frames by frequency and content, and compare capture halves and additional recordings.
Count acquisitions and decoded bursts separately from AVLC frames. Report worker/socket drops,
missing payload, and delayed delivery separately from RF decoding failures.

Measure CPU after warmup on the same machine and session, including the channelizer, demodulator,
socket output, and decoder. Also attribute time to the demodulator itself. Recovery adds sample
storage during bursts and a short search after each burst; that cost must be included.

Exercise burst ends, bad headers, closely spaced bursts, block boundaries, truncated input,
larger socket batches, and shutdown. Check that recovery neither duplicates decoded frames nor
changes their sample-derived timestamps. The delay-line replacement should preserve alignment,
but floating-point equivalence near decision thresholds must be measured rather than assumed.

The synthetic harness remains a demodulation benchmark, not an end-to-end decoder test: its payload
has no RS or AVLC encoding, its length header intentionally exceeds the generated payload, and an
acquisition is not independently classified as correctly timed. Its SER is conditional on emitted
first-burst symbols; `loss%` additionally counts every missing expected symbol as an error. A
complete first burst may still contain errors. Add encoded bursts and clock-mismatch cases before
using it to evaluate those aspects of the decoder.

Reliability transmission, erasure-decoder changes, adaptive timing, and length-aware changes to
the backward reference remain separate experiments. The current filter and decision feedback
parameters are unchanged.
