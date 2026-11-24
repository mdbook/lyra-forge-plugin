package mtgai.encode;

import mtgai.traj.TrajectoryWriter;

/** Immutable observation semantics; selection is explicit, never a process-wide runtime switch. */
public final class ObservationProfile {
    public static final ObservationProfile ENCODER10 = new ObservationProfile(10);
    public static final ObservationProfile ENCODER11 = new ObservationProfile(11);

    private final int version;
    private final int objects;
    private final int library;
    private final int opponent;
    private final int history;
    private final int candidates;

    private ObservationProfile(int version) {
        this.version = version;
        // Single source of wire caps. Do not retain/expose a mutable array or introduce a second cap table.
        final int[] caps = TrajectoryWriter.capsForEncoder(version);
        objects = caps[0];
        library = caps[1];
        opponent = caps[2];
        history = caps[3];
        candidates = caps[4];
    }

    public int version() { return version; }
    public int objects() { return objects; }
    public int library() { return library; }
    public int opponent() { return opponent; }
    public int history() { return history; }
    public int candidates() { return candidates; }
}
