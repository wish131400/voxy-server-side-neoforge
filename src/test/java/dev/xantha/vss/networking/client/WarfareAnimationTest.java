package dev.xantha.vss.networking.client;

import static org.junit.jupiter.api.Assertions.*;
import com.google.gson.JsonObject;
import dev.xantha.vss.networking.dynamic.VehicleMotion;
import java.util.Map;
import java.util.UUID;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

public final class WarfareAnimationTest {
    public record Model(Map<String, String> bones) {
        public Object getBone(String name) { return bones.get(name); }
    }

    @Test void fallbackOnlyForMissingRotorBones() {
        Model lod = new Model(Map.of("propeller", "main", "tailPropeller", "tail", "seat", "unrelated"));
        assertEquals("main", WarfareAnimation.rotorBone(lod, "move_propeller", true));
        assertEquals("tail", WarfareAnimation.rotorBone(lod, "move_tailPropeller", true));
        assertNull(WarfareAnimation.rotorBone(lod, "move_seat", true));
        assertNull(WarfareAnimation.rotorBone(lod, "move_propeller", false));
        Model full = new Model(Map.of("move_propeller", "native", "propeller", "fallback"));
        assertEquals("native", WarfareAnimation.rotorBone(full, "move_propeller", true));
    }

    public record Engine(double getWheelRotSpeed) {}
    public record Data(JsonObject getEngineInfo) {}
    public record Vehicle(Engine getEngineInfo, Data computed) {}

    @Test void engineOrDetachedVehicleDataControlsRoll() {
        JsonObject json = new JsonObject();
        json.addProperty("WheelRotSpeed", 1.25);
        Data data = new Data(json);
        assertEquals(.75f, VehicleMotion.wheelSpeed(new Vehicle(new Engine(.75), data)));
        assertEquals(1.25f, VehicleMotion.wheelSpeed(new Vehicle(null, data)));
        assertEquals(1, VehicleMotion.wheelSpeed(new Object()));
        json.addProperty("WheelRotSpeed", "NaN");
        assertEquals(1, VehicleMotion.wheelSpeed(new Vehicle(null, data)));
    }

    @Test void moveStopReverseAndHandBackToNativeWheels() {
        var state = new WarfareAnimation.State(UUID.randomUUID());
        state.speed = 1.25f;
        state.wheels(Vec3.ZERO, 90, 0, 0);
        state.wheels(new Vec3(-1, 0, 0), 90, 0, 0);
        assertEquals(-1.875, state.rolling * 1.5, 1e-6);
        state.wheels(new Vec3(-1, 0, 0), 90, 0, 0);
        assertEquals(-1.25f, state.rolling, 1e-6);
        state.wheels(Vec3.ZERO, 90, 0, 0);
        assertEquals(0, state.rolling, 1e-6);
        state.wheels(new Vec3(100, 0, 0), 90, 0, 0);
        assertEquals(0, state.rolling, 1e-6);
        state.wheels(new Vec3(101, 0, 0), 90, 0, 0);
        assertEquals(1.25f, state.rolling, 1e-6);
        state.wheels(new Vec3(102, 0, 0), 90, 1, -1);
        assertEquals(0, state.rolling);
    }

    @Test void turretUsesShortestArcAndStopsAtTheTarget() {
        var state = new WarfareAnimation.State(UUID.randomUUID());
        state.pose(170, -30, 0, true);
        state.pose(-170, 10, 100_000_000, true);
        float a = state.alpha(150_000_000);
        assertEquals(180, Mth.rotLerp(a, state.fromYaw, state.yaw), 1e-5);
        assertEquals(-10, Mth.rotLerp(a, state.fromPitch, state.pitch), 1e-5);
        assertEquals(1, state.alpha(400_000_000));
        state.pose(0, 0, 450_000_000, false);
        assertEquals(1, state.alpha(450_000_000));
    }
}
