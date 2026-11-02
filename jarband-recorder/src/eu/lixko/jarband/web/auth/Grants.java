package eu.lixko.jarband.web.auth;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * What a key may do. A granted channel can be listed and listened to live; the flags add
 * features on top of that, and history and marks still only reach granted channels.
 *
 * @param channels the granted channel names, or {@code null} for every channel, including
 *                 channels added to the plan later
 */
public record Grants(Set<String> channels, boolean history, boolean waterfall, boolean marks,
                     boolean delegate) {
    public static final Grants ALL = new Grants(null, true, true, true, true);
    public static final Grants NONE = new Grants(Set.of(), false, false, false, false);

    public Grants {
        channels = channels == null ? null : Set.copyOf(channels);
    }

    public boolean allChannels() {
        return channels == null;
    }

    public boolean canSee(String channel) {
        return channels == null || channels.contains(channel);
    }

    /** Whether everything in {@code this} is also in {@code other}. */
    public boolean isSubsetOf(Grants other) {
        if (other.channels != null && (channels == null || !other.channels.containsAll(channels))) {
            return false;
        }
        return (!history || other.history)
                && (!waterfall || other.waterfall)
                && (!marks || other.marks)
                && (!delegate || other.delegate);
    }

    public Grants intersect(Grants other) {
        Set<String> both;
        if (channels == null) {
            both = other.channels;
        } else if (other.channels == null) {
            both = channels;
        } else {
            both = new TreeSet<>(channels);
            both.retainAll(other.channels);
        }
        return new Grants(both,
                history && other.history,
                waterfall && other.waterfall,
                marks && other.marks,
                delegate && other.delegate);
    }

    /** The channel names in a stable order, or {@code ["*"]} for every channel. */
    public List<String> channelList() {
        return channels == null ? List.of("*") : List.copyOf(new TreeSet<>(channels));
    }
}
