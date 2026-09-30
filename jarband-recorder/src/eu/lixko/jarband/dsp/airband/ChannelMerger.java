package eu.lixko.jarband.dsp.airband;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import eu.lixko.jarband.dsp.airband.AirbandFrameProcessor.AudioSink;
import eu.lixko.jarband.dsp.channelizer.ChannelPlan;
import eu.lixko.jarband.dsp.channelizer.LogicalChannel;

/**
 * Merges the per-SDR channel streams into a single recording identity per airband
 * frequency. Each device runs its own capture/channelize/squelch pipeline untouched;
 * this layer only decides, per frequency, which device gets to record.
 *
 * <p>When several SDRs hear the same frequency, the source with the highest SNR at the
 * moment its squelch confirms open wins and records the whole transmission. The others
 * are suppressed until the owner's gate closes; there is no mid-transmission switching,
 * so recordings never show a seam. A still-open loser re-arbitrates for the slot once the
 * owner releases it.
 *
 * <p>Each {@link #sinkFor} adapter is driven by one SDR's frame-processor thread. Only the
 * cross-source ownership bookkeeping is shared, guarded by a per-slot monitor; forwarding to
 * the downstream sink happens outside the lock.
 */
public final class ChannelMerger {
    private final AudioSink downstream;
    private final int sourceCount;
    private final Object[] slotLocks;
    private final int[] owner;            // SDR index currently recording each slot, or -1 when idle
    private final boolean[][] gateOpen;   // [slot][source] gate-open state
    private final float[][] snrAtOpenDb;  // [slot][source] SNR measured when that source opened

    public ChannelMerger(int slotCount, int sourceCount, AudioSink downstream) {
        this.downstream = downstream;
        this.sourceCount = sourceCount;
        this.slotLocks = new Object[slotCount];
        this.owner = new int[slotCount];
        this.gateOpen = new boolean[slotCount][sourceCount];
        this.snrAtOpenDb = new float[slotCount][sourceCount];
        for (int slot = 0; slot < slotCount; slot++) {
            slotLocks[slot] = new Object();
            owner[slot] = -1;
        }
    }

    /** An {@link AudioSink} for one SDR that maps its local channel ids to global slots. */
    public AudioSink sinkFor(int sourceIndex, int[] localToGlobal) {
        return new SourceSink(sourceIndex, localToGlobal);
    }

    private void open(int source, int slot, float snrDb) {
        synchronized (slotLocks[slot]) {
            gateOpen[slot][source] = true;
            snrAtOpenDb[slot][source] = snrDb;
        }
    }

    /** Returns true if this source owns the slot and should forward its audio. */
    private boolean claim(int source, int slot) {
        synchronized (slotLocks[slot]) {
            if (owner[slot] < 0) {
                owner[slot] = bestOpenSource(slot);
            }
            return owner[slot] == source;
        }
    }

    /** Returns true if this source was the owner, meaning the utterance should close downstream. */
    private boolean release(int source, int slot) {
        synchronized (slotLocks[slot]) {
            gateOpen[slot][source] = false;
            if (owner[slot] == source) {
                owner[slot] = -1;
                return true;
            }
            return false;
        }
    }

    private int bestOpenSource(int slot) {
        boolean[] open = gateOpen[slot];
        float[] snr = snrAtOpenDb[slot];
        int best = -1;
        float bestSnr = Float.NEGATIVE_INFINITY;
        for (int s = 0; s < sourceCount; s++) {
            if (open[s] && snr[s] > bestSnr) {
                bestSnr = snr[s];
                best = s;
            }
        }
        return best;
    }

    private final class SourceSink implements AudioSink {
        private final int source;
        private final int[] toGlobal;

        SourceSink(int source, int[] toGlobal) {
            this.source = source;
            this.toGlobal = toGlobal;
        }

        @Override
        public void openUtterance(int channelId, long unixMillis, float snrAtOpenDb) {
            open(source, toGlobal[channelId], snrAtOpenDb);
        }

        @Override
        public void audio(int channelId, long unixMillis, float[] audio, int length) {
            int slot = toGlobal[channelId];
            if (claim(source, slot)) {
                downstream.audio(slot, unixMillis, audio, length);
            }
        }

        @Override
        public void closeUtterance(int channelId, long unixMillis, float averageSnrDb) {
            int slot = toGlobal[channelId];
            if (release(source, slot)) {
                downstream.closeUtterance(slot, unixMillis, averageSnrDb);
            }
        }
    }

    /** A merged plan (one channel per distinct airband frequency) plus the per-SDR slot maps. */
    public record Merged(ChannelPlan plan, int[][] localToGlobal) {
        public int slotCount() {
            return plan.size();
        }
    }

    /**
     * Builds the global merged plan from the per-SDR plans. Channels are keyed by name (the
     * airband frequency identifier), so the same frequency seen by two SDRs collapses to one
     * global slot. {@code localToGlobal[s][c]} maps SDR {@code s}'s local channel {@code c}
     * to its global slot id.
     */
    public static Merged merge(List<ChannelPlan> plans) {
        var idByName = new LinkedHashMap<String, Integer>();
        var merged = new ArrayList<LogicalChannel>();
        for (ChannelPlan plan : plans) {
            for (LogicalChannel channel : plan.channels()) {
                idByName.computeIfAbsent(channel.name(), name -> {
                    int id = merged.size();
                    merged.add(new LogicalChannel(id, channel.frequencyHz(), channel.pfbBins(), name));
                    return id;
                });
            }
        }
        int[][] localToGlobal = new int[plans.size()][];
        for (int s = 0; s < plans.size(); s++) {
            List<LogicalChannel> channels = plans.get(s).channels();
            int[] map = new int[channels.size()];
            for (int c = 0; c < channels.size(); c++) {
                map[c] = idByName.get(channels.get(c).name());
            }
            localToGlobal[s] = map;
        }
        ChannelPlan mergedPlan = new ChannelPlan(plans.get(0).pfb(), List.copyOf(merged));
        return new Merged(mergedPlan, localToGlobal);
    }
}
