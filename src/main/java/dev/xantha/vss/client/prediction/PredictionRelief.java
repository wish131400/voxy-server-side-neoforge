package dev.xantha.vss.client.prediction;

/** Immutable worker-computed error summary; planning never scans column grids. */
record PredictionRelief(int maxStep, boolean structure, int spacing, boolean visualSafe, boolean coast,
                        boolean materialSafe) {
    PredictionRelief(int maxStep, boolean structure, int spacing, boolean visualSafe, boolean coast) {
        this(maxStep, structure, spacing, visualSafe, coast, visualSafe);
    }
    PredictionRelief(int maxStep, boolean structure, int spacing, boolean visualSafe) {
        this(maxStep, structure, spacing, visualSafe, false);
    }
    // A legacy error summary alone cannot certify the underlying columns.
    PredictionRelief(int maxStep, boolean structure, int spacing) {
        this(maxStep, structure, spacing, false);
    }

    private static final int MIN_CELLS = 8, MAX_SPACING = 128;

    static PredictionRelief of(PredictionTileManager.PredictionTile tile) {
        if (tile == null) return new PredictionRelief(0, false, 0);
        // Published samples include the positive edges, not the worker's two-sided halo.
        int axis = tile.cellAxis() + 1;
        int spacing = tile.spacingBlocks();
        var samples = tile.samples();
        int jump = 0;
        boolean structure = false;
        if (axis <= 1 || samples == null || samples.length != (long) axis * axis)
            return new PredictionRelief(0, false, spacing);
        var first = samples[0];
        boolean safe = first != null && tile.cellAxis() >= MIN_CELLS && spacing > 0 && spacing <= MAX_SPACING
                && (tile.data() == null || (!tile.data().transientTerrain() && tile.data().parentLod == null));
        boolean exactVolumes = false;
        boolean coast = false;
        int waterLevel = Integer.MIN_VALUE;
        for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
            int i = z * axis + x;
            var sample = samples[i];
            if (sample == null || !sample.hasSurface()) {
                safe = false;
                continue;
            }
            if (safe) {
                // A completed neighbouring chunk can contribute a few exact columns to
                // a staged grid. Retain their entire volume; never use them to justify
                // a coarser lattice. Only the remaining basic columns can be deferred.
                exactVolumes |= sample.volume() != null;
                safe = ordinary(sample, first);
                coast |= sample.fluid() != first.fluid();
                if (sample.hasFluid()) {
                    if (waterLevel != Integer.MIN_VALUE && sample.fluidY() != waterLevel) safe = false;
                    waterLevel = sample.fluidY();
                }
            }
            structure |= sample.structureIndex() != 0;
            if (x > 0) jump = Math.max(jump, difference(sample, samples[i - 1]));
            if (z > 0) jump = Math.max(jump, difference(sample, samples[i - axis]));
        }
        return new PredictionRelief(jump, structure, spacing,
                safe && !structure && !exactVolumes, coast, safe && !structure);
    }

    private static boolean ordinary(ClientColumnSample s, ClientColumnSample first) {
        // Trust the shape, not a uniform biome or palette. Display columns are geometry only;
        // never change their pending flags or promote an unverified raw approximation.
        int surfaceDetails = ClientColumnSample.FLAG_ICE | ClientColumnSample.FLAG_BED_PATCH;
        int allowed = ClientColumnSample.FLAG_SURFACE_ONLY | ClientColumnSample.FLAG_CAPTURED
                | ClientColumnSample.FLAG_TREE_HERE | ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_DISPLAY
                | ClientColumnSample.FLAG_SURFACE_PENDING | ClientColumnSample.FLAG_APPROXIMATE | surfaceDetails;
        if (s.approximate() && !s.surfacePending() && (s.flags() & ClientColumnSample.FLAG_DISPLAY) == 0) return false;
        if ((s.flags() & ~allowed) != 0 || s.cityGround()
                || s.volume() != null && ((s.flags() & ~surfaceDetails) != 0 || s.volume().highestSolid() < 0
                        || s.volume().top(s.volume().highestSolid()) != s.surfaceY())
                || s.floating() || s.lowerTop() != ClientColumnSample.NO_SPAN
                || s.lowerBottom() != ClientColumnSample.NO_SPAN || s.spanFloor() != ClientColumnSample.NO_SPAN
                || s.surfaceY() <= ClientColumnSample.NO_SPAN || s.surfaceY() >= Short.MAX_VALUE
                || s.biomeIndex() < 0 || s.topBlockIndex() < 0 || s.captured() != first.captured()
                || (s.topBlockIndex() == ClientColumnSample.NO_BLOCK && !s.surfaceOnly())) return false;
        if (s.fluid() == 0) return s.fluidY() == s.surfaceY();
        return s.fluid() == 1 && s.hasFluid() && s.fluidY() < Short.MAX_VALUE && !s.snow();
    }

    private static int difference(ClientColumnSample a, ClientColumnSample b) {
        if (b == null || !b.hasSurface()) return 0;
        return (int)Math.min(Integer.MAX_VALUE, Math.abs((long)a.surfaceY() - b.surfaceY()));
    }

    boolean needsRefinement() { return structure || maxStep > Math.max(8, spacing); }
}
