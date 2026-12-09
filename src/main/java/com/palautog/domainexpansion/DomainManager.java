package com.palautog.domainexpansion;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.SignBlockEntity;
import net.minecraft.block.entity.SignText;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.attribute.EntityAttributeInstance;
import net.minecraft.entity.attribute.EntityAttributeModifier;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.boss.WitherEntity;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.EvokerFangsEntity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.state.property.Properties;
import net.minecraft.text.Text;
import net.minecraft.util.DyeColor;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.*;

public final class DomainManager {
    public static final int RADIUS = 16;
    public static final int DURATION_TICKS = 1200;   // 60 seconds
    public static final String CURSE_TAG = "domainexpansion_cursed";
    private static final Identifier NO_JUMP = Identifier.of(DomainExpansion.MOD_ID, "no_jump");

    private static final List<Active> ACTIVE = new ArrayList<>();
    private static final Map<UUID, Active> JUDGED = new HashMap<>();
    private static final Set<UUID> CURSED = new HashSet<>();

    /** Per-block layers so overlapping domains restore correctly in any order. */
    private static final Map<ServerWorld, Map<Long, Layer>> LAYERS = new HashMap<>();

    private static final class Layer {
        final BlockState original;
        final List<Claim> claims = new ArrayList<>();
        Layer(BlockState original) { this.original = original; }
    }

    private record Claim(Active owner, BlockState state) {}

    /** 5x7 pixel letters for J A C K P O T. */
    private static final String[][] GLYPHS = {
            {"..###", "...#.", "...#.", "...#.", "...#.", "#..#.", ".##.."},
            {".###.", "#...#", "#...#", "#####", "#...#", "#...#", "#...#"},
            {".####", "#....", "#....", "#....", "#....", "#....", ".####"},
            {"#...#", "#..#.", "#.#..", "##...", "#.#..", "#..#.", "#...#"},
            {"####.", "#...#", "#...#", "####.", "#....", "#....", "#...."},
            {".###.", "#...#", "#...#", "#...#", "#...#", "#...#", ".###."},
            {"#####", "..#..", "..#..", "..#..", "..#..", "..#..", "..#.."}
    };

    private DomainManager() {}

    // ------------------------------------------------------------------ queries

    /** True if this position is inside an active domain (players in here cannot break blocks). */
    public static boolean isInsideDomain(ServerWorld world, Vec3d pos) {
        for (Active a : ACTIVE) {
            if (a.world == world && a.contains(pos)) return true;
        }
        return false;
    }

    /** True while the entity is locked in a Deadly Sentencing trial. */
    public static boolean isJudged(Entity e) {
        return JUDGED.containsKey(e.getUuid());
    }

    /** Called when a player right-clicks a block. Returns true if it was a courtroom sign. */
    public static boolean handleSignClick(ServerPlayerEntity player, BlockPos pos) {
        for (Active a : ACTIVE) {
            if (a.type.special != DomainType.Special.COURT) continue;
            boolean isGuilty = pos.equals(a.guiltyPos);
            boolean isNotGuilty = pos.equals(a.notGuiltyPos);
            boolean isMiddle = pos.equals(a.middlePos);
            if (!isGuilty && !isNotGuilty && !isMiddle) continue;

            if (!a.casterId.equals(player.getUuid())) return true; // only the caster may click
            if (isGuilty) a.verdict(true);
            else if (isNotGuilty) a.verdict(false);
            else player.sendMessage(Text.literal("Click GUILTY or NOT GUILTY")
                    .formatted(Formatting.GRAY), true);
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ curse

    public static void curse(LivingEntity e) {
        CURSED.add(e.getUuid());
        e.addCommandTag(CURSE_TAG);
        applyCurse(e);
    }

    public static void uncurse(Entity e) {
        CURSED.remove(e.getUuid());
        e.removeCommandTag(CURSE_TAG);
    }

    private static void applyCurse(LivingEntity e) {
        e.addStatusEffect(new StatusEffectInstance(StatusEffects.WITHER, StatusEffectInstance.INFINITE, 0, false, true, true));
    }

    private static void tickCurses(MinecraftServer server) {
        if (server.getTicks() % 20 != 0 || CURSED.isEmpty()) return;
        Iterator<UUID> it = CURSED.iterator();
        while (it.hasNext()) {
            UUID id = it.next();
            Entity found = null;
            for (ServerWorld w : server.getWorlds()) {
                found = w.getEntity(id);
                if (found != null) break;
            }
            if (found == null) continue; // offline or unloaded: keep the curse
            if (!(found instanceof LivingEntity le) || !le.isAlive()) {
                it.remove();
                continue;
            }
            if (!le.hasStatusEffect(StatusEffects.WITHER)) applyCurse(le);
        }
    }

    private static void lockJump(LivingEntity e, boolean lock) {
        EntityAttributeInstance inst = e.getAttributeInstance(EntityAttributes.JUMP_STRENGTH);
        if (inst == null) return;
        if (lock) {
            if (!inst.hasModifier(NO_JUMP)) {
                inst.addTemporaryModifier(new EntityAttributeModifier(NO_JUMP, -1.0,
                        EntityAttributeModifier.Operation.ADD_MULTIPLIED_TOTAL));
            }
        } else {
            inst.removeModifier(NO_JUMP);
        }
    }

    // ------------------------------------------------------------------ lifecycle

    public static void activate(ServerWorld world, ServerPlayerEntity caster, DomainType type) {
        Active a = new Active(world, caster.getBlockPos(), caster.getUuid(), type);

        // Domain clash: another domain overlaps this one.
        List<Active> clashing = new ArrayList<>();
        for (Active o : ACTIVE) {
            if (o.world == world && o.origin.distanceTo(a.origin) < RADIUS * 2) clashing.add(o);
        }

        a.build();
        ACTIVE.add(a);

        world.playSound(null, a.center, SoundEvents.ENTITY_WITHER_SPAWN, SoundCategory.PLAYERS, 1.5f, 1.0f);
        world.playSound(null, a.center, SoundEvents.BLOCK_BEACON_ACTIVATE, SoundCategory.PLAYERS, 2.0f, 0.8f);
        world.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, a.origin.x, a.origin.y + 1, a.origin.z, 1, 0, 0, 0, 0);
        world.spawnParticles(type.particle, a.origin.x, a.origin.y + 1, a.origin.z, 200, 6, 3, 6, 0.1);
        caster.sendMessage(Text.literal("Domain Expansion: " + type.displayName)
                .formatted(Formatting.LIGHT_PURPLE, Formatting.BOLD), true);

        if (!clashing.isEmpty()) {
            world.playSound(null, a.center, SoundEvents.ENTITY_LIGHTNING_BOLT_THUNDER, SoundCategory.PLAYERS, 3.0f, 0.7f);
            world.spawnParticles(ParticleTypes.ELECTRIC_SPARK, a.origin.x, a.origin.y + 3, a.origin.z, 300, 8, 4, 8, 0.3);
            Text msg = Text.literal("DOMAIN CLASH!").formatted(Formatting.RED, Formatting.BOLD);
            caster.sendMessage(msg, true);
            for (Active o : clashing) {
                PlayerEntity other = world.getPlayerByUuid(o.casterId);
                if (other instanceof ServerPlayerEntity sp) sp.sendMessage(msg, true);
            }
        }
    }

    public static void tick(MinecraftServer server) {
        Iterator<Active> it = ACTIVE.iterator();
        while (it.hasNext()) {
            Active a = it.next();
            if (!a.tick()) {
                a.end();
                it.remove();
            }
        }
        tickCurses(server);
    }

    public static void endAll() {
        for (Active a : ACTIVE) a.cleanup();
        for (Map.Entry<ServerWorld, Map<Long, Layer>> we : LAYERS.entrySet()) {
            for (Map.Entry<Long, Layer> le : we.getValue().entrySet()) {
                we.getKey().setBlockState(BlockPos.fromLong(le.getKey()), le.getValue().original, Block.NOTIFY_LISTENERS);
            }
        }
        LAYERS.clear();
        ACTIVE.clear();
        JUDGED.clear();
    }

    // ------------------------------------------------------------ block layers

    private static void claim(Active owner, BlockPos pos, BlockState next) {
        ServerWorld world = owner.world;
        Map<Long, Layer> map = LAYERS.computeIfAbsent(world, w -> new HashMap<>());
        long key = pos.asLong();
        BlockState current = world.getBlockState(pos);
        Layer layer = map.get(key);
        if (layer == null) {
            if (current == next) return; // nothing to change, nothing to restore
            layer = new Layer(current);
            map.put(key, layer);
        }
        layer.claims.add(new Claim(owner, next));
        owner.keys.add(key);
        if (current != next) world.setBlockState(pos, next, Block.NOTIFY_LISTENERS);
    }

    private static void release(Active owner) {
        ServerWorld world = owner.world;
        Map<Long, Layer> map = LAYERS.get(world);
        if (map == null) return;
        for (long key : owner.keys) {
            Layer layer = map.get(key);
            if (layer == null) continue;
            layer.claims.removeIf(c -> c.owner() == owner);
            BlockPos pos = BlockPos.fromLong(key);
            BlockState target = layer.claims.isEmpty()
                    ? layer.original
                    : layer.claims.get(layer.claims.size() - 1).state();
            if (world.getBlockState(pos) != target) world.setBlockState(pos, target, Block.NOTIFY_LISTENERS);
            if (layer.claims.isEmpty()) map.remove(key);
        }
        owner.keys.clear();
    }

    // ------------------------------------------------------------------ domain

    private static final class Active {
        final ServerWorld world;
        final BlockPos center;
        final Vec3d origin;
        final UUID casterId;
        final DomainType type;
        final Set<Long> keys = new LinkedHashSet<>();
        int age;
        int endAt = DURATION_TICKS;

        // Captivating Skandha (Weakness 255 until domain ends)
        final Set<UUID> skandhaWeakened = new HashSet<>();

        // Hanami
        final Set<UUID> jumpLocked = new HashSet<>();
        final Set<UUID> afflicted = new HashSet<>();

        // Courtroom
        final Map<UUID, Vec3d> spots = new LinkedHashMap<>();
        final Set<UUID> aiOff = new HashSet<>();
        final Set<UUID> freed = new HashSet<>();
        WitherEntity judge;
        BlockPos guiltyPos, notGuiltyPos, middlePos;
        boolean verdictGiven;

        Active(ServerWorld world, BlockPos center, UUID casterId, DomainType type) {
            this.world = world;
            this.center = center;
            this.origin = Vec3d.ofBottomCenter(center);
            this.casterId = casterId;
            this.type = type;
        }

        // ---------------------------------------------------------------- shape

        boolean contains(Vec3d p) {
            double dx = p.x - origin.x, dy = p.y - origin.y, dz = p.z - origin.z;
            switch (type.special) {
                case JACKPOT:
                    return false;
                case FLOWERS:
                    return Math.abs(dx) <= 15.5 && Math.abs(dz) <= 15.5 && dy >= -4 && dy <= 20;
                case COURT:
                    return Math.abs(dx) <= 13.5 && dz >= -15.5 && dz <= 13.5 && dy >= -3 && dy <= 11;
                default:
                    double r = RADIUS + 0.5;
                    return dx * dx + dy * dy + dz * dz <= r * r;
            }
        }

        // ---------------------------------------------------------------- logic

        boolean tick() {
            age++;
            PlayerEntity caster = world.getPlayerByUuid(casterId);
            if (caster == null || !caster.isAlive() || age >= endAt) return false;

            double r = RADIUS - 0.5;
            double r2 = r * r;

            switch (type.special) {
                case JACKPOT -> {
                    if (age % 6 == 0) jackpot();
                    if (age % 20 == 0 && caster.squaredDistanceTo(origin) <= r2) apply(caster, type.casterFx);
                    return true;
                }
                case FLOWERS -> {
                    tickFlowers(caster);
                    return true;
                }
                case COURT -> {
                    tickCourt(caster);
                    return true;
                }
                default -> { }
            }

            if (age % 5 == 0) {
                world.spawnParticles(type.particle, origin.x, origin.y + 4, origin.z, 30, 8, 4, 8, 0.02);
            }

            boolean skandhaNow = type.special == DomainType.Special.FLOOD && age % 10 == 0;
            boolean slashNow = type.slashDamage > 0 && age % type.slashInterval == 0;
            boolean fangsNow = type.special == DomainType.Special.FANGS && age % 30 == 0;
            boolean needFoes = age % 20 == 0 || (type.ignite && age % 10 == 0) || slashNow || fangsNow || skandhaNow;
            List<LivingEntity> foes = needFoes ? foes(caster) : List.of();

            if (skandhaNow) {
                int remainingDuration = Math.max(20, endAt - age + 20);
                Set<UUID> currentIds = new HashSet<>();
                for (LivingEntity e : foes) {
                    currentIds.add(e.getUuid());
                    e.addStatusEffect(new StatusEffectInstance(
                            StatusEffects.WEAKNESS, remainingDuration, 254, true, false, true));
                    skandhaWeakened.add(e.getUuid());
                }
                Iterator<UUID> wIt = skandhaWeakened.iterator();
                while (wIt.hasNext()) {
                    UUID id = wIt.next();
                    if (currentIds.contains(id)) continue;
                    Entity ent = world.getEntity(id);
                    if (ent instanceof LivingEntity le) {
                        le.removeStatusEffect(StatusEffects.WEAKNESS);
                    }
                    wIt.remove();
                }
            }

            // Status effects (refreshed every second).
            if (age % 20 == 0) {
                if (caster.squaredDistanceTo(origin) <= r2) apply(caster, type.casterFx);
                for (LivingEntity e : foes) apply(e, type.enemyFx);
            }

            // Burning floor / fire.
            if (type.ignite && age % 10 == 0) {
                for (LivingEntity e : foes) e.setOnFireFor(4);
            }

            // Sword slashes (diamond sword damage when slashDamage = 7).
            if (slashNow) {
                for (LivingEntity e : foes) {
                    e.damage(world, world.getDamageSources().playerAttack(caster), type.slashDamage);
                    world.spawnParticles(ParticleTypes.SWEEP_ATTACK, e.getX(), e.getBodyY(0.5), e.getZ(), 3, 0.4, 0.4, 0.4, 0);
                    world.spawnParticles(ParticleTypes.CRIT, e.getX(), e.getBodyY(0.5), e.getZ(), 10, 0.4, 0.4, 0.4, 0.3);
                }
            }
            if (type.slashDamage > 0 && age % 4 == 0) {
                world.spawnParticles(ParticleTypes.SWEEP_ATTACK, origin.x, origin.y + 3, origin.z, 6, 9, 3, 9, 0);
            }

            // Evoker fangs.
            if (fangsNow) {
                for (LivingEntity e : foes) {
                    world.spawnEntity(new EvokerFangsEntity(world, e.getX(), e.getY(), e.getZ(), 0f, 0, caster));
                }
            }

            // Falling fireballs + burning floor visuals.
            if (type.special == DomainType.Special.FIREBALLS) {
                if (age % 10 == 0) fireballs(caster);
                if (age % 5 == 0) {
                    world.spawnParticles(ParticleTypes.FLAME, origin.x, origin.y + 0.1, origin.z, 60, 10, 0, 10, 0.01);
                    world.spawnParticles(ParticleTypes.LAVA, origin.x, origin.y + 0.3, origin.z, 6, 10, 0, 10, 0);
                }
            }
            return true;
        }

        boolean isFoe(PlayerEntity caster, LivingEntity e) {
            if (e == caster || e == judge || !e.isAlive() || e instanceof ArmorStandEntity) return false;
            if (e instanceof PlayerEntity pe && pe.isSpectator()) return false;
            return type.affectAll || e instanceof PlayerEntity || e instanceof Monster;
        }

        List<LivingEntity> foes(PlayerEntity caster) {
            Box box = new Box(origin.x - 18, origin.y - 3, origin.z - 18, origin.x + 18, origin.y + 18, origin.z + 18);
            return world.getEntitiesByClass(LivingEntity.class, box,
                    e -> isFoe(caster, e) && contains(e.getEntityPos()));
        }

        List<LivingEntity> near(PlayerEntity caster, Vec3d c, double r) {
            Box box = new Box(c.x - r, c.y - 2, c.z - r, c.x + r, c.y + r, c.z + r);
            return world.getEntitiesByClass(LivingEntity.class, box,
                    e -> isFoe(caster, e) && e.squaredDistanceTo(c) <= r * r);
        }

        void fireballs(PlayerEntity caster) {
            for (int i = 0; i < 3; i++) {
                double ang = world.random.nextDouble() * Math.PI * 2;
                double dist = Math.sqrt(world.random.nextDouble()) * (RADIUS - 2);
                double x = origin.x + Math.cos(ang) * dist;
                double z = origin.z + Math.sin(ang) * dist;
                double y = origin.y;

                for (int s = 0; s < 10; s++) {
                    world.spawnParticles(ParticleTypes.FLAME, x, y + 12 - s * 1.2, z, 4, 0.15, 0.15, 0.15, 0.01);
                }
                world.spawnParticles(ParticleTypes.EXPLOSION, x, y + 0.5, z, 1, 0, 0, 0, 0);
                world.spawnParticles(ParticleTypes.LAVA, x, y + 0.5, z, 12, 1, 0.3, 1, 0);
                world.playSound(null, BlockPos.ofFloored(x, y, z), SoundEvents.ENTITY_DRAGON_FIREBALL_EXPLODE,
                        SoundCategory.HOSTILE, 0.6f, 1.0f);

                Vec3d impact = new Vec3d(x, y + 1, z);
                for (LivingEntity t : near(caster, impact, 3.0)) {
                    t.damage(world, world.getDamageSources().explosion(null, caster), 6.0f);
                    t.setOnFireFor(5);
                }
            }
        }

        void apply(LivingEntity e, DomainType.Fx[] fxs) {
            for (DomainType.Fx fx : fxs) {
                e.addStatusEffect(new StatusEffectInstance(fx.effect(), 60, fx.amp(), true, false, true));
            }
        }

        // ------------------------------------------------------------- jackpot

        void jackpot() {
            double rot = age * 0.002;
            double ring = 11.0;
            for (int k = 0; k < 7; k++) {
                double theta = rot + k * (Math.PI * 2 / 7);
                double cx = origin.x + Math.cos(theta) * ring;
                double cz = origin.z + Math.sin(theta) * ring;
                double tx = -Math.sin(theta), tz = Math.cos(theta);
                String[] g = GLYPHS[k];
                for (int row = 0; row < 7; row++) {
                    for (int col = 0; col < 5; col++) {
                        if (g[row].charAt(col) != '#') continue;
                        double off = (col - 2) * 0.55;
                        double y = origin.y + 2.0 + (6 - row) * 0.55;
                        world.spawnParticles(ParticleTypes.FIREWORK, cx + tx * off, y, cz + tz * off, 1, 0, 0, 0, 0);
                    }
                }
            }
            // Firework bursts in the sky.
            double a = world.random.nextDouble() * Math.PI * 2;
            double bx = origin.x + Math.cos(a) * 12, bz = origin.z + Math.sin(a) * 12;
            double by = origin.y + 9 + world.random.nextDouble() * 4;
            world.spawnParticles(ParticleTypes.FIREWORK, bx, by, bz, 40, 0.3, 0.3, 0.3, 0.2);
            world.playSound(null, BlockPos.ofFloored(bx, by, bz), SoundEvents.ENTITY_FIREWORK_ROCKET_BLAST,
                    SoundCategory.PLAYERS, 1.0f, 1.0f);
        }

        // -------------------------------------------------------------- flowers

        void tickFlowers(PlayerEntity caster) {
            if (age % 5 == 0) {
                world.spawnParticles(ParticleTypes.CHERRY_LEAVES, origin.x, origin.y + 6, origin.z, 25, 14, 3, 14, 0.02);
            }
            if (age % 10 == 0) caster.removeStatusEffect(StatusEffects.WITHER); // wither roses can't hurt the caster
            if (age % 20 != 0) return;

            Set<UUID> now = new HashSet<>();
            for (LivingEntity e : foes(caster)) {
                now.add(e.getUuid());
                lockJump(e, true);
                jumpLocked.add(e.getUuid());
                if (afflicted.add(e.getUuid())) {
                    e.addStatusEffect(new StatusEffectInstance(StatusEffects.NAUSEA, 6000, 0, false, true, true)); // 5 minutes
                }
            }
            Iterator<UUID> it = jumpLocked.iterator();
            while (it.hasNext()) {
                UUID id = it.next();
                if (now.contains(id)) continue;
                Entity e = world.getEntity(id);
                if (e instanceof LivingEntity le) lockJump(le, false);
                it.remove();
            }
        }

        void buildFlowers() {
            Block[] flowers = {Blocks.POPPY, Blocks.DANDELION, Blocks.CORNFLOWER, Blocks.OXEYE_DAISY,
                    Blocks.AZURE_BLUET, Blocks.ALLIUM, Blocks.BLUE_ORCHID, Blocks.RED_TULIP,
                    Blocks.ORANGE_TULIP, Blocks.WHITE_TULIP, Blocks.PINK_TULIP, Blocks.LILY_OF_THE_VALLEY};
            for (int dx = -15; dx <= 14; dx++) {
                for (int dz = -15; dz <= 14; dz++) {
                    for (int dy = 3; dy >= -6; dy--) {
                        BlockPos g = center.add(dx, dy, dz);
                        BlockState gs = world.getBlockState(g);
                        if (!gs.isSolidBlock(world, g)) continue;
                        BlockState above = world.getBlockState(g.up());
                        if (!(above.isAir() || above.isReplaceable()) || !above.getFluidState().isEmpty()) continue;

                        put(g, Blocks.GRASS_BLOCK.getDefaultState());
                        int roll = world.random.nextInt(100);
                        if (roll < 8) put(g.up(), Blocks.WITHER_ROSE.getDefaultState());
                        else if (roll < 90) put(g.up(), flowers[world.random.nextInt(flowers.length)].getDefaultState());
                        break;
                    }
                }
            }
        }

        // ---------------------------------------------------------------- court

        void tickCourt(PlayerEntity caster) {
            if (!verdictGiven && (age == 1 || age % 20 == 0)) {
                for (LivingEntity e : foes(caster)) {
                    if (!spots.containsKey(e.getUuid())) arrest(e);
                }
            }
            enforce();
            if (age % 20 == 0 && judge != null) {
                world.spawnParticles(ParticleTypes.SOUL, judge.getX(), judge.getY() + 2, judge.getZ(), 6, 0.6, 0.6, 0.6, 0.01);
            }
            if (!verdictGiven && age % 100 == 0 && caster instanceof ServerPlayerEntity sp) {
                sp.sendMessage(Text.literal("The court awaits your verdict: click a sign.")
                        .formatted(Formatting.GRAY), true);
            }
        }

        void arrest(LivingEntity e) {
            int i = spots.size();
            Vec3d dock = origin.add(0, 0, -6);
            Vec3d s = dock.add(((i % 3) - 1) * 1.0, 0, (((i / 3) % 3) - 1) * 1.0);
            spots.put(e.getUuid(), s);
            JUDGED.put(e.getUuid(), this);

            // Teleport into the dock and turn to face south, toward the verdict signs.
            if (e instanceof ServerPlayerEntity sp) {
                sp.networkHandler.requestTeleport(s.x, s.y, s.z, 0f, 0f);
            } else {
                e.requestTeleport(s.x, s.y, s.z);
                e.setYaw(0f);
                e.setHeadYaw(0f);
            }

            e.setVelocity(Vec3d.ZERO);
            lockJump(e, true);
            if (e instanceof MobEntity m && !m.isAiDisabled()) {
                m.setAiDisabled(true);
                aiOff.add(m.getUuid());
            }
            world.spawnParticles(ParticleTypes.SOUL, s.x, s.y + 1, s.z, 12, 0.3, 0.5, 0.3, 0.02);
        }

        void enforce() {
            Iterator> it = spots.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, Vec3d> en = it.next();
                Entity e = world.getEntity(en.getKey());
                if (!(e instanceof LivingEntity le) || !le.isAlive()) {
                    JUDGED.remove(en.getKey());
                    it.remove();
                    continue;
                }
                Vec3d s = en.getValue();
                if (le.squaredDistanceTo(s) > 0.25) le.requestTeleport(s.x, s.y, s.z);
                le.setVelocity(Vec3d.ZERO);
                if (age % 10 == 0) {
                    le.addStatusEffect(new StatusEffectInstance(StatusEffects.SLOWNESS, 40, 254, true, false, false));
                }
            }
        }

        void freeAll() {
            for (UUID id : spots.keySet()) {
                JUDGED.remove(id);
                freed.add(id);
                Entity e = world.getEntity(id);
                if (e instanceof LivingEntity le) {
                    lockJump(le, false);
                    le.removeStatusEffect(StatusEffects.SLOWNESS);
                    if (e instanceof MobEntity m && aiOff.contains(id)) m.setAiDisabled(false);
                }
            }
            spots.clear();
            aiOff.clear();
        }

        void verdict(boolean guilty) {
            if (verdictGiven || age < 2) return;
            verdictGiven = true;
            endAt = age + 120; // courthouse closes 6 seconds after the verdict

            Text t = guilty
                    ? Text.literal("GUILTY").formatted(Formatting.RED, Formatting.BOLD)
                    : Text.literal("NOT GUILTY").formatted(Formatting.GREEN, Formatting.BOLD);
            for (ServerPlayerEntity p : world.getPlayers()) {
                if (p.squaredDistanceTo(origin) < 50 * 50) p.sendMessage(t, true);
            }
            world.playSound(null, center, SoundEvents.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 2.0f, 0.6f);

            List<UUID> ids = new ArrayList<>(spots.keySet());
            if (!guilty) freeAll(); // not guilty: let them go (the curse follows them)
            for (UUID id : ids) {
                Entity e = world.getEntity(id);
                if (!(e instanceof LivingEntity le)) continue;
                if (guilty) strip(le);
                else shoot(le);
            }
        }

        /** Guilty verdict: wipes everything EXCEPT Domain Cores (every slot, cursor and crafting grid). */
        void strip(LivingEntity le) {
            if (le instanceof PlayerEntity p) {
                // Hotbar, main inventory, armor slots and offhand.
                PlayerInventory inv = p.getInventory();
                for (int i = 0; i < inv.size(); i++) {
                    if (DomainType.fromStack(inv.getStack(i)) == null) inv.setStack(i, ItemStack.EMPTY);
                }

                // Item on the cursor and the crafting grid (2x2 inventory or 3x3 table).
                ScreenHandler h = p.currentScreenHandler;
                if (DomainType.fromStack(h.getCursorStack()) == null) h.setCursorStack(ItemStack.EMPTY);
                int inputs = h instanceof CraftingScreenHandler ? 9
                        : (h instanceof PlayerScreenHandler ? 4 : 0);
                for (int i = 1; i <= inputs; i++) {
                    if (DomainType.fromStack(h.getSlot(i).getStack()) == null) {
                        h.getSlot(i).setStack(ItemStack.EMPTY);
                    }
                }
                h.sendContentUpdates();
            } else {
                for (EquipmentSlot s : new EquipmentSlot[]{EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND,
                        EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
                    if (DomainType.fromStack(le.getEquippedStack(s)) == null) le.equipStack(s, ItemStack.EMPTY);
                }
            }
            world.spawnParticles(ParticleTypes.LARGE_SMOKE, le.getX(), le.getBodyY(0.5), le.getZ(), 30, 0.4, 0.6, 0.4, 0.05);
            world.playSound(null, le.getBlockPos(), SoundEvents.ENTITY_ITEM_BREAK.value(), SoundCategory.HOSTILE, 1.0f, 0.6f);
        }

        void shoot(LivingEntity le) {
            Vec3d from = judge != null ? judge.getEntityPos().add(0, 2.2, 0) : origin.add(0, 4, -12);
            Vec3d to = le.getEntityPos().add(0, le.getHeight() / 2.0, 0);
            for (int i = 0; i <= 20; i++) {
                Vec3d p = from.lerp(to, i / 20.0);
                world.spawnParticles(ParticleTypes.SMOKE, p.x, p.y, p.z, 2, 0.05, 0.05, 0.05, 0.0);
                world.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, p.x, p.y, p.z, 1, 0.02, 0.02, 0.02, 0.0);
            }
            world.spawnParticles(ParticleTypes.EXPLOSION, to.x, to.y, to.z, 1, 0, 0, 0, 0);
            world.playSound(null, le.getBlockPos(), SoundEvents.ENTITY_WITHER_SHOOT, SoundCategory.HOSTILE, 1.5f, 1.0f);
            curse(le); // Wither until death
        }

        void spawnJudge() {
            WitherEntity w = new WitherEntity(EntityType.WITHER, world);
            w.setPosition(origin.x, origin.y + 1, origin.z - 13);
            w.setYaw(0f);
            w.setAiDisabled(true);
            w.setInvulnerable(true);
            w.setNoGravity(true);
            w.setSilent(true);
            w.setPersistent();
            w.setCustomName(Text.literal("The Judge").formatted(Formatting.DARK_GRAY));
            w.setCustomNameVisible(true);
            world.spawnEntity(w);
            judge = w;
        }

        /** Signs face NORTH (rotation 8) so the defendants in the dock read the front. Back side is set too. */
        void putSign(BlockPos pos, DyeColor color, String... lines) {
            put(pos, Blocks.OAK_SIGN.getDefaultState().with(Properties.ROTATION, 8));
            if (world.getBlockEntity(pos) instanceof SignBlockEntity sign) {
                SignText text = new SignText();
                for (int i = 0; i < lines.length && i < 4; i++) text = text.withMessage(i, Text.literal(lines[i]));
                text = text.withColor(color).withGlowing(true);
                sign.setText(text, true);   // front: faces the defendants
                sign.setText(text, false);  // back: readable by the caster
                sign.setWaxed(true);        // nobody can edit or dye it
            }
        }

        void buildCourt() {
            final int XW = 13, ZN = -15, ZS = 13, CEIL = 10;
            for (int dx = -XW; dx <= XW; dx++) {
                for (int dz = ZN; dz <= ZS; dz++) {
                    boolean edge = Math.abs(dx) == XW || dz == ZN || dz == ZS;
                    boolean dock = Math.abs(dx) <= 1 && dz >= -7 && dz <= -5;

                    Block floor = dock ? Blocks.DARK_OAK_PLANKS
                            : (((dx + dz) & 1) == 0 ? Blocks.POLISHED_DIORITE : Blocks.POLISHED_BLACKSTONE);
                    put(center.add(dx, -1, dz), floor.getDefaultState());

                    boolean light = Math.floorMod(dx, 4) == 0 && Math.floorMod(dz, 4) == 0;
                    Block ceiling = light ? ((((dx / 4) + (dz / 4)) & 1) == 0 ? Blocks.SEA_LANTERN : Blocks.SHROOMLIGHT)
                            : Blocks.DARK_OAK_PLANKS;
                    put(center.add(dx, CEIL, dz), ceiling.getDefaultState());

                    for (int dy = 0; dy < CEIL; dy++) {
                        put(center.add(dx, dy, dz),
                                (edge ? Blocks.DEEPSLATE_BRICKS : Blocks.AIR).getDefaultState());
                    }
                }
            }

            // Pillars along the side walls.
            int[] pz = {-12, -6, 0, 6, 12};
            for (int z : pz) {
                for (int sx : new int[]{-12, 12}) {
                    for (int dy = 0; dy < CEIL; dy++) {
                        put(center.add(sx, dy, z), Blocks.QUARTZ_PILLAR.getDefaultState());
                    }
                }
            }

            // Judge's bench: raised platform and desk.
            for (int dx = -5; dx <= 5; dx++) {
                for (int dz = -14; dz <= -12; dz++) put(center.add(dx, 0, dz), Blocks.DARK_OAK_PLANKS.getDefaultState());
                put(center.add(dx, 0, -11), Blocks.DARK_OAK_PLANKS.getDefaultState());
                put(center.add(dx, 1, -11), Blocks.DARK_OAK_SLAB.getDefaultState());
            }

            // Defendant dock: iron bar cage.
            for (int dx = -2; dx <= 2; dx++) {
                for (int dy = 0; dy <= 2; dy++) {
                    put(center.add(dx, dy, -8), Blocks.IRON_BARS.getDefaultState());
                    put(center.add(dx, dy, -4), Blocks.IRON_BARS.getDefaultState());
                }
            }
            for (int dz = -8; dz <= -4; dz++) {
                for (int dy = 0; dy <= 2; dy++) {
                    put(center.add(-2, dy, dz), Blocks.IRON_BARS.getDefaultState());
                    put(center.add(2, dy, dz), Blocks.IRON_BARS.getDefaultState());
                }
            }

            // Gallery chairs behind the caster.
            BlockState chair = Blocks.DARK_OAK_STAIRS.getDefaultState().with(Properties.HORIZONTAL_FACING, Direction.SOUTH);
            for (int dz = 4; dz <= 10; dz += 2) {
                for (int dx = 3; dx <= 10; dx++) {
                    put(center.add(dx, 0, dz), chair);
                    put(center.add(-dx, 0, dz), chair);
                }
            }

            // Verdict signs in front of the caster, facing the dock.
            guiltyPos = center.add(-3, 0, -2);
            middlePos = center.add(0, 0, -2);
            notGuiltyPos = center.add(3, 0, -2);
            putSign(guiltyPos, DyeColor.RED, "", "GUILTY", "", "");
            putSign(middlePos, DyeColor.WHITE, "THE COURT", "decides:", "GUILTY or", "NOT GUILTY");
            putSign(notGuiltyPos, DyeColor.LIME, "", "NOT GUILTY", "", "");

            spawnJudge();
        }

        // ---------------------------------------------------------------- end

        void cleanup() {
            if (judge != null) {
                judge.discard();
                judge = null;
            }
            for (UUID id : skandhaWeakened) {
                Entity e = world.getEntity(id);
                if (e instanceof LivingEntity le) le.removeStatusEffect(StatusEffects.WEAKNESS);
            }
            skandhaWeakened.clear();
            for (UUID id : jumpLocked) {
                Entity e = world.getEntity(id);
                if (e instanceof LivingEntity le) lockJump(le, false);
            }
            jumpLocked.clear();
            freeAll();
            for (UUID id : freed) {
                Entity e = world.getEntity(id);
                if (e != null && e.isAlive() && contains(e.getEntityPos())) {
                    e.requestTeleport(origin.x, origin.y, origin.z);
                }
            }
            freed.clear();
        }

        void end() {
            cleanup();
            release(this);
            world.playSound(null, center, SoundEvents.BLOCK_BEACON_DEACTIVATE, SoundCategory.PLAYERS, 2.0f, 0.8f);
            world.spawnParticles(ParticleTypes.POOF, origin.x, origin.y + 2, origin.z, 100, 8, 4, 8, 0.05);
        }

        // ------------------------------------------------------------ building

        void put(BlockPos pos, BlockState state) {
            if (world.isOutOfHeightLimit(pos)) return;
            BlockState current = world.getBlockState(pos);
            if (world.getBlockEntity(pos) != null || current.getHardness(world, pos) < 0) return;
            claim(this, pos, state);
        }

        void set(BlockPos pos, Block block) {
            put(pos, block.getDefaultState());
        }

        static boolean isRib(int dx, int dz, double hr) {
            double t = Math.atan2(dz, dx) / (Math.PI / 4);
            return Math.abs(t - Math.rint(t)) * (Math.PI / 4) * hr < 0.6;
        }

        void flood() {
            BlockState water = Blocks.WATER.getDefaultState();
            double inner = 15.5 * 15.5;
            for (int dx = -15; dx <= 15; dx++) {
                for (int dz = -15; dz <= 15; dz++) {
                    for (int dy = 0; dy <= 15; dy++) {
                        if (dx * dx + dz * dz + dy * dy >= inner) continue;
                        BlockPos pos = center.add(dx, dy, dz);
                        if (world.isOutOfHeightLimit(pos)) continue;
                        if (!world.getBlockState(pos).isAir()) continue; // keep terrain and decorations
                        claim(this, pos, water);
                    }
                }
            }
        }

        void buildMalevolentShrine() {
            // Floating hanging base below the shrine core.
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    int dist = Math.abs(dx) + Math.abs(dz);
                    if (dist <= 2) set(center.add(dx, 3, dz), Blocks.RED_NETHER_BRICKS);
                    if (dist <= 1) set(center.add(dx, 2, dz), Blocks.NETHER_WART_BLOCK);
                }
            }
            set(center.add(0, 1, 0), Blocks.RED_NETHER_BRICKS);
            set(center.add(0, 0, 0), Blocks.NETHER_WART_BLOCK);

            // Central maw with bone/quartz teeth around a glowing blue/purple core.
            for (int dy = 4; dy <= 8; dy++) {
                for (int dx = -3; dx <= 3; dx++) {
                    for (int dz = -3; dz <= 3; dz++) {
                        double r2 = dx * dx + dz * dz;
                        if (r2 > 9.5) continue;

                        boolean outerRing = r2 >= 5.0;
                        boolean coreZone = Math.abs(dx) <= 1 && Math.abs(dz) <= 1 && dy >= 5 && dy <= 7;
                        boolean tooth = outerRing && ((Math.abs(dx) + Math.abs(dz) + dy) % 2 == 0);

                        if (coreZone) {
                            set(center.add(dx, dy, dz),
                                    (dx == 0 && dz == 0 && dy == 6) ? Blocks.SEA_LANTERN : Blocks.BLUE_CONCRETE);
                        } else if (tooth) {
                            set(center.add(dx, dy, dz), Blocks.BONE_BLOCK);
                        } else if (outerRing) {
                            set(center.add(dx, dy, dz), Blocks.RED_NETHER_BRICKS);
                        }
                    }
                }
            }

            // Tiered dark pagoda roof above the maw.
            for (int dx = -5; dx <= 5; dx++) {
                for (int dz = -5; dz <= 5; dz++) {
                    int cheb = Math.max(Math.abs(dx), Math.abs(dz));
                    if (cheb == 5) {
                        set(center.add(dx, 9, dz), Blocks.RED_NETHER_BRICKS);
                    } else if (cheb == 4) {
                        set(center.add(dx, 9, dz), Blocks.DEEPSLATE_TILES);
                        set(center.add(dx, 10, dz), Blocks.POLISHED_BLACKSTONE_BRICKS);
                    } else if (cheb <= 3) {
                        set(center.add(dx, 10, dz), Blocks.DEEPSLATE_TILES);
                        if (cheb <= 2) set(center.add(dx, 11, dz), Blocks.POLISHED_BLACKSTONE_BRICKS);
                    }
                }
            }
            // Roof crest & bone accent.
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    set(center.add(dx, 12, dz), Blocks.RED_NETHER_BRICKS);
                }
            }
            set(center.add(0, 11, 4), Blocks.BONE_BLOCK);
            set(center.add(0, 11, -4), Blocks.BONE_BLOCK);

            // Sweeping curved horns rising from the sides/back.
            int[][] hornOffsets = {
                    {-4, 10, 0}, {-5, 11, 0}, {-6, 12, 1}, {-6, 13, 2},
                    {4, 10, 0},  {5, 11, 0},  {6, 12, 1},  {6, 13, 2},
                    {0, 12, -4}, {0, 13, -5}, {0, 14, -6}
            };
            for (int[] h : hornOffsets) {
                set(center.add(h[0], h[1], h[2]), Blocks.RED_NETHER_BRICKS);
            }
        }

        void build() {
            if (type.special == DomainType.Special.FLOWERS) {
                buildFlowers();
                return;
            }
            if (type.special == DomainType.Special.COURT) {
                buildCourt();
                return;
            }
            if (!type.hasDome()) return; // Idle Death Gamble: fireworks only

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

            if (type == DomainType.MALEVOLENT_SHRINE) buildMalevolentShrine();
            if (type.special == DomainType.Special.FLOOD) flood();
        }
    }
}
