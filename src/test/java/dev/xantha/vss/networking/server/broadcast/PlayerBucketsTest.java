package dev.xantha.vss.networking.server.broadcast;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlayerBucketsTest {
    @Test void matchesSignedRectangleOrderAcrossBothStrategies() {
        var random = new Random(7171);
        var buckets = new PlayerBuckets<Integer>();
        var manual = new HashMap<Long,List<Integer>>();
        for (int i = 0; i < 250; i++) {
            long k = PlayerBuckets.key(random.nextInt(13) - 6, random.nextInt(13) - 6);
            buckets.add(k, i);
            manual.computeIfAbsent(k, ignored -> new ArrayList<>()).add(i);
            int radius = random.nextInt(11);
            var expected = new ArrayList<Integer>();
            for (int x = -radius; x <= radius; x++) for (int z = -radius; z <= radius; z++)
                expected.addAll(manual.getOrDefault(PlayerBuckets.key(x, z), List.of()));
            assertEquals(expected, buckets.candidates(-radius, radius, -radius, radius));
        }
        int min = Integer.MIN_VALUE, max = Integer.MAX_VALUE;
        buckets.add(PlayerBuckets.key(max, min), 250);
        assertEquals(List.of(250), buckets.candidates(max, max, min, min));
        assertEquals(251, buckets.candidates(min, max, min, max).size());
    }
}
