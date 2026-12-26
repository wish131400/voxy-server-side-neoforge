package dev.xantha.vss.networking.client;

import static dev.xantha.vss.networking.dynamic.DynamicFrame.*;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.dynamic.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Quaternionf;

/** Visual-only instances. Never added to the level, ticked or written into Voxy. */
public final class DynamicRenderer {
    private DynamicRenderer() {}
    private static final Map<UUID, Track> tracks = new LinkedHashMap<>();
    private static final Deque<Flash> flashes = new ArrayDeque<>();
    private static ClientLevel world;
    private static long meshBytes;
    private static final Map<UUID, Vec3> shipSeats = new HashMap<>();

    static Vec3 shipSeat(UUID id) { return shipSeats.get(id); }
    private static boolean reported;
    private static boolean shipReported, vehicleReported, trailReported;

    private static final DynamicProjection depth = new DynamicProjection();

    public static Matrix4f worldProjection(Matrix4f projection) {
        depth.begin(projection, world != null && world == Minecraft.getInstance().level
                && (!tracks.isEmpty() || !flashes.isEmpty()) && VSSClientConfig.CONFIG.farDynamicRendering
                && dev.xantha.vss.compat.ModCompat.isVoxyLoaded()
                && !dev.xantha.vss.client.prediction.PredictionIrisBridge.shadersActive());
        return projection;
    }

    public static boolean usesWorldDepth(Matrix4f projection) {
        return depth.matches(projection);
    }

    private static boolean reuse;
    private static long lastReceipt;
    private static final Set<Integer> previousIds = new HashSet<>();
    private static final Set<Integer> receivedIds = new HashSet<>();

    // Only detached entities from this frame can have their draw coordinates replaced.
    private static final Map<Entity, Vec3> nativePositions = new IdentityHashMap<>();

    public static Vec3 nativePosition(Entity entity) {
        return nativePositions.get(entity);
    }

    // Update the optional mod's detached display object before its AFTER_ENTITIES pass.
    public static void prepare(RenderLevelStageEvent event) {
        nativePositions.clear();
        Minecraft mc = Minecraft.getInstance();
        if (world == null || world != mc.level || !VSSClientConfig.CONFIG.farDynamicRendering) return;
        long now = System.nanoTime();
        Vec3 camera = event.getCamera().getPosition();
        receivedIds.clear();
        for (Track t : tracks.values()) {
            Item i = t.current;
            if (i.kind() != VEHICLE && i.kind() != MISSILE) continue;
            t.nativeDraw = false;
            t.display = null;
            if (world.getEntity(i.id()) != null) continue;
            WarfareCache.Sample sample = WarfareCache.sample(world, i, camera);
            if (sample == null) continue;
            Entity e = sample.entity();
            t.nativeDraw = sample.draws() && i.kind() == VEHICLE;
            if (reuse) {
                receivedIds.add(i.id());
                if (sample.timestamp() != t.nativeTime) {
                    if (i.kind() == VEHICLE && t.interpolate) {
                        if (t.path == null) t.path = new VehiclePath();
                        t.path.add(now, e.position());
                    }
                    t.nativeTime = sample.timestamp();
                    VehiclePose pose = i.kind() == VEHICLE ? VehiclePose.capture(e) : new VehiclePose(0, 0, 0);
                    t.update(new Item(i.kind(), i.key(), i.id(), i.type(), e.position(), e.getYRot(), e.getXRot(),
                            pose.roll(), pose.yaw(), pose.pitch(), null), now, t.interpolate);
                }
            }
            if (reuse && t.interpolate && t.path != null) t.display = t.path.position(now);
            if (t.nativeDraw) {
                if (t.display != null) nativePositions.put(e, t.display);
                t.animate(e, now, t.display != null ? t.display : e.position());
            }
        }
        if (!reuse || mc.getConnection() == null || now - lastReceipt < 100_000_000L) return;
        if (previousIds.equals(receivedIds) && (receivedIds.isEmpty() || now - lastReceipt < 500_000_000L)) return;
        dev.xantha.vss.networking.VSSNetworking.sendToServer(new WarfareReceipt(world.dimension().location(),
                receivedIds.stream().mapToInt(Integer::intValue).toArray()));
        lastReceipt = now;
        previousIds.clear();
        previousIds.addAll(receivedIds);
    }

    private record Flash(Item item, long start, boolean smoke) {}
    private static final class Track {
        final Map<BlockPos, SableModel> mesh = new LinkedHashMap<>();
        Item previous, current;
        long start, duration;
        Entity proxy;
        boolean failed, nativeDraw, interpolate, hasWheels, hasRotor;
        long nativeTime, angleTime, angleDuration;
        float rolling, wheelSpeed = Float.NaN;
        long wheelTime;
        boolean simulatedWheels;
        VehiclePath path;
        Vec3 lastPosition, display;
        VehicleMotion from = VehicleMotion.ZERO, motion = VehicleMotion.ZERO;

        VehicleMotion angles(long now) {
            float a = angleDuration == 0 ? 1 : Mth.clamp((float)(now - angleTime) / angleDuration, 0, 1);
            return from.interpolate(motion, a);
        }

        void motion(VehicleMotion next, long now) {
            from = angles(now);
            angleDuration = interpolate && angleTime != 0 ? Math.min(250_000_000L, now - angleTime) : 0;
            if (next.left() != motion.left() || next.right() != motion.right()) {
                rolling = 0;
                wheelTime = now;
                simulatedWheels = false;
            }
            motion = next;
            angleTime = now;
            hasWheels |= next.left() != 0 || next.right() != 0;
            hasRotor |= next.rotor() != 0;
        }

        void animate(Entity e, long now, Vec3 position) {
            if (lastPosition != null && (!hasWheels || now - wheelTime > 750_000_000L) && !position.equals(lastPosition)) {
                if (Float.isNaN(wheelSpeed)) wheelSpeed = VehicleMotion.wheelSpeed(e);
                rolling += VehicleMotion.wheelDelta(position.subtract(lastPosition), e.getYRot(), wheelSpeed);
                simulatedWheels |= rolling != 0;
            }
            lastPosition = position;
            VehicleMotion value = angles(now);
            if (rolling != 0) value = new VehicleMotion(value.left() + rolling, value.right() + rolling, value.rotor());
            value.apply(e, hasWheels || simulatedWheels, hasRotor);
        }

        float alpha(long now) {
            return duration == 0 ? 1 : Mth.clamp((float)(now - start) / duration, 0, 1);
        }

        void update(Item item, long now, boolean lerp) {
            previous = current == null ? item : current;
            duration = lerp && current != null && previous.position().distanceToSqr(item.position()) < 256 * 256
                    ? Math.min(500_000_000L, now - start) : 0;
            start = now;
            current = item;
            if (item.ship() == null || item.ship().patch() == null) return;
            Section patch = item.ship().patch();
            BlockPos key = new BlockPos(patch.x(), patch.y(), patch.z());
            SableModel old = mesh.remove(key);
            if (old != null) meshBytes -= old.bytes;
            long cap = Mth.clamp(VSSClientConfig.CONFIG.farSableMeshCacheMB, 1, 256) * 1048576L;
            if (patch.cells().length > 0 && mesh.size() < 256) {
                var model = new SableModel(patch, cap - meshBytes);
                if (model.bytes + meshBytes > cap) return;
                meshBytes += model.bytes;
                mesh.put(key, model);
            }
        }

        void release() {
            for (SableModel model : mesh.values()) meshBytes -= model.bytes;
            mesh.clear();
            proxy = null;
        }
    }

    public static void reset() {
        WarfareAnimation.reset();
        nativePositions.clear();
        tracks.clear();
        reuse = false;
        lastReceipt = 0;
        previousIds.clear();
        receivedIds.clear();
        flashes.clear();
        world = null;
        meshBytes = 0;
        shipSeats.clear();
        reported = shipReported = vehicleReported = trailReported = false;
    }

    public static void accept(DynamicFrame frame) {
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null || !VSSClientConfig.CONFIG.farDynamicRendering
                || !frame.dimension().equals(level.dimension().location())) return;
        if (frame.flags() == 0 && frame.items().isEmpty()) { reset(); return; }
        if (world != level) { reset(); world = level; }
        long now = System.nanoTime();
        reuse = (frame.flags() & REUSE) != 0;
        for (Item i : frame.items()) {
            if (i.kind() == LOCAL_TURRET) {
                WarfareAnimation.turret(level, i, now, (frame.flags() & 1) != 0);
                continue;
            }
            if (i.kind() == BLAST) {
                while (flashes.size() >= Mth.clamp((frame.flags() & 511) >> 2, 1, 64)) flashes.removeFirst();
                flashes.addLast(new Flash(i, now, (frame.flags() & 2) != 0));
            } else if (i.kind() == REMOVE) {
                Track t = tracks.remove(i.key());
                if (t != null) t.release();
            } else if (tracks.size() < 512 || tracks.containsKey(i.key())) {
                if (i.kind() == MOTION) {
                    Track t = tracks.get(i.key());
                    if (t != null && t.current.kind() == VEHICLE) t.motion(i.motion(), now);
                    continue;
                }
                Track t = tracks.computeIfAbsent(i.key(), k -> new Track());
                t.interpolate = (frame.flags() & 1) != 0;
                t.update(i, now, t.interpolate);
            }
        }
    }

    public static void render(RenderLevelStageEvent event) {
        shipSeats.clear();
        if (world == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (world != mc.level || !VSSClientConfig.CONFIG.farDynamicRendering) { reset(); return; }
        if (tracks.isEmpty() && flashes.isEmpty()) return;
        Matrix4f projection = new Matrix4f(RenderSystem.getProjectionMatrix());
        // Extend only a conventional perspective projection. Preserve shader-specific reverse depth.
        boolean extend = !usesWorldDepth(projection) && projection.m23() == -1 && projection.m22() < -1 && projection.perspectiveFar() < 8192;
        if (extend) {
            float near = projection.perspectiveNear();
            Matrix4f extended = new Matrix4f(projection).m22(-(8192 + near) / (8192 - near))
                    .m32(-2 * near * 8192 / (8192 - near));
            RenderSystem.setProjectionMatrix(extended, VertexSorting.DISTANCE_TO_ORIGIN);
        }
        try { draw(event, mc); }
        finally {
            if (extend) RenderSystem.setProjectionMatrix(projection, VertexSorting.DISTANCE_TO_ORIGIN);
        }
    }

    private static void draw(RenderLevelStageEvent event, Minecraft mc) {
        long now = System.nanoTime();
        Vec3 camera = event.getCamera().getPosition();
        var buffers = mc.renderBuffers().bufferSource();
        PoseStack stack = event.getPoseStack();
        int quality = Mth.clamp(VSSClientConfig.CONFIG.farDynamicQuality, 0, 2);
        if (VSSClientConfig.CONFIG.farDynamicAdaptiveQuality && mc.getFps() < 40) quality = 0;
        int cubes = 2048 << quality;
        int detailed = 384 << quality;
        var iterator = tracks.values().iterator();
        while (iterator.hasNext()) {
            Track t = iterator.next();
            Item i = t.current;
            if (i.kind() != SHIP && now - t.start > (i.kind() == SHELL || i.kind() == MISSILE ? 1_200_000_000L : 6_000_000_000L)) {
                t.release();
                iterator.remove();
                continue;
            }
            // Keep section history while the connection is stalled. The next ship packet is a delta.
            if (i.kind() == SHIP && now - t.start > 6_000_000_000L) continue;
            if (i.kind() != SHIP && world.getEntity(i.id()) != null) continue;
            float a = t.alpha(now);
            Vec3 absolute = t.display != null ? t.display : t.previous.position().lerp(i.position(), a);
            Vec3 pos = absolute.subtract(camera);
            if (i.kind() != SHIP && pos.dot(Vec3.directionFromRotation(event.getCamera().getXRot(),
                    event.getCamera().getYRot())) < -16) continue;
            // Keep the bright trajectory even when the native missile model is too small to see.
            if (i.kind() == VEHICLE) {
                VehicleRenderFrame frame = FarPlayerClientRenderer.VEHICLE_FRAME;
                if (frame.find(i.id(), i.type()) != null || (t.nativeDraw && frame.needsCacheFallback())) continue;
                vehicle(t, a, absolute, pos, stack);
            } else if (i.kind() == SHIP) {
                if (cubes <= 0 || SableBridge.local(world, i.key())) continue;
                stack.pushPose();
                try {
                    stack.translate(pos.x, pos.y, pos.z);
                    Ship ship = i.ship();
                    Quaternionf orientation = rotation(t.previous.ship()).slerp(rotation(ship), a);
                    stack.mulPose(orientation);
                    stack.scale((float)ship.scale().x, (float)ship.scale().y, (float)ship.scale().z);
                    if (!t.mesh.isEmpty()) for (var rider : ship.parts().riders()) {
                        var local = rider.offset().toVector3f();
                        orientation.transform(local);
                        shipSeats.put(rider.id(), absolute.add(local.x, local.y, local.z));
                    }
                    if (!shipReported && !t.mesh.isEmpty()) {
                        shipReported = true;
                        VSSLogger.info("VSS dynamic structure rendering at distance " + (int)pos.length());
                    }
                    for (var entry : t.mesh.entrySet()) {
                        if (cubes <= 0) break;
                        BlockPos origin = entry.getKey();
                        Vec3 base = Vec3.atLowerCornerOf(origin).subtract(ship.pivot());
                        SableModel model = entry.getValue();
                        if (detailed > 0) {
                            int used = model.draw(stack, buffers, base, ship.pivot(), ship.parts(),
                                    now - t.start, Math.min(detailed, cubes));
                            if (used > 0) {
                                detailed -= used;
                                cubes -= used;
                                continue;
                            }
                        }
                        VertexConsumer out = buffers.getBuffer(RenderType.debugQuads());
                        for (int cell : model.coarse) {
                            if (cubes-- <= 0) break;
                            int k = cell >>> 16;
                            int rgb = (cell & 0xf800) << 8 | (cell & 0x7e0) << 5 | (cell & 31) << 3;
                            box(out, stack.last().pose(), (float)base.x + (k & 7) * 2,
                                    (float)base.y + (k >> 3 & 7) * 2, (float)base.z + (k >> 6) * 2, rgb);
                        }
                    }
                } finally { stack.popPose(); }
            } else {
                if (!trailReported) {
                    trailReported = true;
                    VSSLogger.info("VSS dynamic trajectory rendering at distance " + (int)pos.length());
                }
                boolean missile = i.kind() == MISSILE;
                Vec3 tail = t.previous.position().subtract(i.position());
                if (tail.lengthSqr() > 144) tail = tail.normalize().scale(12);
                int points = missile ? 5 + quality * 3 : 3 + quality;
                float distance = (float)pos.length();
                float head = missile ? Mth.clamp(distance * .0022f, .8f, 2.5f)
                        : DynamicProjection.shellRadius(distance, RenderSystem.getProjectionMatrix().m11(),
                                mc.getWindow().getHeight());
                for (int k = 0; k < points; k++)
                    puff(event, pos.add(tail.scale((double)k / points)),
                            k == 0 ? head : missile ? .65f : Math.max(.28f, head * (.72f - .08f * k)),
                            k == 0 ? 0xffec91 : missile ? 0xbbb7ab : 0xffb653, 240 - k * 17);
            }
        }
        while (!flashes.isEmpty() && now - flashes.peek().start > 6_000_000_000L) flashes.removeFirst();
        for (Flash flash : flashes) {
            float age = (now - flash.start) * 1e-9f;
            Item i = flash.item;
            Vec3 pos = i.position().subtract(camera);
            float r = Mth.clamp(i.yaw(), 1, 64);
            if (age < .55f) {
                puff(event, pos, r * (1 + age * 2), 0xff701c, (int)(230 * (1 - age / .55)));
                puff(event, pos, r * .75f, 0xffedac, (int)(255 * (1 - age / .55)));
            }
            if (!flash.smoke || age < .08f) continue;
            int count = pos.lengthSqr() > 1024 * 1024 ? 3 : 4 + 3 * quality;
            for (int k = 0; k < count; k++) {
                double angle = k * 2.4 + i.id();
                Vec3 offset = new Vec3(Math.cos(angle) * .45, (k + 1.0) * age / count, Math.sin(angle) * .45);
                puff(event, pos.add(offset.scale(r)), r * (.55f + age * .14f),
                        (k & 1) == 0 ? 0x514d48 : 0x706b66, (int)(152 * (1 - age / 6)));
            }
        }
        buffers.endBatch();
        if (!reported && !flashes.isEmpty()) {
            reported = true;
            VSSLogger.info("VSS dynamic explosion submitted at distance " +
                    (int)flashes.peek().item.position().distanceTo(camera));
        }
    }

    private static Quaternionf rotation(Ship s) {
        return new Quaternionf(s.qx(), s.qy(), s.qz(), s.qw()).normalize();
    }

    private static void vehicle(Track t, float a, Vec3 absolute, Vec3 pos, PoseStack stack) {
        Item i = t.current, old = t.previous;
        if (t.failed || !"superbwarfare".equals(i.type().getNamespace())) return;
        Entity shared = FarPlayerClientRenderer.sharedVehicle(i.id(), i.type());
        stack.pushPose();
        try {
            if (shared == null && t.proxy == null) {
                var type = BuiltInRegistries.ENTITY_TYPE.getOptional(i.type()).orElse(null);
                if (type == null) { t.failed = true; return; }
                t.proxy = type.create(world);
                if (t.proxy == null || !DynamicSync.isVehicle(t.proxy.getClass())) { t.failed = true; return; }
            }
            Entity e = shared != null ? shared : t.proxy;
            if (e == world.getEntity(i.id())) return;
            new VehiclePose(Mth.rotLerp(a, old.roll(), i.roll()), Mth.rotLerp(a, old.turret(), i.turret()),
                    Mth.rotLerp(a, old.barrel(), i.barrel())).apply(e);
            float yaw = Mth.rotLerp(a, old.yaw(), i.yaw());
            // Synthetic mounts also carry the passenger chain. Don't write the delayed draw
            // position into their client-tick pose, or the rider will be interpolated twice.
            if (shared == null)
                e.moveTo(absolute.x, absolute.y, absolute.z, yaw, Mth.rotLerp(a, old.pitch(), i.pitch()));
            t.animate(e, System.nanoTime(), absolute);
            Minecraft mc = Minecraft.getInstance();
            mc.getEntityRenderDispatcher().render(e, pos.x, pos.y, pos.z, yaw, 1, stack,
                    mc.renderBuffers().bufferSource(), LightTexture.FULL_BRIGHT);
            FarPlayerClientRenderer.VEHICLE_FRAME.recordDraw(i.id(), i.type(), absolute, yaw);
            if (!vehicleReported) {
                vehicleReported = true;
                VSSLogger.info("VSS dynamic vehicle rendered " + i.type() + " at distance " + (int)pos.length());
            }
        } catch (RuntimeException | LinkageError unsupported) {
            t.failed = true;
            VSSLogger.warn("VSS skipped unsupported vehicle " + i.type(), unsupported);
        } finally { stack.popPose(); }
    }

    private static void puff(RenderLevelStageEvent event, Vec3 pos, float radius, int rgb, int alpha) {
        if (alpha <= 0) return;
        PoseStack stack = event.getPoseStack();
        stack.pushPose();
        try {
            stack.translate(pos.x, pos.y, pos.z);
            stack.mulPose(event.getCamera().rotation());
            VertexConsumer out = Minecraft.getInstance().renderBuffers().bufferSource().getBuffer(RenderType.debugQuads());
            Matrix4f matrix = stack.last().pose();
            for (int k = 0; k < 8; k++) {
                double a = k * Math.PI / 4, b = (k + 1) * Math.PI / 4;
                vertex(out, matrix, 0, 0, 0, rgb, alpha);
                vertex(out, matrix, radius * (float)Math.cos(a), radius * (float)Math.sin(a), 0, rgb, alpha / 5);
                vertex(out, matrix, radius * (float)Math.cos(b), radius * (float)Math.sin(b), 0, rgb, alpha / 5);
                vertex(out, matrix, 0, 0, 0, rgb, alpha);
            }
        } finally { stack.popPose(); }
    }

    private static final int[] FACES = {0,4,6,2, 1,3,7,5, 0,1,5,4, 2,6,7,3, 0,2,3,1, 4,5,7,6};
    private static void box(VertexConsumer out, Matrix4f matrix, float x, float y, float z, int rgb) {
        for (int k = 0; k < FACES.length; k++) {
            int n = FACES[k];
            int shade = k >= 12 && k < 16 ? rgb : (rgb & 0xfefefe) >> 1;
            vertex(out, matrix, x + (n & 1) * 2, y + (n & 2), z + ((n & 4) >> 1), shade, 255);
        }
    }

    private static void vertex(VertexConsumer out, Matrix4f matrix, float x, float y, float z, int rgb, int alpha) {
        out.addVertex(matrix, x, y, z).setColor(rgb >> 16 & 255, rgb >> 8 & 255, rgb & 255, alpha);
    }
}
