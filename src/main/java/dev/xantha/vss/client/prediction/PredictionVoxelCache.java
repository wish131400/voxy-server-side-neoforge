package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;

/** Stable CPU voxel records. Renderer mappings, source proofs and GPU handles are session-local. */
final class PredictionVoxelCache {
    // Version 12 retains staged surface progress, including the sampling halo.
    static final class Incompatible extends IOException {
        final boolean settings;
        Incompatible(String message, boolean settings) { super(message); this.settings = settings; }
    }

    static final int VERSION = 12;
    // Only final templates use this schema. Bump it if placement semantics change.
    static final int CROWNS_ONLY_VERSION = 13;
    static final int DIMENSION_CANOPY_VERSION = 22;
    // Rebuild old surface selectors without discarding terrain or completed Nether/End work.
    static final int TEMPLATE_VERSION = 23;
    static boolean templateVersion(int version) {
        return version >= CROWNS_ONLY_VERSION && version <= TEMPLATE_VERSION;
    }

    static boolean validTemplates(PredictionVoxySource.Tile tile) {
        return tile.approximateDecorations() && tile.surfaceComplete() && tile.span() <= 1024
                // A terrain upgrade may retain the last fully placed crowns. Keep their
                // original step so a warm restore still schedules the finer replacement.
                && tile.decorationStep() >= tile.step() && tile.decorationStep() <= 128
                && Integer.bitCount(tile.decorationStep()) == 1 && tile.decorationStep() <= tile.span() && tile.cityFeatures() >= 0
                && validTemplatePartition(tile);
    }

    private static boolean validTemplatePartition(PredictionVoxySource.Tile tile) {
        int remaining = tile.features().size() - tile.cityFeatures();
        if (tile.templateFeatures() < 0 || tile.templateFeatures() > remaining) return false;
        if (tile.templateFeatures() == remaining) return true;
        if (!PredictionTemplateStructures.eligible(tile.span(), tile.decorationStep())) return false;
        // Only clipped, one-column structure runs may follow the scattered crowns.
        var boxes = tile.boxes();
        for (int i = tile.cityFeatures() + tile.templateFeatures(); i < boxes.size(); i++) {
            int x = boxes.coordinate(i, 0), z = boxes.coordinate(i, 2);
            if (x < 0 || z < 0 || x >= tile.span() || z >= tile.span()
                    || boxes.coordinate(i, 3) != x + 1 || boxes.coordinate(i, 5) != z + 1) return false;
        }
        return true;
    }
    static final int SURFACE_PREVIEW_VERSION = 1 << 21;
    static final int FEATURE_PAGE_SIZE = 4096, MAX_FEATURES = 2_097_152;
    private static final int MAX_STATES = 262_144, MAX_RUNS = 1_048_576;
    private static long tagGeneration = -1;
    private static byte[] tags;
    private static final Set<PredictionDiskCache> RENUMBERED = Collections.newSetFromMap(new WeakHashMap<>());
    // First half of the 32-byte catalog field. The second half holds the feature numbering.
    private static final int TEMPLATE_BYTES = 16;

    // Only built-in routes binding BOTH full content digests can replace a transport fingerprint.
    static final java.util.regex.Pattern CONTENT_ROUTE = java.util.regex.Pattern.compile(
            "session-block-mappings-r1:(?:aquifer-material-r1:density-preview-height-r1:)?"
            + "(?:ftf-runtime-surface-r1:)?(?:" + PredictionBackendSelection.RTF_FEATURES + ")?(?:terrain-surface-context-r2:)?"
            + "(?:" + PredictionBackendSelection.COMPAT_WORLDGEN + "|" + PredictionBackendSelection.STAGED_WORLDGEN
            + "):([0-9a-f]{64}):[0-9a-f]{64}");
    // PredictionLodContext.cacheIdentity ends every LOD source's namespace with the digests of its generator and registries.
    private static final java.util.regex.Pattern LOD_ROUTE = java.util.regex.Pattern.compile(
            "session-block-mappings-r1:.+:capture-palette-r2:.*:-?[0-9]+:[0-9]+:([0-9a-f]{64}):[0-9a-f]{64}");

    static byte[] identity(ClientTerrainSampler sampler) {
        try {
            var p = sampler.profile();
            String namespace = sampler.predictionCacheNamespace();
            var route = (sampler instanceof PredictionLodSampler ? LOD_ROUTE : CONTENT_ROUTE)
                    .matcher(namespace == null ? "" : namespace);
            String generator = null;
            boolean contentBound = false;
            byte[] data = p.generatorData();
            if (data.length != 0) {
                var templates = sampler.decorationContext().structureTemplates();
                boolean eligible = (templates == null || templates.size() == 0 || templates.has("_vss_catalog"))
                        && sampler.terrainBackendOverride() == null && route.matches();
                // Reuse only a digest from this profile's own decoder, never one parsed from a namespace.
                if (eligible && sampler.decodedGeneratorHash != null && sampler.decodedGeneratorHash.equals(route.group(1))) {
                    generator = sampler.decodedGeneratorHash;
                    contentBound = true;
                } else {
                    byte[] raw = dev.xantha.vss.common.processing.LodByteCompression.decompress(data,
                            p.generatorCompression(), p.generatorRawSize(),
                            dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.MAX_GENERATOR_RAW_BYTES);
                    var json = com.google.gson.JsonParser.parseString(new String(raw, StandardCharsets.UTF_8));
                    generator = dev.xantha.vss.common.worldgen.WorldgenJson.cacheSha256(json);
                    contentBound = eligible && json.isJsonObject() && !json.getAsJsonObject().has("vss_biome_chain")
                            && generator.equals(route.group(1));
                    // Opaque backends may care about the exact payload. Retain the previous
                    // FTF exception only for snapshots with an explicit runtime section.
                    if (!contentBound && !(json.isJsonObject() && json.getAsJsonObject().has("vss_freeterraforged_runtime")))
                        generator = PredictionCacheStorage.digest(data);
                }
            }
            // Frame variable-length fields separately, including opaque backend names.
            var fields = new com.google.gson.JsonArray();
            fields.add(p.seed()); fields.add(p.dimension().toString());
            fields.add(p.minY()); fields.add(p.height());
            fields.add(p.generatorType()); fields.add(p.generatorSettings());
            fields.add(namespace); fields.add(generator); fields.add(sampler.floatingTerrain());
            if (!contentBound) fields.add(p.fingerprint());
            var hash = MessageDigest.getInstance("SHA-256");
            hash.update(dev.xantha.vss.common.worldgen.WorldgenJson.bytes(fields));
            return hash.digest(tagIdentity());
        } catch (IOException | com.google.gson.JsonParseException invalid) {
            throw new IllegalArgumentException("Invalid generator cache identity", invalid);
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static synchronized byte[] tagIdentity() throws java.security.NoSuchAlgorithmException {
        long generation = PredictionVegetationTraits.generation();
        if (tags == null || generation != tagGeneration) {
            tags = currentTagIdentity();
            tagGeneration = generation;
        }
        return tags;
    }

    // Read the registry again on a tag packet. The generation cache still describes the old data.
    static byte[] currentTagIdentity() {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            // Sort names, never registry IDs. Stable across packet order and numeric ID changes.
            BuiltInRegistries.BLOCK.getTags().sorted(Comparator.comparing(p -> p.getFirst().location().toString()))
                    .forEach(pair -> {
                        hash.update(("#" + pair.getFirst().location()+"\n").getBytes(StandardCharsets.UTF_8));
                        pair.getSecond().stream().map(h -> BuiltInRegistries.BLOCK.getKey(h.value()).toString())
                                .sorted().forEach(name -> hash.update((name+"\n").getBytes(StandardCharsets.UTF_8)));
                    });
            return hash.digest();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    /**
     * Client: the catalog field of the records that contain plants. A change of the numbering alone can be told from one
     * of the templates, because only then does the terrain in a voxel record stay in use.
     * @param catalog SHA-256 of the template catalog in hex, or null without one
     * @param numbering SHA-256 of the server's feature numbering in hex, or null when the client sorts for itself
     * @return 64 hex digits: the catalog itself without a numbering. Null when there is neither
     */
    static String plantIdentity(String catalog, String numbering) {
        if (numbering == null) return catalog;
        int digits = 2 * TEMPLATE_BYTES;
        return (catalog == null ? "0".repeat(digits) : catalog.substring(0, digits)) + numbering.substring(0, 64 - digits);
    }

    private static byte[] templateHalf(byte[] catalog) {
        return catalog == null ? new byte[TEMPLATE_BYTES] : Arrays.copyOf(catalog, TEMPLATE_BYTES);
    }

    /** A server may number its features differently each time it starts, so this is no fault: one line for each opened cache. */
    private static void reportRenumbered(PredictionDiskCache disk, PredictionTileKey key) {
        synchronized (RENUMBERED) { if (!RENUMBERED.add(disk)) return; }
        dev.xantha.vss.common.VSSLogger.info("VSS keeps the saved distant terrain and plants it again, because the numbers of the server's features changed: dimension="
                + key.dimension().location());
    }

    /** Compare live immutable publications without serializing or retaining retired payloads. */
    static boolean sameContent(PredictionTile left,PredictionTile right) {
        if(left==null)return false;
        var a=left.data().voxyTile;var b=right.data().voxyTile;
        return a.axis()==b.axis() && a.span()==b.span() && a.surfaceComplete()==b.surfaceComplete()
                && left.data().completedTemplates == right.data().completedTemplates
                && a.approximateDecorations()==b.approximateDecorations()
                && a.decorationStep()==b.decorationStep() && a.templateFeatures()==b.templateFeatures()
                && a.cityFeatures()==b.cityFeatures() && left.depthBound().equals(right.depthBound())
                && (left.heights()==left.groundHeights())==(right.heights()==right.groundHeights())
                && Arrays.equals(left.heights(),right.heights()) && Arrays.equals(left.groundHeights(),right.groundHeights())
                && Arrays.equals(left.samples(),right.samples())
                && Arrays.equals(left.data().surfaceRefinement,right.data().surfaceRefinement)
                && Arrays.equals(a.columns(),b.columns())
                && a.boxes().equals(b.boxes());
    }

    static PredictionTile persistable(PredictionTile tile, PredictionDecorationRange window) {
        var data = tile.data();
        var voxels = data.voxyTile;
        if ((!voxels.approximateDecorations() || data.completedTemplates && validTemplates(voxels)) && (!(voxels.surfaceComplete() || voxels.hasVegetation())
                || window.contains(voxels.baseX(), voxels.baseZ(), voxels.span()))) return tile;

        // Discard provisional or clipped vegetation without losing the city prefix.
        var terrain = terrainOnly(voxels);
        var payload = PredictionVoxelData.forVoxy(terrain);
        payload.surfaceRefinement = data.surfaceRefinement;
        payload.retainedSampleObjects = data.retainedSampleObjects;
        payload.retainedVolumeBytes = data.retainedVolumeBytes;
        return new PredictionTile(tile.key(), tile.heights(), tile.groundHeights(), tile.samples(),
                payload, tile.depthBound(), tile.generatedAtNanos(), tile.revision(), tile.cellAxis(),
                tile.spacingBlocks(), tile.scopeOnly());
    }

    private static PredictionVoxySource.Tile terrainOnly(PredictionVoxySource.Tile voxels) {
        var structures = new PredictionVoxyBoxes.Builder();
        structures.addRange(voxels.features(), 0, voxels.cityFeatures());
        return new PredictionVoxySource.Tile(voxels.key(), voxels.baseX(), voxels.baseZ(),
                voxels.span(), voxels.axis(), voxels.step(), voxels.columns(), structures.build(),
                voxels.terrainBytes(), false, voxels.cityFeatures());
    }

    static boolean improves(Data saved, PredictionTile resident) {
        if (resident == null) return true;
        if (saved.voxels().axis() != resident.cellAxis()) return saved.voxels().axis() > resident.cellAxis();
        return quality(saved) > quality(resident);
    }

    record Data(PredictionVoxySource.Tile voxels, int[] heights, int[] groundHeights,
                ClientColumnSample[] samples, PredictionDepthBound bounds, byte[] cacheIdentity,
                ClientColumnSample[] refinement, boolean completedTemplates) {
        Data(PredictionVoxySource.Tile voxels, int[] heights, int[] groundHeights, ClientColumnSample[] samples,
             PredictionDepthBound bounds, byte[] cacheIdentity, ClientColumnSample[] refinement) {
            this(voxels, heights, groundHeights, samples, bounds, cacheIdentity, refinement, false);
        }
        Data forMode(boolean templatesOnly) {
            if (!completedTemplates || templatesOnly) return this;
            return new Data(terrainOnly(voxels), heights, groundHeights, samples, bounds, null, refinement);
        }
        Data(PredictionVoxySource.Tile voxels,int[] heights,int[] groundHeights,ClientColumnSample[] samples,PredictionDepthBound bounds,byte[] cacheIdentity) {
            this(voxels,heights,groundHeights,samples,bounds,cacheIdentity,null);
        }
        Data(PredictionVoxySource.Tile voxels,int[] heights,int[] groundHeights,ClientColumnSample[] samples,PredictionDepthBound bounds) {
            this(voxels,heights,groundHeights,samples,bounds,null);
        }
        static Data snapshot(PredictionTile tile) {
            return new Data(tile.data().voxyTile, tile.heights().clone(),
                    tile.groundHeights() == tile.heights() ? null : tile.groundHeights().clone(),
                    tile.samples().clone(), tile.depthBound(), null,
                    tile.data().surfaceRefinement == null ? null : tile.data().surfaceRefinement.clone(),
                    tile.data().completedTemplates);
        }
        PredictionTile restore(long revision, boolean scopeOnly) {
            return restore(revision,scopeOnly,null);
        }
        PredictionTile restore(long revision, boolean scopeOnly, PredictionTile previous) {
            var result = voxels.retainFeatures(previous == null ? null : previous.data().voxyTile);
            var depth = result == voxels ? bounds : new PredictionDepthBound(
                    Math.min(bounds.minY(),previous.depthBound().minY()),
                    Math.max(bounds.maxY(),previous.depthBound().maxY()));
            var payload = PredictionVoxelData.forVoxy(result);
            if(result==voxels)payload.cacheContentIdentity=cacheIdentity;
            payload.completedTemplates = result == voxels ? completedTemplates
                    : previous.data().completedTemplates && validTemplates(result);
            payload.surfaceRefinement = refinement;
            var progress = refinement == null ? new ClientColumnSample[0] : refinement;
            payload.retainedSampleObjects = PredictionSampleCompaction.compact(samples,progress);
            payload.retainedVolumeBytes = PredictionSampleCompaction.volumeBytes(samples,progress);
            return new PredictionTile(voxels.key(), heights, groundHeights == null ? heights : groundHeights,
                    samples, payload, depth, System.nanoTime(), revision, voxels.axis(), voxels.step(), scopeOnly);
        }
    }

    static int quality(Data data) {
        return quality(data.voxels(),data.completedTemplates(),data.refinement() == null ? data.samples() : data.refinement());
    }
    static int quality(PredictionTile tile) {
        return quality(tile.data().voxyTile,tile.data().completedTemplates,tile.data().surfaceRefinement == null ? tile.samples() : tile.data().surfaceRefinement);
    }
    private static int quality(PredictionVoxySource.Tile tile, boolean templates, ClientColumnSample[] progress) {
        int complete = 0;
        for (var sample : progress) if (sample != null && !sample.surfacePending()) complete++;
        // Finished publications release their halo. Compare them as a complete full grid,
        // otherwise a nearly finished saved halo could outrank the cropped final samples.
        if (!PredictionSurfaceRefinement.pending(progress)) complete=(tile.axis()+2)*(tile.axis()+2);
        return tile.axis() * PredictionSurfaceRefinement.QUALITY_STRIDE * 2 + complete * 2
                + (tile.surfaceComplete() && (!tile.approximateDecorations() || templates && validTemplates(tile)) ? 1 : 0);
    }

    private static void validateSnapshot(Data data) throws IOException {
        if (data.completedTemplates() ? !validTemplates(data.voxels()) : data.voxels().approximateDecorations())
            throw new IOException("Provisional decorations are session-local");
    }

    static void write(DataOutputStream out, Data data, int settings, byte[] identity, byte[] catalog,
                      PredictionDiskCache disk) throws IOException {
        var tile = data.voxels();
        validateSnapshot(data);
        out.writeInt(tile.axis()); // The region index can probe this without decompressing the record.
        out.writeInt(settings); out.write(identity);
        out.writeBoolean(catalog != null); if (catalog != null) out.write(catalog);
        writeBody(out, data, disk);
    }

    /** Hash the canonical body while writing it once on the disk worker. */
    static void writeAndDigest(DataOutputStream out, Data data, int settings, byte[] identity, byte[] catalog,
                               PredictionDiskCache disk, PredictionVoxelData payload) throws IOException {
        var tile = data.voxels();
        validateSnapshot(data);
        out.writeInt(tile.axis()); out.writeInt(settings); out.write(identity);
        out.writeBoolean(catalog != null); if (catalog != null) out.write(catalog);
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(java.nio.ByteBuffer.allocate(41).putInt(tile.axis()).array());
            var body = new DataOutputStream(new BufferedOutputStream(
                    new java.security.DigestOutputStream(out, digest), 32 * 1024));
            writeBody(body, data, disk);
            body.flush();
            payload.cacheContentIdentity = digest.digest();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static void writeBody(DataOutputStream out, Data data, PredictionDiskCache disk) throws IOException {
        var tile = data.voxels();
        out.writeInt(tile.span()); out.writeBoolean(tile.surfaceComplete()); out.writeInt(tile.cityFeatures());
        if (data.completedTemplates()) {
            out.writeInt(tile.decorationStep());
            out.writeInt(tile.templateFeatures());
        }
        out.writeInt(data.bounds().minY()); out.writeInt(data.bounds().maxY());
        var states = new LinkedHashMap<BlockState, Integer>();
        var biomes = new LinkedHashMap<String, Integer>();
        for (var column : tile.columns()) {
            biomes.computeIfAbsent(column.biome(), ignored -> biomes.size());
            for (var run : column.runs()) states.computeIfAbsent(run.state(), ignored -> states.size());
        }
        var boxes=tile.boxes();
        for (int i=0;i<boxes.size();i++) states.computeIfAbsent(boxes.state(i), ignored -> states.size());
        out.writeInt(states.size()); for (var state : states.keySet()) out.writeUTF(disk.encodeState(state));
        out.writeInt(biomes.size()); for (var biome : biomes.keySet()) out.writeUTF(biome);
        for (var column : tile.columns()) {
            out.writeInt(biomes.get(column.biome())); out.writeInt(column.runs().size());
            for (var run : column.runs()) {
                out.writeInt(run.bottom()); out.writeInt(run.top()); out.writeInt(states.get(run.state()));
            }
        }
        int features = count(boxes.size(), MAX_FEATURES);
        out.writeInt(features);
        for (int start=0;start<features;start+=FEATURE_PAGE_SIZE) {
            int end=Math.min(features,start+FEATURE_PAGE_SIZE);
            out.writeInt(end-start);
            for (int i=start;i<end;i++) {
                for(int a=0;a<6;a++)out.writeInt(boxes.coordinate(i,a));
                out.writeInt(states.get(boxes.state(i)));
            }
        }
        for (int y : data.heights()) out.writeInt(y);
        out.writeBoolean(data.groundHeights() != null);
        if (data.groundHeights() != null) for (int y : data.groundHeights()) out.writeInt(y);
        int sampleVersion = disk.mappings() != null ? 6
                : Arrays.stream(data.samples()).anyMatch(sample -> sample.volume() != null) ? 3 : 2;
        out.writeInt(sampleVersion);
        disk.encodeTerrain(out, new PredictionDiskCache.TerrainData(data.samples(), Long.MIN_VALUE, null, null, null));
        out.writeBoolean(data.refinement() != null);
        if (data.refinement() != null) {
            int grid = tile.axis() + 2;
            if (data.refinement().length != grid * grid) throw new IOException("voxel refinement grid invalid");
            int refinementVersion = disk.mappings() != null ? 6
                    : Arrays.stream(data.refinement()).anyMatch(sample -> sample.volume() != null) ? 3 : 2;
            out.writeInt(refinementVersion);
            disk.encodeTerrain(out,new PredictionDiskCache.TerrainData(data.refinement(),Long.MIN_VALUE,null,null,null));
        }
    }

    /** The record must be the rest of the stream: the body is read ahead. */
    static Data read(DataInputStream stream, PredictionTileKey key, int settings, byte[] identity, byte[] catalog,
                     PredictionDiskCache disk, int version) throws IOException {
        int axis = count(stream.readInt(), 64);
        if (axis == 0 || (axis & (axis-1)) != 0) throw new IOException("voxel axis invalid");
        int storedSettings = stream.readInt();
        boolean legacyPreview = storedSettings != settings && (storedSettings | SURFACE_PREVIEW_VERSION) == settings;
        if (storedSettings != settings && !legacyPreview) throw new Incompatible("voxel settings changed", true);
        if (!Arrays.equals(identity, stream.readNBytes(32))) throw new Incompatible("voxel world or tag identity changed", false);
        byte[] storedCatalog = stream.readBoolean() ? stream.readNBytes(32) : null;
        boolean renumbered = !Arrays.equals(catalog, storedCatalog);
        if (renumbered && !Arrays.equals(templateHalf(catalog), templateHalf(storedCatalog)))
            throw new Incompatible("voxel template catalog changed", false);
        // Hash the canonical body while decoding it. Settings, world identity and catalog
        // are separate write namespaces, so their canonical prefix contains zeroes.
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        digest.update(java.nio.ByteBuffer.allocate(41).putInt(axis).array());
        var in = new PredictionRecordInput(stream, digest);
        int span = in.readInt(), expected = VssLodLayout.BASE_TILE_BLOCKS << key.lod();
        if (span != expected || span % axis != 0) throw new Incompatible("voxel layout changed", false);
        boolean complete = in.readBoolean(); int cities = in.readInt();
        boolean templates = templateVersion(version);
        int decorationStep = templates ? in.readInt() : 1;
        int templateFeatures = templates ? in.readInt() : 0;
        var bounds = new PredictionDepthBound(in.readInt(), in.readInt());
        if (bounds.maxY() < bounds.minY()) throw new IOException("voxel bounds invalid");
        var states = new BlockState[count(in.readInt(), MAX_STATES)];
        for (int i=0;i<states.length;i++) states[i] = disk.decodeState(in.readUTF());
        var biomes = new String[count(in.readInt(), axis*axis)];
        for (int i=0;i<biomes.length;i++) {
            biomes[i] = in.readUTF();
            if (net.minecraft.resources.ResourceLocation.tryParse(biomes[i]) == null)
                throw new IOException("voxel biome name invalid");
        }
        var columns = new PredictionVoxySource.Column[axis*axis];
        var palette = new PredictionColumnDecoder(columns.length, states);
        int remainingRuns = MAX_RUNS;
        for (int i = 0; i < columns.length; i++) {
            String biome = biomes[index(in.readInt(), biomes.length)];
            int runs = count(in.readInt(), remainingRuns);
            remainingRuns -= runs;
            columns[i] = palette.read(in, biome, runs);
        }
        int features = count(in.readInt(), version >= 11 ? MAX_FEATURES : 262_144);
        if (cities < 0 || cities > features) throw new IOException("voxel feature range invalid");
        var boxes = new PredictionVoxyBoxes.Builder();
        for (int start=0;start<features;) {
            int page=version >= 11 ? count(in.readInt(),FEATURE_PAGE_SIZE) : features;
            if (page == 0 || page > features-start) throw new IOException("voxel feature page invalid");
            for (int i=0;i<page;i++) {
                int x=in.readInt(),y=in.readInt(),z=in.readInt(),ex=in.readInt(),ey=in.readInt(),ez=in.readInt();
                if (ex<=x || ey<=y || ez<=z) throw new IOException("voxel box invalid");
                boxes.add(x,y,z,ex,ey,ez,states[index(in.readInt(),states.length)]);
            }
            start+=page;
        }
        int size = (axis+1)*(axis+1);
        int[] heights = new int[size]; for (int i=0;i<size;i++) heights[i]=in.readInt();
        int[] ground = null;
        if (in.readBoolean()) { ground = new int[size]; for(int i=0;i<size;i++) ground[i]=in.readInt(); }
        int sampleVersion = in.readInt();
        if (sampleVersion != 2 && sampleVersion != 3 && sampleVersion != 6) throw new IOException("voxel sample version invalid");
        var samples = disk.decodeTerrain(in,sampleVersion,size).samples();
        // Column palettes encode material, not ownership. Split only the marked
        // entries, keeping identical natural columns and the shared runs intact.
        if (cities > 0) {
            var marked = new java.util.IdentityHashMap<PredictionVoxySource.Column, PredictionVoxySource.Column>();
            for (int z=0; z<axis; z++) for (int x=0; x<axis; x++) {
                if ((samples[z*(axis+1)+x].flags() & ClientColumnSample.FLAG_CITY_GROUND) == 0) continue;
                int i = z*axis+x;
                columns[i] = marked.computeIfAbsent(columns[i],
                        col -> new PredictionVoxySource.Column(col.runs(), col.biome(), true));
            }
        }
        ClientColumnSample[] refinement = null;
        if (version >= 12 && in.readBoolean()) {
            int refinementVersion = in.readInt();
            if (refinementVersion != 2 && refinementVersion != 3 && refinementVersion != 6)
                throw new IOException("voxel refinement version invalid");
            refinement = disk.decodeTerrain(in,refinementVersion,(axis+2)*(axis+2)).samples();
        }
        // Only an unfinished staged surface can contain the old four-block height preview.
        if (legacyPreview && PredictionSurfaceRefinement.pending(refinement == null ? samples : refinement))
            throw new IOException("staged surface preview changed");
        var tile = new PredictionVoxySource.Tile(key,key.tileX()*span,key.tileZ()*span,span,axis,span/axis,
                columns,boxes.build(),palette.bytes(),complete,cities,null,templates,decorationStep,templateFeatures);
        if (templates && !validTemplates(tile)) throw new IOException("invalid template partition or resolution");
        var data = new Data(tile,heights,ground,samples,bounds,null,refinement,templates);
        if (!in.ended()) throw new IOException("voxel record has trailing data");
        // Keep terrain and refinement progress when replacing outdated decoration geometry.
        boolean interior = key.dimension().equals(net.minecraft.world.level.Level.END)
                || key.dimension().equals(net.minecraft.world.level.Level.NETHER);
        if (templates && version < (interior ? DIMENSION_CANOPY_VERSION : TEMPLATE_VERSION))
            return data.forMode(false);
        // Templates are scattered without the numbers. Of other records the structure prefix, terrain and refinement
        // progress stay; the samples never hold anything a plant left.
        if (renumbered && !templates) {
            if (complete || features > cities) reportRenumbered(disk, key);
            return new Data(terrainOnly(tile),heights,ground,samples,bounds,null,refinement);
        }
        int canonicalSampleVersion = disk.mappings() != null ? 6
                : Arrays.stream(samples).anyMatch(sample -> sample.volume() != null) ? 3 : 2;
        // Version 10 and legacy numeric palettes need normalization once. Modern
        // records already contain the canonical bytes; no second object traversal.
        byte[] content = version >= 12 && sampleVersion == canonicalSampleVersion ? digest.digest()
                : contentIdentity(data, 0, new byte[32], null, disk);
        return new Data(tile,heights,ground,samples,bounds,content,refinement,templates);
    }

    private static int count(int value, int max) throws IOException {
        if (value<0 || value>max) throw new IOException("voxel count out of range"); return value;
    }
    static byte[] contentIdentity(Data data, int settings, byte[] identity, byte[] catalog,
                                  PredictionDiskCache disk) {
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            try (var out=new DataOutputStream(new BufferedOutputStream(
                    new java.security.DigestOutputStream(OutputStream.nullOutputStream(),digest),32*1024))) {
                write(out,data,settings,identity,catalog,disk);
            }
            return digest.digest();
        } catch (IOException | java.security.NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }
    private static int index(int value, int size) throws IOException {
        if (value<0 || value>=size) throw new IOException("voxel palette index out of range"); return value;
    }
    private PredictionVoxelCache() { }
}
