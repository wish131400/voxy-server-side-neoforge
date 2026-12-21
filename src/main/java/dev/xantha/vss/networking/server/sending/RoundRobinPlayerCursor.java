package dev.xantha.vss.networking.server.sending;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

final class RoundRobinPlayerCursor {
    private UUID nextPlayerId;

    int startIndex(List<UUID> playerIds) {
        if (nextPlayerId == null) {
            return 0;
        }
        // QueuedColumnSender sorts by UUID. If the next queue disappears, resume at its successor.
        int index = Collections.binarySearch(playerIds, nextPlayerId);
        int next = index >= 0 ? index : -index - 1;
        return next < playerIds.size() ? next : 0;
    }

    void advance(List<UUID> playerIds, int currentIndex) {
        if (playerIds.isEmpty()) {
            nextPlayerId = null;
            return;
        }
        nextPlayerId = playerIds.get((currentIndex + 1) % playerIds.size());
    }

    void reset() {
        nextPlayerId = null;
    }
}
