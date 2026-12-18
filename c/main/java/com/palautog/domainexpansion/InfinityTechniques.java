package com.palautog.domainexpansion;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.BundleContentsComponent;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.particle.DustParticleEffect;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Limitless / Infinity techniques granted when activating Infinite Void:
 *  - 1st pop: Lapsed Blue (Blue Dye) - 10s attraction + repulsion singularity that traps targets.
 *  - 2nd pop: Reversal Red (Red Dye) - massive non-destructive explosion dealing heavy blast damage.
 *  - 3rd pop: Hollow Purple (Purple Dye) - 15s Blue+Red convergence animation followed by a massive
 *    destructive purple sphere that destroys blocks in its path and deals heavy (non-oneshot) damage.
 */
public final class InfinityTechniques {
    private InfinityTechniques() {}

    private static final String KEY = "infinity_technique";

    private static final DustParticleEffect BLUE_DUST = new DustParticleEffect(0x1E90FF, 2.2f);
    private static final DustParticleEffect RED_DUST = new DustParticleEffect(0xFF2424, 2.2f);
    private static final DustParticleEffect PURPLE_DUST = new DustParticleEffect(0x9B30FF, 3.0f);

    private static final Path POP_FILE = FabricLoader.getInstance().getConfigDir()
            .resolve("domainexpansion_infinity_pops.txt");
    private static final Map<UUID, Integer> POPS = new HashMap<>();
    private static boolean popsLoaded;

    public enum Technique {
        LAPSED_BLUE("lapsed_blue", "Lapsed Blue", Items.BLUE_DYE, Formatting.AQUA,
                "Right-click: creates a 10s gravitational vortex that traps enemies."),
        REVERSAL_RED("reversal_red", "Reversal Red", Items.RED_DYE, Formatting.RED,
                "Right-click: unleashes a massive shockwave explosion (no block damage)."),
        HOLLOW_PURPLE("hollow_purple", "Hollow Purple", Items.PURPLE_DYE, Formatting.LIGHT_PURPLE,
                "Right-click: 15s convergence, then fires a destructive imaginary mass.");

        final String id;
        final String display;
        final Item item;
        final Formatting color;
        final String hint;

        Technique(String id, String display, Item item, Formatting color, String hint) {
            this.id = id;
            this.display = display;
            this.item = item;
            this.color = color;
            this.hint = hint;
        }
    }

    private static final List<Task> TASKS = new ArrayList<>();

    private static final class Task {
        final ServerWorld world;
        final UUID owner;
        final Technique tech;
        Vec3d pos;
        Vec3d dir;
        int age;
        boolean fired; // used by Hollow Purple after the 15s convergence animation

        Task(ServerWorld world, UUID owner, Technique tech, Vec3d pos, Vec3d dir) {
            this.world = world;
            this.owner = owner;
            this.tech = tech;
            this.pos = pos;
            this.dir = dir;
        }
    }

    // ------------------------------------------------------------------ items

    public static ItemStack make(Technique t) {
        ItemStack s = new ItemStack(t.item, 1);
        NbtCompound n = new NbtCompound();
        n.putString(KEY, t.id);
        s.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(n));
        s.set(DataComponentTypes.CUSTOM_NAME, Text.literal(t.display)
                .styled(st -> st.withColor(t.color).withBold(true).withItalic(false)));
        s.set(DataComponentTypes.LORE, new LoreComponent(List.of(
                Text.literal(t.hint).styled(st -> st.withColor(Formatting.GRAY).withItalic(false)),
                Text.literal("Single use. Lost on death. Can't enter Ender Chests.")
                        .styled(st -> st.withColor(Formatting.DARK_GRAY).withItalic(false)))));
        s.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        return s;
    }

    public static Technique kindOf(ItemStack s) {
        if (s == null || s.isEmpty()) return null;
        NbtComponent d = s.get(DataComponentTypes.CUSTOM_DATA);
        if (d == null) return null;
        String id = d.copyNbt().getString(KEY, "");
        for (Technique t : Technique.values()) if (t.id.equals(id)) return t;
        return null;
    }

    public static boolean isTechnique(ItemStack s) {
        return kindOf(s) != null;
    }

    /** True if the stack is an Infinity technique item, or holds one inside a shulker box or bundle. */
    public static boolean holdsTechnique(ItemStack s) {
        if (s == null || s.isEmpty()) return false;
        if (isTechnique(s)) return true;
        ContainerComponent box = s.get(DataComponentTypes.CONTAINER);
        if (box != null) {
            for (ItemStack in : box.iterateNonEmpty()) if (holdsTechnique(in)) return true;
        }
        BundleContentsComponent bundle = s.get(DataComponentTypes.BUNDLE_CONTENTS);
        if (bundle != null) {
            for (ItemStack in : bundle.iterate()) if (holdsTechnique(in)) return true;
        }
        return false;
    }

    private static void loadPops() {
        if (popsLoaded) return;
        popsLoaded = true;
        try {
            if (Files.exists(POP_FILE)) {
                for (String line : Files.readAllLines(POP_FILE)) {
                    String[] kv = line.split("=");
                    if (kv.length == 2) POPS.put(UUID.fromString(kv[0].trim()), Integer.parseInt(kv[1].trim()));
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void savePops() {
        try {
            List<String> lines = new ArrayList<>();
            for (Map.Entry<UUID, Integer> e : POPS.entrySet()) lines.add(e.getKey() + "=" + e.getValue());
            Files.write(POP_FILE, lines);
        } catch (Exception ignored) {
        }
    }

    private static void give(ServerPlayerEntity p, ServerWorld w, Technique t) {
        ItemStack s = make(t);
        p.getInventory().insertStack(s);
        if (!s.isEmpty()) {
            ItemEntity drop = new ItemEntity(w, p.getX(), p.getY(), p.getZ(), s);
            drop.setVelocity(Vec3d.ZERO);
            drop.setPickupDelay(0);
            w.spawnEntity(drop);
        }
    }

    /**
     * Called every time Infinite Void is activated:
     *  - Pop 1 (and 4, 7...): Lapsed Blue
     *  - Pop 2 (and 5, 8...): Reversal Red
     *  - Pop 3 (and 6, 9...): Hollow Purple
     */
    public static void onVoidPop(ServerPlayerEntity p, ServerWorld w) {
        loadPops();
        int n = POPS.merge(p.getUuid(), 1, Integer::sum);
        savePops();

        int mod = n % 3;
        Technique granted = switch (mod) {
            case 1 -> Technique.LAPSED_BLUE;
            case 2 -> Technique.REVERSAL_RED;
            default -> Technique.HOLLOW_PURPLE;
        };

        give(p, w, granted);
        p.sendMessage(Text.literal("Infinite Void (Pop #" + n + "): you received " + granted.display + "!")
                .formatted(granted.color, Formatting.BOLD), false);
    }

    /** Dying deletes unused Infinity technique items. */
    public static void clearTechniques(ServerPlayerEntity p) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            if (isTechnique(inv.getStack(i))) inv.setStack(i, ItemStack.EMPTY);
        }
        ScreenHandler h = p.currentScreenHandler;
        if (isTechnique(h.getCursorStack())) h.setCursorStack(ItemStack.EMPTY);
        int inputs = h instanceof CraftingScreenHandler ? 9 : (h instanceof PlayerScreenHandler ? 4 : 0);
        for (int i = 1; i <= inputs; i++) {
            if (isTechnique(h.getSlot(i).getStack())) h.getSlot(i).setStack(ItemStack.EMPTY);
        }
    }

    // ------------------------------------------------------------------ use

    public static void useTechnique(ServerWorld w, ServerPlayerEntity p, ItemStack stack) {
        Technique t = kindOf(stack);
        if (t == null) return;

        Vec3d dir = p.getRotationVector().normalize();
        Vec3d startPos = switch (t) {
            case LAPSED_BLUE -> p.getEyePos().add(dir.multiply(8.0));
            case REVERSAL_RED -> p.getEyePos().add(dir.multiply(1.5));
            case HOLLOW_PURPLE -> p.getEyePos().add(dir.multiply(3.5));
        };

        TASKS.add(new Task(w, p.getUuid(), t, startPos, dir));

        switch (t) {
            case LAPSED_BLUE -> w.playSound(null, p.getBlockPos(), SoundEvents.ENTITY_ENDERMAN_TELEPORT,
                    SoundCategory.PLAYERS, 1.5f, 0.6f);
            case REVERSAL_RED -> w.playSound(null, p.getBlockPos(), SoundEvents.ENTITY_BLAZE_SHOOT,
                    SoundCategory.PLAYERS, 1.5f, 0.7f);
            case HOLLOW_PURPLE -> {
                w.playSound(null, p.getBlockPos(), SoundEvents.BLOCK_BEACON_ACTIVATE,
                        SoundCategory.PLAYERS, 2.0f, 1.2f);
                p.sendMessage(Text.literal("Converging Limitless: Blue and Red...")
                        .formatted(Formatting.LIGHT_PURPLE, Formatting.BOLD), true);
            }
        }

        stack.decrement(1);
    }

    // ------------------------------------------------------------------ tick

    public static void tick(MinecraftServer server) {
        if (TASKS.isEmpty()) return;
        Iterator<Task> it = TASKS.iterator();
        while (it.hasNext()) {
            if (!step(it.next())) it.remove();
        }
    }

    private static boolean validTarget(Task t, Entity e) {
        if (!e.isAlive() || e.getUuid().equals(t.owner) || e instanceof ArmorStandEntity) return false;
        if (e instanceof PlayerEntity pe && pe.isSpectator()) return false;
        if (e instanceof LivingEntity le && Shikigami.isOwnedBy(le, t.owner)) return false;
        return e instanceof LivingEntity;
    }

    private static boolean step(Task t) {
        t.age++;
        return switch (t.tech) {
            case LAPSED_BLUE -> stepBlue(t);
            case REVERSAL_RED -> stepRed(t);
            case HOLLOW_PURPLE -> stepPurple(t);
        };
    }

    // ---------------------------------------------------------- Lapsed Blue (10s)

    private static boolean stepBlue(Task t) {
        ServerWorld w = t.world;
        int maxTicks = 200; // 10 seconds

        // Swirling blue gravitational core particles
        for (int i = 0; i < 16; i++) {
            double angle = (t.age * 0.35) + (i * Math.PI * 2 / 16.0);
            double radius = 1.2 + Math.sin(t.age * 0.25 + i) * 0.5;
            double ox = Math.cos(angle) * radius;
            double oz = Math.sin(angle) * radius;
            double oy = Math.cos(angle * 2) * 0.8;
            w.spawnParticles(BLUE_DUST, t.pos.x + ox, t.pos.y + oy, t.pos.z + oz, 1, 0, 0, 0, 0);
        }
        if (t.age % 4 == 0) {
            w.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, t.pos.x, t.pos.y, t.pos.z, 6, 0.6, 0.6, 0.6, 0.02);
        }
        if (t.age % 20 == 0) {
            w.playSound(null, BlockPos.ofFloored(t.pos), SoundEvents.BLOCK_PORTAL_AMBIENT,
                    SoundCategory.PLAYERS, 1.0f, 1.5f);
        }

        // Simultaneous attraction + repulsion trap within 9 blocks
        double pullRadius = 9.0;
        Box box = new Box(t.pos.x - pullRadius, t.pos.y - pullRadius, t.pos.z - pullRadius,
                t.pos.x + pullRadius, t.pos.y + pullRadius, t.pos.z + pullRadius);

        PlayerEntity owner = w.getPlayerByUuid(t.owner);
        DamageSource src = owner != null ? w.getDamageSources().playerAttack(owner) : w.getDamageSources().magic();

        for (LivingEntity e : w.getEntitiesByClass(LivingEntity.class, box, ent -> validTarget(t, ent))) {
            Vec3d center = e.getEntityPos().add(0, e.getHeight() * 0.5, 0);
            Vec3d toCenter = t.pos.subtract(center);
            double dist = toCenter.length();
            if (dist > pullRadius) continue;

            if (dist > 1.35) {
                // Strong attraction pulling targets into the singularity
                Vec3d pull = toCenter.normalize().multiply(0.55);
                e.setVelocity(e.getVelocity().multiply(0.4).add(pull));
            } else {
                // At the core: rapid push-and-pull oscillation so they violently jitter/get stuck
                Vec3d repelDir = dist > 0.05 ? toCenter.normalize().negate() : new Vec3d(0, 1, 0);
                double sign = (t.age % 2 == 0) ? 1.0 : -0.95;
                e.setVelocity(repelDir.multiply(0.85 * sign).add(0, 0.12, 0));
            }
            e.velocityModified = true;
            e.fallDistance = 0f;

            // Light crushing ticks every second
            if (t.age % 20 == 0) {
                e.damage(w, src, 2.0f);
            }
        }

        return t.age < maxTicks;
    }

    // ---------------------------------------------------------- Reversal Red

    private static boolean stepRed(Task t) {
        ServerWorld w = t.world;
        double speed = 1.8;
        t.pos = t.pos.add(t.dir.multiply(speed));

        w.spawnParticles(RED_DUST, t.pos.x, t.pos.y, t.pos.z, 14, 0.35, 0.35, 0.35, 0.02);
        w.spawnParticles(ParticleTypes.FLAME, t.pos.x, t.pos.y, t.pos.z, 6, 0.2, 0.2, 0.2, 0.01);

        BlockPos bp = BlockPos.ofFloored(t.pos);
        boolean hitBlock = !w.isOutOfHeightLimit(bp) && !w.getBlockState(bp).isAir();
        Box hitBox = new Box(t.pos.x - 1.5, t.pos.y - 1.5, t.pos.z - 1.5,
                t.pos.x + 1.5, t.pos.y + 1.5, t.pos.z + 1.5);
        boolean hitEntity = !w.getEntitiesByClass(LivingEntity.class, hitBox, e -> validTarget(t, e)).isEmpty();

        if (hitBlock || hitEntity || t.age >= 12) {
            detonateRed(t);
            return false;
        }
        return true;
    }

    private static void detonateRed(Task t) {
        ServerWorld w = t.world;
        Vec3d c = t.pos;

        // Visual & audio explosion WITHOUT breaking any blocks
        w.playSound(null, BlockPos.ofFloored(c), SoundEvents.ENTITY_GENERIC_EXPLODE.value(),
                SoundCategory.PLAYERS, 3.0f, 0.65f);
        w.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, c.x, c.y, c.z, 4, 1.5, 1.5, 1.5, 0);
        w.spawnParticles(RED_DUST, c.x, c.y, c.z, 120, 4.0, 4.0, 4.0, 0.1);
        w.spawnParticles(ParticleTypes.FLAME, c.x, c.y, c.z, 80, 3.5, 3.5, 3.5, 0.25);

        PlayerEntity owner = w.getPlayerByUuid(t.owner);
        DamageSource src = owner != null ? w.getDamageSources().explosion(owner, owner) : w.getDamageSources().magic();

        double radius = 9.0;
        Box box = new Box(c.x - radius, c.y - radius, c.z - radius, c.x + radius, c.y + radius, c.z + radius);
        for (LivingEntity e : w.getEntitiesByClass(LivingEntity.class, box, ent -> validTarget(t, ent))) {
            Vec3d delta = e.getEntityPos().add(0, e.getHeight() * 0.5, 0).subtract(c);
            double dist = delta.length();
            if (dist > radius) continue;

            double falloff = Math.max(0.35, 1.0 - (dist / radius));
            e.damage(w, src, (float) (16.0 * falloff));

            Vec3d knock = (dist > 0.05 ? delta.normalize() : new Vec3d(0, 1, 0)).multiply(2.4 * falloff);
            e.setVelocity(e.getVelocity().add(knock.x, Math.max(0.6, knock.y + 0.5), knock.z));
            e.velocityModified = true;
        }
    }

    // ---------------------------------------------------------- Hollow Purple (15s cutscene + sphere)

    private static boolean stepPurple(Task t) {
        ServerWorld w = t.world;
        int chargeTicks = 300; // 15 seconds

        // Phase 1: 15-second Blue + Red convergence animation in front of the caster
        if (!t.fired) {
            PlayerEntity caster = w.getPlayerByUuid(t.owner);
            if (caster == null || !caster.isAlive()) return false;

            t.dir = caster.getRotationVector().normalize();
            Vec3d anchor = caster.getEyePos().add(t.dir.multiply(4.0));
            t.pos = anchor;

            Vec3d right = t.dir.crossProduct(new Vec3d(0, 1, 0));
            if (right.lengthSquared() < 1.0e-4) right = new Vec3d(1, 0, 0);
            right = right.normalize();
            Vec3d up = right.crossProduct(t.dir).normalize();

            double progress = Math.min(1.0, t.age / (double) chargeTicks);
            double separation = 3.2 * (1.0 - progress); // Slowly merges from 3.2 blocks apart to 0
            double orbitAngle = t.age * 0.18;

            Vec3d offset = right.multiply(Math.cos(orbitAngle) * separation)
                    .add(up.multiply(Math.sin(orbitAngle) * separation));

            Vec3d bluePos = anchor.add(offset);
            Vec3d redPos = anchor.subtract(offset);

            // Render Blue & Red spheres spiraling together
            spawnSphere(w, BLUE_DUST, bluePos, 0.75, 14);
            spawnSphere(w, RED_DUST, redPos, 0.75, 14);

            // Once almost merged (last 2.5 seconds), purple sparks erupt at the center
            if (progress > 0.82) {
                spawnSphere(w, PURPLE_DUST, anchor, 1.1 * (progress - 0.8) * 5.0, 18);
                w.spawnParticles(ParticleTypes.END_ROD, anchor.x, anchor.y, anchor.z, 4, 0.5, 0.5, 0.5, 0.05);
            }

            if (caster instanceof ServerPlayerEntity sp) {
                int pct = (int) (progress * 100);
                float rem = Math.max(0f, (chargeTicks - t.age) / 20.0f);
                sp.sendMessage(Text.literal(String.format("Hollow Purple: %d%% (%.1fs)", pct, rem))
                        .formatted(Formatting.LIGHT_PURPLE, Formatting.BOLD), true);
            }

            if (t.age % 20 == 0) {
                float pitch = 0.6f + (float) progress * 1.3f;
                w.playSound(null, caster.getBlockPos(), SoundEvents.BLOCK_RESPAWN_ANCHOR_CHARGE,
                        SoundCategory.PLAYERS, 1.2f, pitch);
            }

            if (t.age >= chargeTicks) {
                t.fired = true;
                t.age = 0;
                w.playSound(null, caster.getBlockPos(), SoundEvents.ENTITY_WARDEN_SONIC_BOOM,
                        SoundCategory.PLAYERS, 3.0f, 0.55f);
                w.playSound(null, caster.getBlockPos(), SoundEvents.ENTITY_LIGHTNING_BOLT_THUNDER,
                        SoundCategory.PLAYERS, 2.5f, 0.7f);
                w.spawnParticles(ParticleTypes.FLASH, anchor.x, anchor.y, anchor.z, 2, 0, 0, 0, 0);
            }
            return true;
        }

        // Phase 2: Spherical Hollow Purple projectile that destroys blocks & deals heavy (non-oneshot) damage
        double speed = 1.6;
        t.pos = t.pos.add(t.dir.multiply(speed));
        double sphereRadius = 3.2;

        // Dense spherical purple particle shell + core
        spawnSphere(w, PURPLE_DUST, t.pos, sphereRadius, 48);
        w.spawnParticles(ParticleTypes.DRAGON_BREATH, t.pos.x, t.pos.y, t.pos.z, 25, 1.6, 1.6, 1.6, 0.04);
        w.spawnParticles(ParticleTypes.PORTAL, t.pos.x, t.pos.y, t.pos.z, 30, 2.0, 2.0, 2.0, 0.2);

        // Destroy every breakable block inside the sphere
        int rCeil = (int) Math.ceil(sphereRadius);
        BlockPos centerBp = BlockPos.ofFloored(t.pos);
        for (int dx = -rCeil; dx <= rCeil; dx++) {
            for (int dy = -rCeil; dy <= rCeil; dy++) {
                for (int dz = -rCeil; dz <= rCeil; dz++) {
                    if (dx * dx + dy * dy + dz * dz > sphereRadius * sphereRadius) continue;
                    BlockPos bp = centerBp.add(dx, dy, dz);
                    if (w.isOutOfHeightLimit(bp)) continue;
                    BlockState state = w.getBlockState(bp);
                    if (state.isAir() || state.getHardness(w, bp) < 0) continue; // keep bedrock/unbreakable
                    w.setBlockState(bp, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS);
                }
            }
        }

        // Damage entities in its path: high damage (18.0f = 9 hearts), enough to devastate but not one-shot a full-HP player
        PlayerEntity owner = w.getPlayerByUuid(t.owner);
        DamageSource src = owner != null ? w.getDamageSources().indirectMagic(owner, owner) : w.getDamageSources().magic();

        Box box = new Box(t.pos.x - sphereRadius, t.pos.y - sphereRadius, t.pos.z - sphereRadius,
                t.pos.x + sphereRadius, t.pos.y + sphereRadius, t.pos.z + sphereRadius);
        for (LivingEntity e : w.getEntitiesByClass(LivingEntity.class, box, ent -> validTarget(t, ent))) {
            // Only hit once every 10 ticks so it doesn't multi-tick one-shot a player
            if (e.hurtTime <= 0) {
                e.damage(w, src, 18.0f);
                e.setVelocity(t.dir.multiply(1.5).add(0, 0.4, 0));
                e.velocityModified = true;
            }
        }

        // Travels up to 48 blocks (30 ticks at 1.6 blocks/tick)
        return t.age < 30;
    }

    private static void spawnSphere(ServerWorld w, DustParticleEffect dust, Vec3d center, double radius, int points) {
        for (int i = 0; i < points; i++) {
            double u = w.random.nextDouble();
            double v = w.random.nextDouble();
            double theta = 2.0 * Math.PI * u;
            double phi = Math.acos(2.0 * v - 1.0);
            double x = center.x + radius * Math.sin(phi) * Math.cos(theta);
            double y = center.y + radius * Math.sin(phi) * Math.sin(theta);
            double z = center.z + radius * Math.cos(phi);
            w.spawnParticles(dust, x, y, z, 1, 0, 0, 0, 0);
        }
    }
}
