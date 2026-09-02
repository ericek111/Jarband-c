#!/bin/bash
# Launch acarsdec against the FIFO Jarband writes ACARS channel audio to.
# Either order of startup works: opening a FIFO blocks until both ends are present.
#
# Everything here is an env var override, and any extra acarsdec arguments are passed through:
#   FREQS='131.525;131.725' ./scripts/acars_run.sh --output native:udp:host=feed,port=5555 -e
set -u

BASE=${BASE:-/home/csgo/claude/dsp}
ACARSDEC=${ACARSDEC:-$BASE/acarsdec-build/build/acarsdec}
FIFO=${FIFO:-$BASE/Jarband-git/acars-audio.fifo}        # named pipe; must match acars.fifo_path
FORMAT=${FORMAT:-0x6}                                    # libsndfile subtype: 0x6 float32, 0x2 s16
# Channel frequencies in MHz, ';'-separated, in the same order as acars.frequencies_hz.
# Sets the count of interleaved channels, and labels the output -- the labelling half needs
# scripts/acarsdec-sndfile-freqs.patch; set FREQS='' to run a stock acarsdec, which rejects
# unknown sndfile parameters. CHANNELS then has to be given instead.
FREQS=${FREQS:-"131.525;131.550;131.725;131.825;131.850"}
STATION=${STATION:-EB-LZIB}
LOG=${LOG:-jar_acars.log}                                # rotated daily, like jar_vdl2.log
ROTATE=${ROTATE:-daily}                                  # none, hourly, daily

export LD_LIBRARY_PATH=$BASE/local/lib:${LD_LIBRARY_PATH:-}

if [ -n "$FREQS" ]; then
  CHANNELS=${CHANNELS:-$(awk -F';' '{print NF}' <<< "$FREQS")}
  SNDFILE="file=$FIFO,subtype=$FORMAT,channels=$CHANNELS,freqs=$FREQS"
else
  CHANNELS=${CHANNELS:?set CHANNELS when FREQS is empty}
  SNDFILE="file=$FIFO,subtype=$FORMAT,channels=$CHANNELS"
fi

# Messages go to a rotated text log, the counterpart of vdl2_jarband.sh's jar_vdl2.log.
# LOG=- sends them to stdout instead; add more --output arguments on the command line for
# feeds (native:udp for acarshub/airframes, monitor, json:file, ...) -- acarsdec accepts several.
if [ "$LOG" = "-" ]; then
  OUTPUT=${OUTPUT:-full:file:path=-}
else
  OUTPUT=${OUTPUT:-full:file:path=$LOG,rotate=$ROTATE}
fi

exec "$ACARSDEC" \
    --sndfile "$SNDFILE" \
    -i "$STATION" \
    --output "$OUTPUT" \
    "$@"
