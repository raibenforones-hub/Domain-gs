package com.palautog.domainexpansion;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.BundleContentsComponent;
import net.minecraft.component.type.ConsumableComponent;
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
import net.minecraft.item.consume.UseAction;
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
import net.minecraft.util.Hand;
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
 *    hold right-click for 30 seconds to automatically unleash one massive slash that kills anything it touches;
 *    getting hit while charging destroys the sword.
 */
public final class ShrineBlades {
    private ShrineBlades() {}

    private static final String KEY = "shrine_blade";
    private static final float NETHERITE_SWORD_DAMAGE = 8.0f;

    /** 30 seconds = 600 ticks at 20 TPS. */
    public static final int WORLD_CUTTING_CHARGE_TICKS = 600;

    /** World Cutting Slash is given on this pop number. */
    private static final int WORLD_CUTTING_EVERY = 3;
    private static final boolean REPEAT = true;

    private static final Path POP_FILE = FabricLoader.getInstance().getConfigDir()
            .resolve("domainexpansion_shrine_pops.txt");
    private static final Map<UUID, Integer> POPS = new HashMap<>();
    private static boolean popsLoaded;

    /** Tracks players currently charging World Cutting Slash (player UUID -> ticks held). */
    private static final Map<UUID, Integer> CHARGING_WCS = new HashMap<>();

    public enum Blade {
        DISMANTLE("dismantle", "Dismantle", Items.IRON_SWORD, Formatting.RED,
                "Right-click: five slashes fly 10 blocks ahead."),
        WORLD_CUTTING("world_cutting", "World Cutting Slash", Items.NETHERITE_SWORD, Formatting.DARK_RED,
                "Hold right-click for 30s: massive slash that kills anything (breaks if hit!).");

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

        if (b == Blade.WORLD_CUTTING) {
            // High consumeSeconds keeps the bow pull-back animation active past 30s so
            // tickWorldCuttingCharge fires the slash automatically at 100% (600 ticks).
            s.set(DataComponentTypes.CONSUMABLE, ConsumableComponent.builder()
                    .consumeSeconds(999.0f)
                    .useAction(UseAction.BOW)
                    .consumeParticles(false)
                    .build());
        }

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

    public static boolean isWorldCuttingSlash(ItemStack s) {
        return kindOf(s) == Blade.WORLD_CUTTING;
    }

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

    private static void give(ServerPlayerEntity p, ServerWorld w, Blade b) {
        ItemStack s = make(b);
        p.getInventory().insertStack(s);
        if (!s.isEmpty()) {
            ItemEntity drop = new ItemEntity(w, p.getX(), p.getY(), p.getZ(), s);
            drop.setVelocity(Vec3d.ZERO);
            drop.setPickupDelay(0);
            w.spawnEntity(drop);
        }
    }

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

    public static void clearBlades(ServerPlayerEntity p) {
        CHARGING_WCS.remove(p.getUuid());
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

    // ------------------------------------------------------------------ use & charge

    public static void startWorldCuttingCharge(PlayerEntity player, Hand hand) {
        player.setCurrentHand(hand);
        if (player instanceof ServerPlayerEntity sp) {
            CHARGING_WCS.putIfAbsent(sp.getUuid(), 0);
        }
    }

    public static void onPlayerDamaged(ServerPlayerEntity player, float damageTaken) {
        if (damageTaken <= 0f) return;
        UUID id = player.getUuid();
        boolean wasCharging = CHARGING_WCS.remove(id) != null;
        ItemStack active = player.getActiveItem();

        if (wasCharging || (player.isUsingItem() && isWorldCuttingSlash(active))) {
            Hand hand = player.getActiveHand();
            player.stopUsingItem();
            if (isWorldCuttingSlash(player.getStackInHand(hand))) {
                player.setStackInHand(hand, ItemStack.EMPTY);
            } else if (isWorldCuttingSlash(player.getMainHandStack())) {
                player.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
            } else if (isWorldCuttingSlash(player.getOffHandStack())) {
                player.setStackInHand(Hand.OFF_HAND, ItemStack.EMPTY);
            }

            ServerWorld w = (ServerWorld) player.getEntityWorld();
            w.playSound(null, player.getBlockPos(), SoundEvents.ENTITY_ITEM_BREAK.value(),
                    SoundCategory.PLAYERS, 1.5f, 0.7f);
            w.spawnParticles(ParticleTypes.LARGE_SMOKE,
                    player.getX(), player.getBodyY(0.5), player.getZ(),
                    25, 0.4, 0.5, 0.4, 0.05);
            player.sendMessage(Text.literal("Hit! World Cutting Slash shattered!")
                    .formatted(Formatting.RED, Formatting.BOLD), true);
        }
    }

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

    // ------------------------------------------------------------------ slashes & tick

    public static void tick(MinecraftServer server) {
        tickWorldCuttingCharge(server);

        if (TASKS.isEmpty()) return;
        Iterator<Task> it = TASKS.iterator();
        while (it.hasNext()) {
            if (!step(it.next())) it.remove();
        }
    }

    private static void tickWorldCuttingCharge(MinecraftServer server) {
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            UUID id = p.getUuid();
            if (p.isUsingItem() && isWorldCuttingSlash(p.getActiveItem())) {
                int ticks = CHARGING_WCS.getOrDefault(id, 0) + 1;
                CHARGING_WCS.put(id, ticks);

                int percent = Math.min(100, (ticks * 100) / WORLD_CUTTING_CHARGE_TICKS);
                float secondsLeft = Math.max(0f, (WORLD_CUTTING_CHARGE_TICKS - ticks) / 20.0f);
                p.sendMessage(
                        Text.literal(String.format("Charging World Cutting Slash: %d%% (%.1fs)", percent, secondsLeft))
                                .formatted(Formatting.DARK_RED, Formatting.BOLD),
                        true
                );

                if (ticks % 20 == 0) {
                    ServerWorld w = (ServerWorld) p.getEntityWorld();
                    float pitch = 0.6f + (ticks / (float) WORLD_CUTTING_CHARGE_TICKS) * 1.2f;
                    w.playSound(null, p.getBlockPos(), SoundEvents.BLOCK_RESPAWN_ANCHOR_CHARGE,
                            SoundCategory.PLAYERS, 0.8f, pitch);
                    w.spawnParticles(ParticleTypes.ENCHANTED_HIT,
                            p.getX(), p.getBodyY(0.5), p.getZ(),
                            12, 0.5, 0.6, 0.5, 0.1);
                }

                // Automatically unleashes the slash the moment it hits 100% (600 ticks / 30 seconds).
                if (ticks >= WORLD_CUTTING_CHARGE_TICKS) {
                    CHARGING_WCS.remove(id);
                    Hand hand = p.getActiveHand();
                    ItemStack active = p.getStackInHand(hand);
                    p.stopUsingItem();
                    ServerWorld w = (ServerWorld) p.getEntityWorld();
                    useBlade(w, p, active);
                }
            } else {
                CHARGING_WCS.remove(id);
            }
        }

        CHARGING_WCS.keySet().removeIf(uuid -> server.getPlayerManager().getPlayer(uuid) == null);
    }

    private static boolean step(Task t) {
        t.age++;
        if (t.blade == Blade.DISMANTLE) {
            if (t.age % 2 == 1) {
                int i = (t.age - 1) / 2;
                if (i < 5) dismantleSlash(t, 2.0 + 2.0 * i);
            }
            return t.age < 10;
        }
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

    private static void kill(ServerWorld w, LivingEntity e) {
        w.spawnParticles(ParticleTypes.CRIT, e.getX(), e.getBodyY(0.5), e.getZ(), 20, 0.4, 0.6, 0.4, 0.3);
        e.damage(w, w.getDamageSources().genericKill(), Float.MAX_VALUE);
        if (e.isAlive() && !(e instanceof PlayerEntity)) e.discard();
    }
}
