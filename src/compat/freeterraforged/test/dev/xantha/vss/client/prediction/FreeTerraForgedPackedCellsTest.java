package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockStatic;

import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.*;

/** Cells of tiles that unpack a new cell for every lookup, as ReTerraForged's finished tiles do from 0.0.10 on. */
public class FreeTerraForgedPackedCellsTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    public record Cell(int x, int z, int lookup) { }

    public static final class PackedContext { public final PackedStorage cache = new PackedStorage(); }

    public static final class PackedStorage {
        int provides, lookups;
        boolean deferred;
        public PackedTile provideAtChunk(int chunkX, int chunkZ) {
            provides++;
            if (deferred) throw new PredictionWorkDeferred();
            return new PackedTile(this);
        }
    }

    public record PackedTile(PackedStorage storage) {
        public synchronized Cell lookup(int x, int z) { return new Cell(x, z, ++storage.lookups); }
        public void read(int x, int z, Cell into) { throw new AssertionError("only tells that the tile is packed"); }
    }

    public static final class WholeContext { public final WholeStorage cache = new WholeStorage(); }

    public static final class WholeStorage {
        int lookups;
        public WholeTile provideAtChunk(int chunkX, int chunkZ) { return new WholeTile(this); }
    }

    public record WholeTile(WholeStorage storage) {
        public Cell lookup(int x, int z) { return new Cell(x, z, ++storage.lookups); }
    }

    private static FreeTerraForgedCells cells(Object context) throws ReflectiveOperationException {
        try (var variant = mockStatic(FreeTerraForgedVariant.class)) {
            variant.when(() -> FreeTerraForgedVariant.fromClass(context.getClass())).thenReturn(FreeTerraForgedVariant.LEGACY);
            return new FreeTerraForgedCells(context);
        }
    }

    @Test void aThreadUnpacksAColumnOnceUntilItAsksForAnother() throws Exception {
        var context = new PackedContext();
        var cells = cells(context);
        Object first = cells.cellAt(-5, 18);
        assertEquals(new Cell(-5, 18, 1), first);
        assertSame(first, cells.cellAt(-5, 18));
        assertEquals(1, context.cache.lookups);
        assertEquals(2, context.cache.provides, "each read still asks for the tile");
        assertEquals(new Cell(18, -5, 2), cells.cellAt(18, -5));
        assertEquals(new Cell(-5, 18, 3), cells.cellAt(-5, 18));
        assertEquals(new Cell(-5, 18, 4), CompletableFuture.supplyAsync(() -> cells.cellAt(-5, 18)).get(), "another thread's own");
    }

    @Test void aTileThatHasToBeWaitedForIsNotAnsweredFromTheLastCell() throws Exception {
        var context = new PackedContext();
        var cells = cells(context);
        cells.cellAt(3, 4);
        context.cache.deferred = true;
        assertThrows(PredictionWorkDeferred.class, () -> cells.cellAt(3, 4));
        assertThrows(PredictionWorkDeferred.class, () -> cells.load(3, 4));
    }

    @Test void loadingATileUnpacksNothing() throws Exception {
        var context = new PackedContext();
        cells(context).load(3, 4);
        assertEquals(1, context.cache.provides);
        assertEquals(0, context.cache.lookups);
    }

    @Test void aTileThatHoldsItsCellsIsAskedEachTime() throws Exception {
        var context = new WholeContext();
        var cells = cells(context);
        assertEquals(new Cell(3, 4, 1), cells.cellAt(3, 4));
        assertEquals(new Cell(3, 4, 2), cells.cellAt(3, 4));
    }
}
