package dev.xantha.vss.networking.server.sending;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RoundRobinPlayerCursorTest {
    private static final UUID FIRST = new UUID(0L, 1L);
    private static final UUID SECOND = new UUID(0L, 2L);
    private static final UUID THIRD = new UUID(0L, 3L);

    @Test
    void advancesTheFirstPlayerAcrossFlushes() {
        RoundRobinPlayerCursor cursor = new RoundRobinPlayerCursor();
        List<UUID> players = List.of(FIRST, SECOND, THIRD);

        assertEquals(0, cursor.startIndex(players));
        cursor.advance(players, 0);
        assertEquals(1, cursor.startIndex(players));
        cursor.advance(players, 1);
        assertEquals(2, cursor.startIndex(players));
        cursor.advance(players, 2);
        assertEquals(0, cursor.startIndex(players));
    }

    @Test
    void onePacketPerFlushStillReachesLastPlayerWhenMiddlePlayersAlternate() {
        RoundRobinPlayerCursor cursor = new RoundRobinPlayerCursor();
        UUID last = new UUID(0L, 4L);
        List<UUID> sent = new ArrayList<>();
        for (int tick = 0; tick < 6; tick++) {
            List<UUID> players = List.of(FIRST, tick % 2 == 0 ? SECOND : THIRD, last);
            int index = cursor.startIndex(players);
            sent.add(players.get(index));
            cursor.advance(players, index);
        }

        assertEquals(List.of(FIRST, THIRD, last, FIRST, last, FIRST), sent);
    }

    @Test
    void departedNextPlayerWrapsOnlyWhenNoSuccessorRemains() {
        RoundRobinPlayerCursor cursor = new RoundRobinPlayerCursor();
        cursor.advance(List.of(FIRST, SECOND, THIRD), 1);

        assertEquals(0, cursor.startIndex(List.of(FIRST, SECOND)));
    }
}
