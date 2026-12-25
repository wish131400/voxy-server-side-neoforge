package dev.xantha.vss.mixin.minecraft;

import net.minecraft.world.level.Explosion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Explosion.class)
public interface ExplosionAccess {
    @Accessor("x") double vss$x();
    @Accessor("y") double vss$y();
    @Accessor("z") double vss$z();
    @Accessor("radius") float vss$radius();
}
