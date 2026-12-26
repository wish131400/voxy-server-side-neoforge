package dev.xantha.vss.networking.dynamic;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

/** Point vss.aeroJars at a directory with the unpacked optional dependency JARs. */
@EnabledIfSystemProperty(named = "vss.aeroJars", matches = ".+")
class AeronauticsJarTest {
    private static ClassNode api(ZipFile jar, String path) throws Exception {
        var node = new ClassNode();
        try (var stream = jar.getInputStream(jar.getEntry(path + ".class"))) {
            new ClassReader(stream).accept(node, ClassReader.SKIP_CODE);
        }
        return node;
    }

    private static void method(ClassNode type, String signature) {
        assertTrue(type.methods.stream().anyMatch(m -> (m.access & Opcodes.ACC_PUBLIC) != 0
                && (m.name + m.desc).equals(signature)), type.name + "." + signature);
    }

    private static void field(ClassNode type, String name, String desc) {
        assertTrue(type.fields.stream().anyMatch(f -> (f.access & Opcodes.ACC_PUBLIC) != 0
                && f.name.equals(name) && f.desc.equals(desc)), type.name + "." + name);
    }

    @Test void actualBearingKineticsSeatAndBladeApis() throws Exception {
        var dir = Path.of(System.getProperty("vss.aeroJars"));
        var createRoot = "com/simibubi/create/content/contraptions/";
        var aeroRoot = "dev/eriksonn/aeronautics/";
        var props = aeroRoot + "content/blocks/propeller/";
        try (var aero = new ZipFile(dir.resolve("aeronautics.jar").toFile());
             var create = new ZipFile(dir.resolve("create.jar").toFile());
             var sable = new ZipFile(dir.resolve("sable.jar").toFile());
             var flywheel = new ZipFile(dir.resolve("flywheel.jar").toFile())) {
            var small = api(aero, props + "small/BasePropellerBlockEntity");
            field(small, "rotationSpeed", "F");
            method(small, "getAngle()F");
            var bearing = api(aero, props + "bearing/propeller_bearing/PropellerBearingBlockEntity");
            method(bearing, "getAngularSpeed()F");
            method(bearing, "getMovedContraption()L" + createRoot + "ControlledContraptionEntity;");
            field(api(aero, props + "bearing/contraption/PropellerBearingContraptionEntity"), "tiltQuat", "Lorg/joml/Quaternionf;");
            method(api(create, createRoot + "ControlledContraptionEntity"), "getAngle(F)F");
            var entity = api(create, createRoot + "AbstractContraptionEntity");
            method(entity, "getContraption()L" + createRoot + "Contraption;");
            method(entity, "isStalled()Z");
            method(api(create, createRoot + "Contraption"), "getBlocks()Ljava/util/Map;");
            method(api(create, "com/simibubi/create/content/kinetics/base/KineticBlockEntity"), "getSpeed()F");
            var helper = api(sable, "dev/ryanhcode/sable/ActiveSableCompanion");
            String seat = "(Lnet/minecraft/world/entity/Entity;)Ldev/ryanhcode/sable/sublevel/SubLevel;";
            assertTrue(helper.methods.stream().anyMatch(m -> (m.access & Opcodes.ACC_PUBLIC) != 0
                    && (m.name.equals("getVehicleSubLevel") || m.name.equals("getContaining")) && m.desc.equals(seat)));
            var container = api(sable, "dev/ryanhcode/sable/api/sublevel/SubLevelContainer");
            method(container, "getContainer(Lnet/minecraft/world/level/Level;)L" + container.name + ";");
            method(container, "getAllSubLevels()Ljava/util/List;");
            method(container, "getSubLevel(Ljava/util/UUID;)Ldev/ryanhcode/sable/sublevel/SubLevel;");
            method(api(sable, "dev/ryanhcode/sable/sublevel/ServerSubLevel"), "getTrackingPlayers()Ljava/util/Collection;");
            var blades = api(aero, aeroRoot + "index/AeroPartialModels");
            var partial = "dev/engine_room/flywheel/lib/model/baked/PartialModel";
            for (String name : List.of("ANDESITE", "WOODEN", "SMART")) {
                field(blades, name + "_PROPELLER", "L" + partial + ";");
                field(blades, name + "_PROPELLER_REVERSED", "L" + partial + ";");
            }
            method(api(flywheel, partial), "get()Lnet/minecraft/client/resources/model/BakedModel;");
        }
    }
}
