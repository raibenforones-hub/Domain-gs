package com.palautog.domainexpansion;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.*;

public final class DomainManager {
    public static final int RADIUS = 16;
    public static final int DURATION_TICKS = 1200;   // 60 seconds
    public static final double MIN_SPACING = 60.0;   // blocks between domains
    private static final List<Active> ACTIVE = new ArrayList<>();

    private DomainManager() {}

    public static boolean isDomainNear(ServerWorld world, Vec3d pos) {
        for (Active a : ACTIVE) {
            if (a.world == world && a.origin.squaredDistanceTo(pos) < MIN_SPACING * MIN_SPACING) return true;
        }
        return false;
    }

    public static void activate(ServerWorld world, ServerPlayerEntity caster, DomainType type) {
        Active a = new Active(world, caster.getBlockPos(), caster.getUuid(), type);
        a.build();
        ACTIVE.add(a);

        world.playSound(null, a.center, SoundEvents.ENTITY_WITHER_SPAWN, SoundCategory.PLAYERS, 1.5f, 1.0f);
        world.playSound(null, a.center, SoundEvents.BLOCK_BEACON_ACTIVATE, SoundCategory.PLAYERS, 2.0f, 0.8f);
        world.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, a.origin.x, a.origin.y + 1, a.origin.z, 1, 0, 0, 0, 0);
        world.spawnParticles(type.particle, a.origin.x, a.origin.y + 1, a.origin.z, 200, 6, 3, 6, 0.1);
        caster.sendMessage(Text.literal("Domain Expansion: " + type.displayName).formatted(Formatting.LIGHT_PURPLE, Formatting.BOLD), true);
    }

    public static void tick() {
        Iterator<Active> it = ACTIVE.iterator();
        while (it.hasNext()) {
            Active a = it.next();
            if (!a.tick()) {
                a.end();
                it.remove();
            }
        }
    }

    public static void endAll() {
        for (Active a : ACTIVE) a.restore();
        ACTIVE.clear();
    }

    private static final class Active {
        final ServerWorld world;
        final BlockPos center;
        final Vec3d origin;
        final UUID casterId;
        final DomainType type;
        final Map<BlockPos, BlockState> saved = new HashMap<>();
        int age;

        Active(ServerWorld world, BlockPos center, UUID casterId, DomainType type) {
            this.world = world;
            this.center = center;
            this.origin = Vec3d.ofBottomCenter(center);
            this.casterId = casterId;
            this.type = type;
        }

        // ---------------------------------------------------------------- logic

        boolean tick() {
            age++;
            PlayerEntity caster = world.getPlayerByUuid(casterId);
            if (caster == null || !caster.isAlive() || age >= DURATION_TICKS) return false;

            double r = RADIUS - 0.5;
            double r2 = r * r;

            if (age % 5 == 0) {
                world.spawnParticles(type.particle, origin.x, origin.y + 4, origin.z, 30, 8, 4, 8, 0.02);
            }

            boolean needEnemies = age % 20 == 0
                    || (type.ignite && age % 10 == 0)
                    || (type.slashDamage > 0 && age % 40 == 0);
            List<LivingEntity> enemies = needEnemies ? findEnemies(caster, r2) : List.of();

            if (age % 20 == 0) {
                if (caster.squaredDistanceTo(origin) <= r2) apply(caster, type.casterFx);
                for (LivingEntity e : enemies) apply(e, type.enemyFx);
            }
            if (type.ignite && age % 10 == 0) {
                for (LivingEntity e : enemies) e.setOnFireFor(4);
            }
            if (type.slashDamage > 0 && age % 40 == 0) {
                for (LivingEntity e : enemies) {
                    e.damage(world, world.getDamageSources().magic(), type.slashDamage);
                    world.spawnParticles(ParticleTypes.SWEEP_ATTACK, e.getX(), e.getBodyY(0.5), e.getZ(), 1, 0, 0, 0, 0);
                }
            }
            return true;
        }

        List<LivingEntity> findEnemies(PlayerEntity caster, double r2) {
            Box box = new Box(origin.x - RADIUS, origin.y - 2, origin.z - RADIUS,
                    origin.x + RADIUS, origin.y + RADIUS, origin.z + RADIUS);
            return world.getEntitiesByClass(LivingEntity.class, box, e ->
                    e != caster && e.isAlive() && e.squaredDistanceTo(origin) <= r2
                            && ((e instanceof PlayerEntity pe && !pe.isSpectator()) || e instanceof Monster));
        }

        void apply(LivingEntity e, DomainType.Fx[] fxs) {
            for (DomainType.Fx fx : fxs) {
                e.addStatusEffect(new StatusEffectInstance(fx.effect(), 60, fx.amp(), true, false, true));
            }
        }

        void end() {
            restore();
            world.playSound(null, center, SoundEvents.BLOCK_BEACON_DEACTIVATE, SoundCategory.PLAYERS, 2.0f, 0.8f);
            world.spawnParticles(ParticleTypes.POOF, origin.x, origin.y + 2, origin.z, 100, 8, 4, 8, 0.05);
        }

        // ------------------------------------------------------------ building

        void set(BlockPos pos, Block block) {
            if (world.isOutOfHeightLimit(pos)) return;
            BlockState old = world.getBlockState(pos);
            BlockState next = block.getDefaultState();
            if (old == next || world.getBlockEntity(pos) != null || old.getHardness(world, pos) < 0) return;
            saved.putIfAbsent(pos.toImmutable(), old);
            world.setBlockState(pos, next, Block.NOTIFY_LISTENERS);
        }

        void restore() {
            for (Map.Entry<BlockPos, BlockState> e : saved.entrySet()) {
                world.setBlockState(e.getKey(), e.getValue(), Block.NOTIFY_LISTENERS);
            }
            saved.clear();
        }

        static boolean isRib(int dx, int dz, double hr) {
            double t = Math.atan2(dz, dx) / (Math.PI / 4);
            return Math.abs(t - Math.rint(t)) * (Math.PI / 4) * hr < 0.6;
        }

        void build() {
            DomainType.Palette p = type.palette;
            double inner = 15.5 * 15.5, outer = 16.5 * 16.5;
            int R = RADIUS + 1;

            for (int dx = -R; dx <= R; dx++) {
                for (int dz = -R; dz <= R; dz++) {
                    double hr2 = dx * dx + dz * dz;
                    double hr = Math.sqrt(hr2);

                    // Arena floor (dy = -1): themed rings, black edge.
                    if (hr2 <= outer) {
                        Block floor;
                        if (hr2 >= inner) floor = Blocks.BLACK_CONCRETE;
                        else if (hr < 2.5) floor = p.accent();
                        else floor = ((int) (hr / 2) % 2 == 0) ? p.floorA() : p.floorB();
                        set(center.add(dx, -1, dz), floor);
                    }

                    // Low themed wall ring near the perimeter (never in the combat area).
                    if (hr >= 14.0 && hr < 15.0 && ((dx + dz) & 1) == 0) {
                        set(center.add(dx, 0, dz), p.accent());
                    }

                    // Hollow dome shell.
                    for (int dy = 0; dy <= R; dy++) {
                        double d2 = hr2 + dy * dy;
                        if (d2 < inner || d2 > outer) continue;
                        Block b = Blocks.BLACK_CONCRETE;
                        if (dy == 12) b = ((dx + dz) & 1) == 0 ? Blocks.SEA_LANTERN : Blocks.SHROOMLIGHT;
                        else if (dy >= 1 && isRib(dx, dz, hr)) b = Blocks.TINTED_GLASS;
                        set(center.add(dx, dy, dz), b);
                    }
                }
            }

            // Eight themed pillars around the perimeter, each topped by a light.
            for (int k = 0; k < 8; k++) {
                double a = (k + 0.5) * Math.PI / 4;
                int px = (int) Math.round(13 * Math.cos(a));
                int pz = (int) Math.round(13 * Math.sin(a));
                for (int dy = 0; dy <= 6; dy++) set(center.add(px, dy, pz), p.pillar());
                set(center.add(px, 7, pz), p.cap());
                set(center.add(px, 8, pz), k % 2 == 0 ? Blocks.SEA_LANTERN : Blocks.SHROOMLIGHT);
            }
        }
    }
}
