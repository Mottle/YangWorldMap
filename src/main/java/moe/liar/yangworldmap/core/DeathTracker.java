package moe.liar.yangworldmap.core;

import java.util.UUID;

/** Tracks one death until revival, independently of waypoint persistence. */
public final class DeathTracker {
    public record Transition(String createdEventId, String revivedEventId) {}

    private String currentEventId;

    /** Restore the event represented by a waypoint whose deathPending flag is set. */
    public void restore(String eventId) {
        currentEventId = eventId;
    }

    public void reset() {
        currentEventId = null;
    }

    /** A dead player can be observed before the death screen is displayed. */
    public Transition update(boolean alive, boolean deathScreen, boolean autoCreate) {
        if (alive) {
            String revived = currentEventId;
            currentEventId = null;
            return new Transition(null, revived);
        }
        if (deathScreen && autoCreate && currentEventId == null) {
            currentEventId = UUID.randomUUID().toString();
            return new Transition(currentEventId, null);
        }
        return new Transition(null, null);
    }
}
