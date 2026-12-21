package dev.xantha.vss.client.prediction;

import dev.xantha.vss.compat.VoxyPredictionBridge.FlightLead;
import java.util.LinkedHashSet;
import java.util.List;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

/** Per-camera movement history. The corridor ranks existing goals, never expands the requested radius. */
final class PredictionFlightCoverage {
    private double dx,dz;
    private long last;
    private double speed;
    private volatile Approach approach;
    private PredictionNearPreload.Transit transit;
    private static final long CRUISE_HOLD = 200_000_000L;
    private long lastCruise;
    private double cruiseX, cruiseZ, cruiseSpeed;

    PredictionNearPreload.Transit transit(double x, double z, long now) {
        if (approach != null && speed >= 192 && now - approach.time < CRUISE_HOLD) {
            double back = Math.min(256, speed * .25), ahead = Math.min(768, speed);
            transit = new PredictionNearPreload.Transit(snap(x - dx * back), snap(z - dz * back),
                    snap(x + dx * ahead), snap(z + dz * ahead));
        } else if (speed != 0 || now - lastCruise >= CRUISE_HOLD) {
            transit = null;
        }
        return transit;
    }

    private static int snap(double coordinate) { return (int)Math.round(coordinate / 64) * 64; }

    // Publish one coherent direction to workers. Never carry a turn or teleport into a new job.
    private record Approach(double x, double z, long time) {}
    boolean approaching(double cameraX, double cameraZ, int x, int z, int span, int radius, long now) {
        var lead = approach;
        return lead != null && now-lead.time <= 250_000_000L && span <= 128 && radius > 0
                && PredictionFarPolicy.outside(cameraX,cameraZ,x,z,span,radius)
                && !PredictionFarPolicy.outside(cameraX+lead.x,cameraZ+lead.z,x,z,span,radius);
    }

    boolean move(double x, double z, long now) {
        double distance = Math.hypot(x,z);
        double seconds = (now-last)*1e-9;
        boolean continuous = last!=0 && seconds>0 && seconds<=.25 && distance>0;
        double rate = continuous ? distance/seconds : 0;
        // Duplicate camera reads clear the instantaneous lead, not the direction of an
        // established transit. Otherwise every other tick can reopen all local upgrades.
        boolean bridge = speed == 0 && cruiseSpeed > 0 && now > lastCruise && now-lastCruise < CRUISE_HOLD;
        double previous = bridge ? cruiseSpeed : speed;
        double forward = bridge ? x*cruiseX + z*cruiseZ : x*dx + z*dz;
        boolean cruise = continuous && previous>=96 && rate>=96 && rate<=Math.max(256,previous*2.25)
                && forward >= distance*.8 && distance<=384;
        boolean jump = distance>128 && !cruise;
        last=now;
        speed=jump ? 0 : Math.min(rate,2400);
        dx=distance>0 ? x/distance : 0;
        dz=distance>0 ? z/distance : 0;
        if (cruise && speed >= 192) {
            cruiseX = dx; cruiseZ = dz; cruiseSpeed = speed; lastCruise = now;
        } else if (distance > 0 || now-lastCruise >= CRUISE_HOLD || now < lastCruise) {
            cruiseSpeed = 0;
            transit = null;
        }
        // Look ahead at most half a second, bounded to three 128-block tiles.
        double lead = Math.min(384, speed * .5);
        approach = cruise ? new Approach(dx*lead,dz*lead,now) : null;
        return jump;
    }

    void reset() { transit=null; approach=null; last=lastCruise=0; speed=cruiseSpeed=0; dx=dz=0; }
    boolean flying() { return speed>=96; }
    int planTolerance(VssLodLayout layout) {
        return flying() ? Math.max(128,Math.min(Math.min(512,layout.maxDistanceBlocks()/4),(int)(speed*.25))) : 128;
    }
    private double lead(VssLodLayout layout) {
        return Math.min(layout.maxDistanceBlocks(), Math.min(8192, Math.max(512, speed * 4)));
    }

    FlightLead publicationLead(VssLodLayout layout) {
        if (!flying()) return FlightLead.NONE;
        double regions = lead(layout) / 512;
        return new FlightLead(
                (int)Math.round(dx * regions), (int)Math.round(dz * regions));
    }

    List<PredictionTileKey> corridor(ResourceKey<Level> dimension, VssLodLayout layout, double x, double z, int bias) {
        if (!flying()) return List.of();
        int outer = PredictionMediumCoverage.level(layout, bias), inner = Math.min(4, outer);
        var keys = new LinkedHashSet<PredictionTileKey>();
        // Sweep a strip of existing bootstrap tiles. Include both banks even when
        // travel follows a tile edge, and the short crossings between diagonal samples.
        int span = layout.tileBlocks(outer);
        double end = lead(layout), radius = layout.maxDistanceBlocks();
        double width = Math.min(span, Math.max(256, speed * 1.25));
        int steps = (int)Math.ceil(end * 2 / span);
        for (int i = 0; i <= steps; i++) {
            double d = end * i / steps, px = x + dx*d, pz = z + dz*d;
            int tx = (int)Math.floor(px / span), tz = (int)Math.floor(pz / span);
            for (int j = 0; j < 9; j++) {
                int offset = (j + 4) % 9;
                var key = new PredictionTileKey(dimension, tx + offset%3 - 1, tz + offset/3 - 1, outer);
                if ((key.tileX()+0.5)*span*dx + (key.tileZ()+0.5)*span*dz < x*dx + z*dz
                        && (key.tileX()!=tx || key.tileZ()!=tz)) continue;
                if (PredictionWorkOrder.distanceSquared(key, layout, px, pz) <= width*width
                        && PredictionWorkOrder.distanceSquared(key, layout, x, z) <= radius*radius) keys.add(key);
            }
        }
        // The fine cover is still bounded by the native plan's local radius.
        for (int level = outer - 1; level >= inner; level--) {
            span = layout.tileBlocks(level);
            double local = Math.min(end, 2048);
            steps = (int)Math.ceil(local * 2 / span);
            for (int i = 0; i <= steps; i++) {
                double d = local * i / steps;
                keys.add(new PredictionTileKey(dimension, (int)Math.floor((x+dx*d)/span),
                        (int)Math.floor((z+dz*d)/span), level));
            }
        }
        return List.copyOf(keys);
    }
}
