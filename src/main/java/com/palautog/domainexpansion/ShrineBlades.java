package com.palautog.domainexpansion;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.BundleContentsComponent;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.component.type.NbtComponent;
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
 * Malevolent Shrine blades. Single-use swords given when the domain is popped:
 *  - Dismantle (iron sword), every pop: five slashes fly 10 blocks ahead, each hitting like a netherite sword.
 *  - World Cutting Slash (netherite sword), only on the 3rd pop (and every 3rd pop after it):
 *    one massive slash that kills anything it touches.
 * They follow the same rules as the Shikigami spawn eggs: single use, deleted on death, never stored in
 * Ender Chests, can be dropped and given to other players, dropped on the ground if the inventory is full.
 */
public final class ShrineBlades {
    private ShrineBlades() {}

    private static final String KEY = "shrine_blade";
    private static final float NETHERITE_SWORD_DAMAGE = 8.0f;

    /** World Cutting Slash is given on this pop number. */
    private static final int WORLD_CUTTING_EVERY = 3;
    /** true: on the 3rd, 6th, 9th... pop. false: only on the 3rd pop, once. */
    private static final boolean REPEAT = true;

    private static final Path POP_FILE = FabricLoader.getInstance().getConfigDir()
            .resolve("domainexpansion_shrine_pops.txt");
    private static final Map<UUID, Integer> POPS = new HashMap<>();
    private static boolean popsLoaded;

    public enum Blade {
        DISMANTLE("dismantle", "Dismantle", Items.IRON_SWORD, Formatting.RED,
                "Right-click: five slashes fly 10 blocks ahead."),
        WORLD_CUTTING("world_cutting", "World Cutting Slash", Items.NETHERITE_SWORD, Formatting.DARK_RED,
                "Right-click: one massive slash that kills anything.");

        final String id;
        final String display;
        final Item item;
        final Formatting color;
        final String hint;

        Blade(String id, String display, Item item, Formatting color, String hint) {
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
        final Blade blade;
        final Vec3d origin;
        final Vec3d dir;
        int age;

        Task(ServerWorld world, UUID owner, Blade blade, Vec3d origin, Vec3d dir) {
            this.world = world;
            this.owner = owner;
            this.blade = blade;
            this.origin = origin;
            this.dir = dir;
        }
    }

    // ------------------------------------------------------------------ items

    public static ItemStack make(Blade b) {
        ItemStack s = new ItemStack(b.item, 1);
        NbtCompound n = new NbtCompound();
        n.putString(KEY, b.id);
        s.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(n));
        s.set(DataComponentTypes.CUSTOM_NAME, Text.literal(b.display)
                .styled(st -> st.withColor(b.color).withBold(true).withItalic(false)));
        s.set(DataComponentTypes.LORE, new LoreComponent(List.of(
                Text.literal(b.hint).styled(st -> st.withColor(Formatting.GRAY).withItalic(false)),
                Text.literal("Single use. Lost on death. Can't enter Ender Chests.")
                        .styled(st -> st.withColor(Formatting.DARK_GRAY).withItalic(false)))));
        s.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        return s;
    }

    public static Blade kindOf(ItemStack s) {
        if (s == null || s.isEmpty()) return null;
        NbtComponent d = s.get(DataComponentTypes.CUSTOM_DATA);
        if (d == null) return null;
        String id = d.copyNbt().getString(KEY, "");
        for (Blade b : Blade.values()) if (b.id.equals(id)) return b;
        return null;
    }

    public static boolean isBlade(ItemStack s) {
        return kindOf(s) != null;
    }

    /** True if the stack is a blade, or holds one inside a shulker box or bundle (any depth). */
    public static boolean holdsBlade(ItemStack s) {
        if (s == null || s.isEmpty()) return false;
        if (isBlade(s)) return true;
        ContainerComponent box = s.get(DataComponentTypes.CONTAINER);
        if (box != null) {
            for (ItemStack in : box.iterateNonEmpty()) if (holdsBlade(in)) return true;
        }
        BundleContentsComponent bundle = s.get(DataComponentTypes.BUNDLE_CONTENTS);
        if (bundle != null) {
            for (ItemStack in : bundle.iterate()) if (holdsBlade(in)) return true;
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
            // A broken file just restarts everyone's count.
        }
    }

    private static void savePops() {
        try {
            List<String> lines = new ArrayList<>();
            for (Map.Entry<UUID, Integer> e : POPS.entrySet()) lines.add(e.getKey() + "=" + e.getValue());
            Files.write(POP_FILE, lines);
        } catch (Exception ignored) {
            // The count stays in memory if the disk write fails.
        }
    }

    private static void give(ServerPlayerEntity p, ServerWorld w, Blade b) {
        ItemStack s = make(b);
        p.getInventory().insertStack(s);
        if (!s.isEmpty()) {
            // Inventory full: drop it on the ground at the player's feet, never delete it.
            ItemEntity drop = new ItemEntity(w, p.getX(), p.getY(), p.getZ(), s);
            drop.setVelocity(Vec3d.ZERO);
            drop.setPickupDelay(0);
            w.spawnEntity(drop);
        }
    }

    /**
     * Called on every Malevolent Shrine pop. Dismantle is given every time. World Cutting Slash is only
     * given on the 3rd pop (and every 3rd pop after that when REPEAT is true).
     */
    public static void onPop(ServerPlayerEntity p, ServerWorld w) {
        loadPops();
        int n = POPS.merge(p.getUuid(), 1, Integer::sum);
        savePops();

        boolean worldCutting = REPEAT ? n % WORLD_CUTTING_EVERY == 0 : n == WORLD_CUTTING_EVERY;
        give(p, w, Blade.DISMANTLE);
        if (worldCutting) give(p, w, Blade.WORLD_CUTTING);

        String msg;
        if (worldCutting) {
            msg = "Malevolent Shrine: you received Dismantle and World Cutting Slash.";
        } else {
            int next = REPEAT ? (n / WORLD_CUTTING_EVERY + 1) * WORLD_CUTTING_EVERY
                    : (n < WORLD_CUTTING_EVERY ? WORLD_CUTTING_EVERY : -1);
            msg = next > 0
                    ? "Malevolent Shrine: you received Dismantle. World Cutting Slash comes on pop " + next + "."
                    : "Malevolent Shrine: you received Dismantle.";
        }
        p.sendMessage(Text.literal(msg).formatted(Formatting.RED, Formatting.BOLD), false);
    }

    /** Dying deletes unused blades, just like unspawned eggs. */
    public static void clearBlades(ServerPlayerEntity p) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            if (isBlade(inv.getStack(i))) inv.setStack(i, ItemStack.EMPTY);
        }
        ScreenHandler h = p.currentScreenHandler;
        if (isBlade(h.getCursorStack())) h.setCursorStack(ItemStack.EMPTY);
        int inputs = h instanceof CraftingScreenHandler ? 9 : (h instanceof PlayerScreenHandler ? 4 : 0);
        for (int i = 1; i <= inputs; i++) {
            if (isBlade(h.getSlot(i).getStack())) h.getSlot(i).setStack(ItemStack.EMPTY);
        }
    }

    // ------------------------------------------------------------------ use

    /** Right-click with a blade: starts the slash and uses the item up (single use, even in creative). */
    public static void useBlade(ServerWorld w, ServerPlayerEntity p, ItemStack stack) {
        Blade b = kindOf(stack);
        if (b == null) return;
        TASKS.add(new Task(w, p.getUuid(), b, p.getEyePos(), p.getRotationVector().normalize()));
        if (b == Blade.DISMANTLE) {
            w.playSound(null, p.getBlockPos(), SoundEvents.ENTITY_WITHER_SHOOT, SoundCategory.PLAYERS, 1.0f, 1.6f);
        } else {
            w.playSound(null, p.getBlockPos(), SoundEvents.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.PLAYERS, 2.0f, 0.6f);
            w.playSound(null, p.getBlockPos(), SoundEvents.ENTITY_LIGHTNING_BOLT_THUNDER, SoundCategory.PLAYERS, 2.0f, 0.8f);
        }
        stack.decrement(1);
    }

    // ------------------------------------------------------------------ slashes

    public static void tick(MinecraftServer server) {
        if (TASKS.isEmpty()) return;
        Iterator<Task> it = TASKS.iterator();
        while (it.hasNext()) {
            if (!step(it.next())) it.remove();
        }
    }

    private static boolean step(Task t) {
        t.age++;
        if (t.blade == Blade.DISMANTLE) {
            // Five slashes, 2 blocks apart, one every 2 ticks: 2, 4, 6, 8 and 10 blocks ahead.
            if (t.age % 2 == 1) {
                int i = (t.age - 1) / 2;
                if (i < 5) dismantleSlash(t, 2.0 + 2.0 * i);
            }
            return t.age < 10;
        }
        // World Cutting Slash: one huge wall of cut sweeps forward 3 blocks per tick, up to 50 blocks.
        double d = 2.0 + 3.0 * t.age;
        if (d > 50.0) return false;
        worldCut(t, d);
        return true;
    }

    private static boolean valid(Task t, LivingEntity e) {
        return e.isAlive()
                && !e.getUuid().equals(t.owner)
                && !(e instanceof ArmorStandEntity)
                && !e.isSpectator()
                && !Shikigami.isOwnedBy(e, t.owner);
    }

    private static void dismantleSlash(Task t, double dist) {
        ServerWorld w = t.world;
        Vec3d p = t.origin.add(t.dir.multiply(dist));
        w.spawnParticles(ParticleTypes.SWEEP_ATTACK, p.x, p.y, p.z, 2, 0.3, 0.3, 0.3, 0);
        w.spawnParticles(ParticleTypes.CRIT, p.x, p.y, p.z, 10, 0.6, 0.6, 0.6, 0.2);

        PlayerEntity owner = w.getPlayerByUuid(t.owner);
        DamageSource src = owner != null ? w.getDamageSources().playerAttack(owner) : w.getDamageSources().magic();

        double r = 1.7;
        Box box = new Box(p.x - r, p.y - r, p.z - r, p.x + r, p.y + r, p.z + r);
        for (LivingEntity e : w.getEntitiesByClass(LivingEntity.class, box, x -> valid(t, x))) {
            Vec3d mid = e.getEntityPos().add(0, e.getHeight() / 2.0, 0);
            if (mid.squaredDistanceTo(p) <= r * r) e.damage(w, src, NETHERITE_SWORD_DAMAGE);
        }
    }

    private static void worldCut(Task t, double d) {
        ServerWorld w = t.world;
        Vec3d p = t.origin.add(t.dir.multiply(d));
        Vec3d right = t.dir.crossProduct(new Vec3d(0, 1, 0));
        if (right.lengthSquared() < 1.0e-4) right = new Vec3d(1, 0, 0);
        right = right.normalize();
        Vec3d up = right.crossProduct(t.dir).normalize();

        // The slash is a wall 32 blocks wide and 16 blocks tall.
        for (int lat = -16; lat <= 16; lat += 2) {
            Vec3d q = p.add(right.multiply(lat));
            w.spawnParticles(ParticleTypes.SWEEP_ATTACK, q.x, q.y, q.z, 1, 0.2, 0.2, 0.2, 0);
        }
        for (int v = -8; v <= 8; v += 2) {
            Vec3d q = p.add(up.multiply(v));
            w.spawnParticles(ParticleTypes.END_ROD, q.x, q.y, q.z, 2, 0.2, 0.2, 0.2, 0.02);
        }

        Box box = new Box(p.x - 20, p.y - 20, p.z - 20, p.x + 20, p.y + 20, p.z + 20);
        for (LivingEntity e : w.getEntitiesByClass(LivingEntity.class, box, x -> valid(t, x))) {
            Vec3d rel = e.getEntityPos().add(0, e.getHeight() / 2.0, 0).subtract(p);
            if (Math.abs(rel.dotProduct(t.dir)) <= 2.5
                    && Math.abs(rel.dotProduct(right)) <= 16.0
                    && Math.abs(rel.dotProduct(up)) <= 8.0) {
                kill(w, e);
            }
        }
    }

    /** Kills even invulnerable and creative-mode targets. Anything that survives the damage is removed. */
    private static void kill(ServerWorld w, LivingEntity e) {
        w.spawnParticles(ParticleTypes.CRIT, e.getX(), e.getBodyY(0.5), e.getZ(), 20, 0.4, 0.6, 0.4, 0.3);
        e.damage(w, w.getDamageSources().genericKill(), Float.MAX_VALUE);
        if (e.isAlive() && !(e instanceof PlayerEntity)) e.discard();
    }
}
