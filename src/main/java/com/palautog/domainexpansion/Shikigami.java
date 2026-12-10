package com.palautog.domainexpansion;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.BundleContentsComponent;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.component.type.PotionContentsComponent;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityPose;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LightningEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.MovementType;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.attribute.EntityAttributeInstance;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.passive.FrogEntity;
import net.minecraft.util.hit.HitResult;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.entity.effect.StatusEffect;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.mob.SlimeEntity;
import net.minecraft.entity.passive.WanderingTraderEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.potion.Potions;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.Generic3x3ContainerScreenHandler;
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
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.TradeOfferList;
import net.minecraft.village.TradedItem;
import net.minecraft.world.Heightmap;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Chimera Shadow Garden: the 10 Shikigami, their spawn eggs, custom AI, owner-only effects,
 * and the rule checker. Everything is server-side and uses only vanilla items and entities.
 */
public final class Shikigami {
    private Shikigami() {}

    // ------------------------------------------------------------------ kinds

    public enum Kind {
        DIVINE_DOGS("divine_dogs", "Divine Dogs", Items.WOLF_SPAWN_EGG, 2, 300, EntityType.WOLF, Formatting.GRAY),
        GREAT_GUARDIAN("great_guardian", "Great Guardian", Items.ELDER_GUARDIAN_SPAWN_EGG, 1, 180, EntityType.ELDER_GUARDIAN, Formatting.DARK_AQUA),
        TOAD("toad", "Toad", Items.FROG_SPAWN_EGG, 30, 120, EntityType.FROG, Formatting.GREEN),
        NUE("nue", "Nue", Items.PHANTOM_SPAWN_EGG, 1, 60, EntityType.PHANTOM, Formatting.YELLOW),
        MAX_CAMEL("max_camel", "Max Camel", Items.CAMEL_HUSK_SPAWN_EGG, 1, 180, EntityType.CAMEL_HUSK, Formatting.GOLD),
        RABBIT_ESCAPE("rabbit_escape", "Rabbit Escape", Items.RABBIT_SPAWN_EGG, 30, 60, EntityType.RABBIT, Formatting.WHITE),
        BREEZEFULL_FUNERAL("breezefull_funeral", "Breezefull Funeral", Items.BREEZE_SPAWN_EGG, 3, 120, EntityType.BREEZE, Formatting.AQUA),
        ROUND_TRADER("round_trader", "Round Trader", Items.WANDERING_TRADER_SPAWN_EGG, 1, 300, EntityType.WANDERING_TRADER, Formatting.BLUE),
        BILLYBERT("billybert", "Billybert", Items.SLIME_SPAWN_EGG, 5, 10, EntityType.SLIME, Formatting.LIGHT_PURPLE),
        MAHORAGA("mahoraga", "Eight-Handled Sword Divergent Sila Divine General Mahoraga",
                Items.WARDEN_SPAWN_EGG, 1, 0, EntityType.WARDEN, Formatting.DARK_RED);

        final String id;
        final String display;
        final Item egg;
        final int count;
        final int lifeSec; // 0 = no despawn timer
        final EntityType<? extends MobEntity> type;
        final Formatting color;

        Kind(String id, String display, Item egg, int count, int lifeSec,
             EntityType<? extends MobEntity> type, Formatting color) {
            this.id = id;
            this.display = display;
            this.egg = egg;
            this.count = count;
            this.lifeSec = lifeSec;
            this.type = type;
            this.color = color;
        }
    }

    // ------------------------------------------------------------------ state

    private static final String TAG = "domainexpansion_shiki";
    private static final String EGG_KEY = "shiki";
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("domainexpansion_progress.txt");

    /** Chimera Shadow Garden pops per player (persisted). */
    private static final Map<UUID, Integer> POPS = new HashMap<>();
    private static final Map<UUID, Summon> SUMMONS = new HashMap<>();
    private static final Map<UUID, Map<Kind, Ledger>> LEDGERS = new HashMap<>();
    private static MinecraftServer server;

    private static final class Summon {
        final MobEntity mob;
        final ServerWorld world;
        final UUID owner;
        final Kind kind;
        final long expMs;
        long nextAct;
        float lastHealth;
        boolean aiTaken;
        LivingEntity target;
        int phase;
        double hx, hz, vy;
        int tongueLeft;
        LivingEntity tongueTarget;
        boolean swungBefore;
        Vec3d wanderGoal;
        long wanderUntil;
        long now;

        Summon(MobEntity mob, ServerWorld world, UUID owner, Kind kind, long expMs) {
            this.mob = mob;
            this.world = world;
            this.owner = owner;
            this.kind = kind;
            this.expMs = expMs;
        }
    }

    /** Everything one owner's Shikigami type has applied, so it can be removed the moment the last one dies. */
    private static final class Ledger {
        final Set<RegistryEntry<StatusEffect>> ownerEffects = new HashSet<>();
        final Set<RegistryEntry<StatusEffect>> victimEffects = new HashSet<>();
        final Set<UUID> victims = new HashSet<>();
    }

    // ------------------------------------------------------------------ progress file

    public static void init() {
        try {
            if (Files.exists(FILE)) {
                for (String line : Files.readAllLines(FILE)) {
                    String[] kv = line.split("=");
                    if (kv.length == 2) POPS.put(UUID.fromString(kv[0].trim()), Integer.parseInt(kv[1].trim()));
                }
            }
        } catch (Exception ignored) {
            // A broken progress file simply starts everyone over.
        }
    }

    private static void save() {
        try {
            List<String> lines = new ArrayList<>();
            for (Map.Entry<UUID, Integer> e : POPS.entrySet()) lines.add(e.getKey() + "=" + e.getValue());
            Files.write(FILE, lines);
        } catch (Exception ignored) {
            // Progress stays in memory if the disk write fails.
        }
    }

    // ------------------------------------------------------------------ eggs

    public static ItemStack makeEgg(Kind k) {
        ItemStack s = new ItemStack(k.egg, k.count);
        NbtCompound n = new NbtCompound();
        n.putString(EGG_KEY, k.id);
        s.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(n));
        s.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Shikigami: " + k.display)
                .styled(st -> st.withColor(k.color).withBold(true).withItalic(false)));
        s.set(DataComponentTypes.LORE, new LoreComponent(List.of(
                Text.literal("Single-use. Right-click a block to summon.")
                        .styled(st -> st.withColor(Formatting.GRAY).withItalic(false)),
                Text.literal("Lost on death. Can't enter Ender Chests.")
                        .styled(st -> st.withColor(Formatting.DARK_GRAY).withItalic(false)))));
        s.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        return s;
    }

    public static Kind eggKind(ItemStack s) {
        if (s == null || s.isEmpty()) return null;
        NbtComponent d = s.get(DataComponentTypes.CUSTOM_DATA);
        if (d == null) return null;
        String id = d.copyNbt().getString(EGG_KEY, "");
        for (Kind k : Kind.values()) if (k.id.equals(id)) return k;
        return null;
    }

    public static boolean isEgg(ItemStack s) {
        return eggKind(s) != null;
    }

    /** True if this entity is a Shikigami summoned by the given player. */
    public static boolean isOwnedBy(Entity e, UUID owner) {
        Summon s = SUMMONS.get(e.getUuid());
        return s != null && s.owner.equals(owner);
    }

    /** True if the stack is an egg, or holds one inside a shulker box or bundle (any depth). */
    public static boolean holdsEgg(ItemStack s) {
        if (s == null || s.isEmpty()) return false;
        if (isEgg(s)) return true;
        ContainerComponent box = s.get(DataComponentTypes.CONTAINER);
        if (box != null) {
            for (ItemStack in : box.iterateNonEmpty()) if (holdsEgg(in)) return true;
        }
        BundleContentsComponent bundle = s.get(DataComponentTypes.BUNDLE_CONTENTS);
        if (bundle != null) {
            for (ItemStack in : bundle.iterate()) if (holdsEgg(in)) return true;
        }
        return false;
    }

    /** Called on every Chimera Shadow Garden pop. Gives the next egg and returns the cooldown in ms. */
    public static long onChimeraPop(ServerPlayerEntity p, ServerWorld w) {
        int n = POPS.merge(p.getUuid(), 1, Integer::sum);
        save();

        Kind k = Kind.values()[(n - 1) % 10];
        ItemStack egg = makeEgg(k);
        p.getInventory().insertStack(egg);
        if (!egg.isEmpty()) {
            // Inventory full: drop it on the ground at the player's feet, never delete it.
            ItemEntity drop = new ItemEntity(w, p.getX(), p.getY(), p.getZ(), egg);
            drop.setVelocity(Vec3d.ZERO);
            drop.setPickupDelay(0);
            w.spawnEntity(drop);
        }
        p.sendMessage(Text.literal("Shikigami unlocked: " + k.display + " (" + ((n - 1) % 10 + 1) + "/10)")
                .formatted(k.color, Formatting.BOLD), false);

        // From the 11th pop onward Chimera Shadow Garden has a 40 minute cooldown.
        return n >= 11 ? 40L * 60L * 1000L : 30L * 60L * 1000L;
    }

    /** Right-click with an egg on a block. Eggs never run vanilla spawning. */
    public static void useEgg(ServerWorld w, ServerPlayerEntity p, ItemStack stack, Vec3d at) {
        Kind k = eggKind(stack);
        if (k == null) return;
        if (summon(w, p, k, at)) stack.decrement(1); // single use, even in creative
    }

    /** Dying deletes unspawned eggs; summoned Shikigami are untouched. */
    public static void clearEggs(ServerPlayerEntity p) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            if (isEgg(inv.getStack(i))) inv.setStack(i, ItemStack.EMPTY);
        }
        ScreenHandler h = p.currentScreenHandler;
        if (isEgg(h.getCursorStack())) h.setCursorStack(ItemStack.EMPTY);
        int inputs = h instanceof CraftingScreenHandler ? 9 : (h instanceof PlayerScreenHandler ? 4 : 0);
        for (int i = 1; i <= inputs; i++) {
            if (isEgg(h.getSlot(i).getStack())) h.getSlot(i).setStack(ItemStack.EMPTY);
        }
    }

    // ------------------------------------------------------------------ summoning

    private static void setupTrader(WanderingTraderEntity t) {
        TradeOfferList list = t.getOffers();
        list.clear();
        list.add(offer(30, PotionContentsComponent.createStack(Items.POTION, Potions.STRENGTH)));
        list.add(offer(40, PotionContentsComponent.createStack(Items.POTION, Potions.SWIFTNESS)));
        list.add(offer(64, PotionContentsComponent.createStack(Items.POTION, Potions.TURTLE_MASTER)));
        list.add(offer(20, PotionContentsComponent.createStack(Items.POTION, Potions.HEALING)));
        list.add(offer(1, new ItemStack(Items.EXPERIENCE_BOTTLE)));
        t.setDespawnDelay(Integer.MAX_VALUE);
    }

    private static TradeOffer offer(int emeralds, ItemStack result) {
        return new TradeOffer(new TradedItem(Items.EMERALD, emeralds), result, 100000, 0, 0f);
    }

    public static boolean summon(ServerWorld w, ServerPlayerEntity owner, Kind kind, Vec3d pos) {
        Entity raw = kind.type.create(w, SpawnReason.MOB_SUMMONED);
        if (!(raw instanceof MobEntity m)) return false;
        long exp = kind.lifeSec > 0 ? System.currentTimeMillis() + kind.lifeSec * 1000L : 0L;

        m.setPosition(pos.x, pos.y, pos.z);
        m.setYaw(owner.getYaw());
        m.setCustomName(Text.literal(kind.display));
        m.setCustomNameVisible(true);
        m.setPersistent();
        m.addCommandTag(TAG);
        m.addCommandTag("shiki_owner:" + owner.getUuid());
        m.addCommandTag("shiki_kind:" + kind.id);
        m.addCommandTag("shiki_exp:" + exp);

        switch (kind) {
            case DIVINE_DOGS -> {
                m.addStatusEffect(new StatusEffectInstance(StatusEffects.STRENGTH, StatusEffectInstance.INFINITE, 1, false, false, false));
                m.addStatusEffect(new StatusEffectInstance(StatusEffects.SPEED, StatusEffectInstance.INFINITE, 1, false, false, false));
            }
            case NUE, BREEZEFULL_FUNERAL -> m.setNoGravity(true);
            case BILLYBERT -> ((SlimeEntity) m).setSize(1, true);
            case ROUND_TRADER -> setupTrader((WanderingTraderEntity) m);
            default -> { }
        }
        if (kind == Kind.NUE || kind == Kind.MAX_CAMEL) {
            // Stops them burning in daylight.
            m.addStatusEffect(new StatusEffectInstance(StatusEffects.FIRE_RESISTANCE, StatusEffectInstance.INFINITE, 0, false, false, false));
        }

        if (kind != Kind.MAHORAGA) {
            // All Shikigami except Mahoraga get 100 health. Movement and gravity are handled by the custom AI.
            EntityAttributeInstance hp = m.getAttributeInstance(EntityAttributes.MAX_HEALTH);
            if (hp != null) hp.setBaseValue(100.0);
            m.setHealth(100.0f);
            m.setNoGravity(true);
        }

        if (kind == Kind.MAHORAGA) {
            // Keeps vanilla AI on while the Warden climbs out of the ground.
            m.initialize(w, w.getLocalDifficulty(m.getBlockPos()), SpawnReason.TRIGGERED, null);
        } else {
            m.setAiDisabled(true); // all other Shikigami run the custom AI below
        }

        w.spawnEntity(m);
        Summon s = SUMMONS.get(m.getUuid());
        if (s == null) s = register(m, w, owner.getUuid(), kind, exp);

        if (kind == Kind.MAHORAGA) {
            giveOwner(s, StatusEffects.RESISTANCE, 600, 29); // Resistance 30 for 30 seconds only
        } else if (kind == Kind.BREEZEFULL_FUNERAL) {
            giveOwner(s, StatusEffects.JUMP_BOOST, 600, 19); // Jump Boost 20 for 30 seconds
        }

        // Summoning particles only: no damage, no knockback.
        w.spawnParticles(ParticleTypes.GUST_EMITTER_LARGE, pos.x, pos.y + 0.5, pos.z, 1, 0, 0, 0, 0);
        w.spawnParticles(ParticleTypes.GUST, pos.x, pos.y + 1.0, pos.z, 20, 0.5, 0.5, 0.5, 0.05);
        w.playSound(null, BlockPos.ofFloored(pos), SoundEvents.ENTITY_FIREWORK_ROCKET_BLAST,
                SoundCategory.PLAYERS, 1.0f, 0.8f);
        return true;
    }

    // ------------------------------------------------------------------ registry

    private static Summon register(MobEntity m, ServerWorld w, UUID owner, Kind kind, long exp) {
        Summon s = new Summon(m, w, owner, kind, exp);
        s.lastHealth = m.getHealth();
        s.aiTaken = m.isAiDisabled();
        SUMMONS.put(m.getUuid(), s);
        return s;
    }

    /** Entity load: also re-registers Shikigami after a restart or chunk reload (their tags persist). */
    public static void onLoad(Entity e, ServerWorld w) {
        if (!(e instanceof MobEntity m)) return;
        if (!m.getCommandTags().contains(TAG)) return;
        UUID owner = null;
        Kind kind = null;
        long exp = 0L;
        try {
            for (String t : m.getCommandTags()) {
                if (t.startsWith("shiki_owner:")) owner = UUID.fromString(t.substring(12));
                else if (t.startsWith("shiki_kind:")) {
                    String id = t.substring(11);
                    for (Kind k : Kind.values()) if (k.id.equals(id)) kind = k;
                } else if (t.startsWith("shiki_exp:")) exp = Long.parseLong(t.substring(10));
            }
        } catch (Exception ex) {
            return;
        }
        if (owner == null || kind == null) return;
        if (!SUMMONS.containsKey(m.getUuid())) register(m, w, owner, kind, exp);
    }

    public static void onUnload(Entity e) {
        Summon s = SUMMONS.remove(e.getUuid());
        if (s != null) checkExtinct(s.owner, s.kind);
    }

    /** Shikigami never drop items or XP: they are removed instead of dying. */
    public static boolean interceptDeath(LivingEntity e) {
        Summon s = SUMMONS.remove(e.getUuid());
        if (s == null) return false;
        s.world.spawnParticles(ParticleTypes.POOF, e.getX(), e.getY() + 0.5, e.getZ(), 15, 0.3, 0.3, 0.3, 0.02);
        cushion(s);
        e.discard();
        checkExtinct(s.owner, s.kind);
        return true;
    }

    private static void despawn(Summon s) {
        SUMMONS.remove(s.mob.getUuid());
        s.world.spawnParticles(ParticleTypes.POOF, s.mob.getX(), s.mob.getY() + 0.5, s.mob.getZ(), 15, 0.3, 0.3, 0.3, 0.02);
        cushion(s);
        s.mob.discard();
        checkExtinct(s.owner, s.kind);
    }

    // ------------------------------------------------------------------ effect ledger

    private static ServerPlayerEntity owner(Summon s) {
        PlayerEntity p = s.world.getPlayerByUuid(s.owner);
        return p instanceof ServerPlayerEntity sp && sp.isAlive() ? sp : null;
    }

    private static Ledger ledger(UUID owner, Kind kind) {
        return LEDGERS.computeIfAbsent(owner, k -> new HashMap<>()).computeIfAbsent(kind, k -> new Ledger());
    }

    private static void giveOwner(Summon s, RegistryEntry<StatusEffect> eff, int dur, int amp) {
        ServerPlayerEntity o = owner(s);
        if (o == null) return;
        o.addStatusEffect(new StatusEffectInstance(eff, dur, amp, true, false, true));
        ledger(s.owner, s.kind).ownerEffects.add(eff);
    }

    private static void giveVictim(Summon s, LivingEntity v, RegistryEntry<StatusEffect> eff, int dur, int amp) {
        v.addStatusEffect(new StatusEffectInstance(eff, dur, amp, true, false, true));
        Ledger l = ledger(s.owner, s.kind);
        l.victims.add(v.getUuid());
        l.victimEffects.add(eff);
    }

    /** When the last Shikigami of a type owned by a player is gone, its buffs and debuffs vanish at once. */
    private static void checkExtinct(UUID owner, Kind kind) {
        for (Summon s : SUMMONS.values()) {
            if (s.owner.equals(owner) && s.kind == kind) return;
        }
        Map<Kind, Ledger> per = LEDGERS.get(owner);
        if (per == null) return;
        Ledger l = per.remove(kind);
        if (l == null || server == null) return;

        ServerPlayerEntity o = server.getPlayerManager().getPlayer(owner);
        if (o != null) {
            for (RegistryEntry<StatusEffect> eff : l.ownerEffects) o.removeStatusEffect(eff);
        }
        for (UUID v : l.victims) {
            for (ServerWorld w : server.getWorlds()) {
                Entity en = w.getEntity(v);
                if (en instanceof LivingEntity le) {
                    for (RegistryEntry<StatusEffect> eff : l.victimEffects) le.removeStatusEffect(eff);
                    break;
                }
            }
        }
    }

    // ------------------------------------------------------------------ targeting

    private static boolean isAny(Summon s, LivingEntity e) {
        return e != s.mob && e.isAlive() && !(e instanceof ArmorStandEntity) && !e.isSpectator() && !e.isInvulnerable();
    }

    /** Enemies: other players, hostile mobs, and other players' Shikigami. Never the owner or their own Shikigami. */
    private static boolean isEnemy(Summon s, LivingEntity e) {
        if (!isAny(s, e)) return false;
        Summon other = SUMMONS.get(e.getUuid());
        if (other != null) return !other.owner.equals(s.owner);
        if (e instanceof PlayerEntity p) return !p.getUuid().equals(s.owner);
        return e instanceof Monster;
    }

    private static Box box(Vec3d c, double r) {
        return new Box(c.x - r, c.y - r, c.z - r, c.x + r, c.y + r, c.z + r);
    }

    private static List<LivingEntity> enemiesNear(Summon s, Vec3d c, double r) {
        return s.world.getEntitiesByClass(LivingEntity.class, box(c, r),
                e -> isEnemy(s, e) && e.squaredDistanceTo(c) <= r * r);
    }

    private static LivingEntity nearest(Summon s, double r, boolean all) {
        Vec3d c = s.mob.getEntityPos();
        List<LivingEntity> list = s.world.getEntitiesByClass(LivingEntity.class, box(c, r),
                e -> all ? isAny(s, e) : isEnemy(s, e));
        LivingEntity best = null;
        double bd = Double.MAX_VALUE;
        for (LivingEntity e : list) {
            double d = e.squaredDistanceTo(c);
            if (d < bd) {
                bd = d;
                best = e;
            }
        }
        return best;
    }

    private static boolean valid(LivingEntity t) {
        return t != null && t.isAlive() && !t.isRemoved();
    }

    // ------------------------------------------------------------------ movement and attacks

    private static void face(MobEntity m, double dx, double dz) {
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        m.setYaw(yaw);
        m.setBodyYaw(yaw);
        m.setHeadYaw(yaw);
    }

    private static boolean flier(Kind k) {
        return k == Kind.NUE || k == Kind.BREEZEFULL_FUNERAL;
    }

    /** Sets this tick's walking intent. It is applied together with gravity at the end of the AI. */
    private static void walk(Summon s, Vec3d goal, double speed) {
        MobEntity m = s.mob;
        Vec3d p = m.getEntityPos();
        double dx = goal.x - p.x, dz = goal.z - p.z;
        double d = Math.sqrt(dx * dx + dz * dz);
        if (d < 0.1) return;
        s.hx = dx / d * speed;
        s.hz = dz / d * speed;
        face(m, dx, dz);
    }

    /** Moves a walker with collisions, our own gravity, and 1-block hops. Uses move(), not velocity. */
    private static void walkStep(Summon s) {
        MobEntity m = s.mob;
        if (m.isOnGround()) {
            s.vy = (m.horizontalCollision && (s.hx != 0 || s.hz != 0)) ? 0.42 : -0.05;
        } else {
            s.vy = Math.max(s.vy - 0.08, -1.5);
        }
        m.move(MovementType.SELF, new Vec3d(s.hx, s.vy, s.hz));
    }

    private static void fly(MobEntity m, Vec3d goal, double speed) {
        Vec3d p = m.getEntityPos().add(0, m.getHeight() / 2.0, 0);
        Vec3d d = goal.subtract(p);
        double len = d.length();
        if (len < 0.1) return;
        m.move(MovementType.SELF, d.multiply(Math.min(speed, len) / len));
        face(m, d.x, d.z);
    }

    private static boolean close(MobEntity m, LivingEntity t, double d) {
        return m.getEntityPos().distanceTo(t.getEntityPos()) <= d;
    }

    private static boolean ready(Summon s, long gt, int cooldown) {
        if (gt < s.nextAct) return false;
        s.nextAct = gt + cooldown;
        return true;
    }

    private static boolean hit(Summon s, LivingEntity t, float dmg) {
        s.mob.swingHand(Hand.MAIN_HAND);
        return t.damage(s.world, s.world.getDamageSources().mobAttack(s.mob), dmg);
    }

    private static void goTo(Summon s, Vec3d goal, double speed) {
        if (flier(s.kind)) fly(s.mob, goal.add(0, 2, 0), speed);
        else walk(s, goal, speed);
    }

    /** Idle movement: pick a random spot near the base position and walk or fly there. Never stands still. */
    private static void wander(Summon s, Vec3d base, double speed) {
        MobEntity m = s.mob;
        if (s.wanderGoal == null || s.now >= s.wanderUntil || m.getEntityPos().distanceTo(s.wanderGoal) < 1.0) {
            double a = s.world.random.nextDouble() * Math.PI * 2.0;
            double r = 1.5 + s.world.random.nextDouble() * 3.5;
            s.wanderGoal = base.add(Math.cos(a) * r, 0, Math.sin(a) * r);
            s.wanderUntil = s.now + 40 + s.world.random.nextInt(60);
        }
        goTo(s, s.wanderGoal, speed * 0.6);
    }

    /** Stay with the owner: run to them when far away, wander around them when close. */
    private static void follow(Summon s, double speed) {
        ServerPlayerEntity o = owner(s);
        MobEntity m = s.mob;
        if (o == null) {
            wander(s, m.getEntityPos(), speed);
            return;
        }
        double d = m.getEntityPos().distanceTo(o.getEntityPos());
        if (d > 40) {
            m.requestTeleport(o.getX(), o.getY(), o.getZ());
            s.wanderGoal = null;
        } else if (d > 7) {
            s.wanderGoal = null;
            goTo(s, o.getEntityPos(), speed);
        } else {
            wander(s, o.getEntityPos(), speed);
        }
    }

    /** Free roaming that is not tied to the owner (used by Mahoraga). */
    private static void roam(Summon s, double speed) {
        wander(s, s.mob.getEntityPos(), speed);
    }

    /** Lightning at the ground under an x/z position. Visual bolt, damage only to enemies. */
    private static void strike(Summon s, double x, double z) {
        BlockPos top = s.world.getTopPosition(Heightmap.Type.MOTION_BLOCKING, BlockPos.ofFloored(x, s.mob.getY(), z));
        strikeAt(s, new Vec3d(x, top.getY(), z), 6f);
    }

    private static void strikeAt(Summon s, Vec3d at, float dmg) {
        LightningEntity bolt = EntityType.LIGHTNING_BOLT.create(s.world, SpawnReason.EVENT);
        if (bolt != null) {
            bolt.setPosition(at.x, at.y, at.z);
            bolt.setCosmetic(true); // visual only: it never hurts the owner or allies
            s.world.spawnEntity(bolt);
        }
        for (LivingEntity e : enemiesNear(s, at, 3.5)) hit(s, e, dmg);
    }

    /** If someone is riding a Shikigami when it goes away, they float down gently. */
    private static void cushion(Summon s) {
        Entity pass = s.mob.getFirstPassenger();
        if (pass instanceof LivingEntity le) {
            le.addStatusEffect(new StatusEffectInstance(StatusEffects.SLOW_FALLING, 200, 0, true, false, true));
        }
    }

    // ------------------------------------------------------------------ riding Nue

    /** Right-click your own Nue (not sneaking) to ride it. */
    public static boolean tryRide(ServerPlayerEntity p, Entity e) {
        Summon s = SUMMONS.get(e.getUuid());
        if (s == null || s.kind != Kind.NUE || !s.owner.equals(p.getUuid())) return false;
        if (p.isSneaking() || e.hasPassengers()) return false;
        if (p.startRiding(e)) {
            p.sendMessage(Text.literal("Riding Nue: look to steer, W/S to fly, Space to rise, left-click for lightning.")
                    .formatted(Formatting.YELLOW), true);
            return true;
        }
        return false;
    }

    private static void ride(Summon s, ServerPlayerEntity r, long gt) {
        MobEntity m = s.mob;
        var in = r.getPlayerInput();
        Vec3d look = r.getRotationVector();

        Vec3d mv = Vec3d.ZERO;
        if (in.forward()) mv = mv.add(look.multiply(0.7));
        if (in.backward()) mv = mv.add(look.multiply(-0.3));
        if (in.jump()) mv = mv.add(0, 0.4, 0);
        if (mv.lengthSquared() > 0) m.move(MovementType.SELF, mv);

        m.setYaw(r.getYaw());
        m.setBodyYaw(r.getYaw());
        m.setHeadYaw(r.getYaw());
        m.setPitch(r.getPitch());

        // Left-click (arm swing) calls lightning where the rider is looking.
        boolean swingNow = r.handSwinging && r.handSwingTicks <= 1;
        if (swingNow && !s.swungBefore && ready(s, gt, 10)) {
            HitResult hr = r.raycast(80.0, 0.0f, false);
            Vec3d at = hr.getPos();
            if (hr.getType() == HitResult.Type.MISS) strike(s, at.x, at.z);
            else strikeAt(s, at, 8f);
        }
        s.swungBefore = swingNow;
    }

    // ------------------------------------------------------------------ tick

    public static void tick(MinecraftServer srv) {
        server = srv;
        long now = System.currentTimeMillis();
        long gt = srv.getTicks();

        for (Summon s : new ArrayList<>(SUMMONS.values())) {
            MobEntity m = s.mob;
            if (m.isRemoved() || !m.isAlive()) {
                SUMMONS.remove(m.getUuid());
                checkExtinct(s.owner, s.kind);
                continue;
            }
            if (s.kind.lifeSec > 0 && s.expMs > 0 && now >= s.expMs) {
                despawn(s);
                continue;
            }
            if (s.kind == Kind.DIVINE_DOGS) {
                // Cannot be healed by any source.
                float h = m.getHealth();
                if (h > s.lastHealth + 0.001f) m.setHealth(s.lastHealth);
                else s.lastHealth = h;
            }
            s.now = gt;
            if (gt % 20 == 0) periodic(s);
            ai(s, gt);
        }

        // Rule checker: eggs may never sit in a dispenser or dropper.
        for (ServerPlayerEntity p : srv.getPlayerManager().getPlayerList()) {
            if (p.isAlive()) guardDispenser(p);
        }
    }

    private static void guardDispenser(ServerPlayerEntity p) {
        ScreenHandler h = p.currentScreenHandler;
        if (!(h instanceof Generic3x3ContainerScreenHandler)) return;
        for (int i = 0; i < 9; i++) {
            ItemStack st = h.getSlot(i).getStack();
            if (!holdsEgg(st)) continue;
            h.getSlot(i).setStack(ItemStack.EMPTY);
            ItemStack back = st.copy();
            p.getInventory().insertStack(back);
            if (!back.isEmpty()) p.dropItem(back, false);
            p.sendMessage(Text.literal("Shikigami eggs can't go into dispensers or droppers.")
                    .formatted(Formatting.RED), true);
        }
        h.sendContentUpdates();
    }

    /** Once-a-second owner buffs and enemy debuffs. */
    private static void periodic(Summon s) {
        Vec3d pos = s.mob.getEntityPos();
        switch (s.kind) {
            case GREAT_GUARDIAN -> {
                giveOwner(s, StatusEffects.DOLPHINS_GRACE, 60, 0);
                for (LivingEntity e : enemiesNear(s, pos, 24)) giveVictim(s, e, StatusEffects.MINING_FATIGUE, 60, 2);
            }
            case MAX_CAMEL -> giveOwner(s, StatusEffects.RESISTANCE, 60, 4); // Resistance 5
            case RABBIT_ESCAPE -> {
                giveOwner(s, StatusEffects.INVISIBILITY, 60, 0);
                for (LivingEntity e : enemiesNear(s, pos, 4)) {
                    giveVictim(s, e, StatusEffects.SLOWNESS, 780, 4);   // Slowness 5, 39 seconds
                    giveVictim(s, e, StatusEffects.BLINDNESS, 780, 0);
                }
            }
            default -> { }
        }
    }

    // ------------------------------------------------------------------ custom AI

    private static void ai(Summon s, long gt) {
        MobEntity m = s.mob;

        // Mahoraga: let vanilla AI finish the ground-emerging animation, then take over.
        if (s.kind == Kind.MAHORAGA && !s.aiTaken) {
            if (m.getPose() != EntityPose.EMERGING && m.age > 20) {
                m.setAiDisabled(true);
                m.setNoGravity(true);
                s.aiTaken = true;
            }
            return;
        }

        s.hx = 0;
        s.hz = 0;
        think(s, gt);
        if (!flier(s.kind)) walkStep(s); // walking + gravity for everything that is not flying
    }

    private static void think(Summon s, long gt) {
        MobEntity m = s.mob;

        // A ridden Nue is steered by its owner.
        if (s.kind == Kind.NUE) {
            Entity pass = m.getFirstPassenger();
            if (pass instanceof ServerPlayerEntity r && r.getUuid().equals(s.owner)) {
                ride(s, r, gt);
                return;
            }
        }

        boolean hunts = s.kind != Kind.GREAT_GUARDIAN && s.kind != Kind.ROUND_TRADER && s.kind != Kind.BILLYBERT;
        if (hunts && (!valid(s.target) || gt % 10 == (m.getId() % 10))) {
            s.target = s.kind == Kind.MAHORAGA ? nearest(s, 48, true) : nearest(s, 24, false);
        }
        LivingEntity t = s.target;

        switch (s.kind) {
            case DIVINE_DOGS -> {
                if (t != null) {
                    walk(s, t.getEntityPos(), 0.3);
                    if (close(m, t, 2.2) && ready(s, gt, 12)) hit(s, t, 10f); // never targets the owner
                } else follow(s, 0.26);
            }
            case GREAT_GUARDIAN -> follow(s, 0.1);
            case TOAD -> {
                if (s.tongueLeft > 0) {
                    tongue(s);
                } else if (t != null) {
                    double d = m.getEntityPos().distanceTo(t.getEntityPos());
                    if (d > 6) walk(s, t.getEntityPos(), 0.2);
                    if (d <= 9 && ready(s, gt, 50)) startTongue(s, t);
                } else follow(s, 0.18);
            }
            case NUE -> nue(s, t, gt);
            case MAX_CAMEL -> {
                if (t != null) {
                    walk(s, t.getEntityPos(), 0.25);
                    if (close(m, t, 3.2) && ready(s, gt, 20)) {
                        hit(s, t, 8f);
                        giveVictim(s, t, StatusEffects.LEVITATION, 600, 0);
                        giveVictim(s, t, StatusEffects.SLOW_FALLING, 600, 0);
                    }
                } else follow(s, 0.22);
            }
            case RABBIT_ESCAPE -> {
                if (t != null) {
                    walk(s, t.getEntityPos(), 0.32);
                    if (close(m, t, 1.6) && ready(s, gt, 20)) hit(s, t, 1f);
                } else follow(s, 0.3);
            }
            case BREEZEFULL_FUNERAL -> {
                if (t != null) {
                    fly(m, t.getEntityPos().add(0, 1, 0), 0.5);
                    if (close(m, t, 2.5) && ready(s, gt, 25)) hit(s, t, 4f);
                } else follow(s, 0.3);
            }
            case ROUND_TRADER -> follow(s, 0.1);
            case BILLYBERT -> follow(s, 0.12); // moves around, but has no powers at all
            case MAHORAGA -> {
                if (t != null) {
                    walk(s, t.getEntityPos(), 0.36); // Speed 2
                    if (close(m, t, 3.8) && ready(s, gt, 25)) {
                        s.world.sendEntityStatus(m, (byte) 4);
                        hit(s, t, 30f);
                    }
                } else roam(s, 0.25);
            }
        }
    }

    /** The frog really shoots its tongue out, sticks to the enemy and drags it closer. */
    private static void startTongue(Summon s, LivingEntity t) {
        s.tongueLeft = 14;
        s.tongueTarget = t;
        if (s.mob instanceof FrogEntity f) {
            f.setPose(EntityPose.USING_TONGUE);
        }
        hit(s, t, 2f);
        giveVictim(s, t, StatusEffects.SLOWNESS, 400, 1); // Slowness for 20 seconds
    }

    private static void tongue(Summon s) {
        MobEntity m = s.mob;
        LivingEntity t = s.tongueTarget;
        s.tongueLeft--;
        if (!valid(t)) s.tongueLeft = 0;

        if (s.tongueLeft > 0) {
            if (m instanceof FrogEntity f) f.setPose(EntityPose.USING_TONGUE);
            Vec3d to = m.getEntityPos().subtract(t.getEntityPos());
            face(m, -to.x, -to.z);
            if (to.length() > 1.8) {
                Vec3d pull = to.normalize().multiply(0.14);
                t.addVelocity(pull.x, pull.y, pull.z);
            }
        } else {
            if (m instanceof FrogEntity f) {
                f.setPose(EntityPose.STANDING);
            }
            s.tongueTarget = null;
            s.tongueLeft = 0;
        }
    }

    /** Free-flying Nue (when nobody is riding it): circles its owner, then dive-bombs enemies. */
    private static void nue(Summon s, LivingEntity t, long gt) {
        MobEntity m = s.mob;
        if (t == null) {
            ServerPlayerEntity o = owner(s);
            if (o != null) {
                double a = gt * 0.05;
                fly(m, o.getEntityPos().add(Math.cos(a) * 6, 6, Math.sin(a) * 6), 0.5);
            }
            s.phase = 0;
            return;
        }
        Vec3d tp = t.getEntityPos();
        if (s.phase == 0) {
            fly(m, tp.add(0, 9, 0), 0.6);
            if (m.getY() >= tp.y + 7) s.phase = 1;
        } else {
            fly(m, tp.add(0, t.getHeight() / 2.0, 0), 1.1);
            if (gt % 8 == 0) strike(s, m.getX(), m.getZ());
            if (close(m, t, 2.0)) {
                hit(s, t, 7f);
                strike(s, t.getX(), t.getZ());
                s.phase = 0;
            }
        }
    }
}
