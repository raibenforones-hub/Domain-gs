package com.palautog.domainexpansion;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.BundleContentsComponent;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.WorldProperties;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class DomainExpansion implements ModInitializer {
    public static final String MOD_ID = "domainexpansion";
    public static final long COOLDOWN_MS = 30L * 60L * 1000L; // 30 minutes
    private static final String KEPT_KEY = "kept_slot";

    /** Core item entities in the world, so they can be rescued from the void. */
    private static final Map<ItemEntity, ServerWorld> CORE_ITEMS = new IdentityHashMap<>();
    /** Cores that did not fit in the ender chest at death (rare). */
    private static final Map<UUID, List<ItemStack>> OVERFLOW = new HashMap<>();

    @Override
    public void onInitialize() {
        Shikigami.init();

        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (DomainManager.isJudged(player)) return ActionResult.FAIL;
            // Shikigami eggs never run vanilla spawning (e.g. when aimed at water).
            if (Shikigami.isEgg(player.getStackInHand(hand))) return ActionResult.FAIL;
            ItemStack inHand = player.getStackInHand(hand);

            // Malevolent Shrine blades.
            if (ShrineBlades.isBlade(inHand)) {
                if (ShrineBlades.isWorldCuttingSlash(inHand)) {
                    ShrineBlades.startWorldCuttingCharge(player, hand);
                    return ActionResult.CONSUME;
                }
                if (world instanceof ServerWorld sw && player instanceof ServerPlayerEntity sp) {
                    ShrineBlades.useBlade(sw, sp, inHand);
                }
                return ActionResult.SUCCESS;
            }

            // Infinite Void techniques (Lapsed Blue, Reversal Red, Hollow Purple).
            if (InfinityTechniques.isTechnique(inHand)) {
                if (world instanceof ServerWorld sw && player instanceof ServerPlayerEntity sp) {
                    InfinityTechniques.useTechnique(sw, sp, inHand);
                }
                return ActionResult.SUCCESS;
            }

            return tryActivate(player, world, hand);
        });

        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (DomainManager.isJudged(player)) return ActionResult.FAIL;
            if (player instanceof ServerPlayerEntity sp && DomainManager.handleSignClick(sp, hit.getBlockPos())) {
                return ActionResult.SUCCESS;
            }

            ItemStack held = player.getStackInHand(hand);

            // Shikigami eggs: summon instead of vanilla spawning. Never on spawners or dispensers.
            if (Shikigami.isEgg(held)) {
                BlockState state = world.getBlockState(hit.getBlockPos());
                boolean opensMenu = state.createScreenHandlerFactory(world, hit.getBlockPos()) != null;
                if (opensMenu && !player.isSneaking()) return ActionResult.PASS;
                Block b = state.getBlock();
                if (b == Blocks.SPAWNER || b == Blocks.TRIAL_SPAWNER
                        || b == Blocks.DISPENSER || b == Blocks.DROPPER) {
                    return ActionResult.FAIL;
                }
                if (world instanceof ServerWorld sw && player instanceof ServerPlayerEntity sp) {
                    Vec3d at = Vec3d.ofBottomCenter(hit.getBlockPos().offset(hit.getSide()));
                    Shikigami.useEgg(sw, sp, held, at);
                }
                return ActionResult.SUCCESS;
            }

            // Malevolent Shrine blades: use on a block too (menus like chests still open).
            if (ShrineBlades.isBlade(held)) {
                BlockState bs = world.getBlockState(hit.getBlockPos());
                boolean menu = bs.createScreenHandlerFactory(world, hit.getBlockPos()) != null;
                if (menu && !player.isSneaking()) return ActionResult.PASS;
                if (ShrineBlades.isWorldCuttingSlash(held)) {
                    ShrineBlades.startWorldCuttingCharge(player, hand);
                    return ActionResult.CONSUME;
                }
                if (world instanceof ServerWorld sw && player instanceof ServerPlayerEntity sp) {
                    ShrineBlades.useBlade(sw, sp, held);
                }
                return ActionResult.SUCCESS;
            }

            // Infinite Void techniques: use on a block too (menus like chests still open, never dye sheep/signs).
            if (InfinityTechniques.isTechnique(held)) {
                BlockState bs = world.getBlockState(hit.getBlockPos());
                boolean menu = bs.createScreenHandlerFactory(world, hit.getBlockPos()) != null;
                if (menu && !player.isSneaking()) return ActionResult.PASS;
                if (world instanceof ServerWorld sw && player instanceof ServerPlayerEntity sp) {
                    InfinityTechniques.useTechnique(sw, sp, held);
                }
                return ActionResult.SUCCESS;
            }

            // Domain Cores can never be placed as a block.
            if (DomainType.fromStack(held) != null && !player.isSneaking()) {
                // Still let the player open chests, crafting tables and other menus.
                boolean opensMenu = world.getBlockState(hit.getBlockPos())
                        .createScreenHandlerFactory(world, hit.getBlockPos()) != null;
                return opensMenu ? ActionResult.PASS : ActionResult.FAIL;
            }

            return tryActivate(player, world, hand);
        });

        // Defendants in Deadly Sentencing cannot interact with anything.
        AttackBlockCallback.EVENT.register((player, world, hand, pos, direction) ->
                DomainManager.isJudged(player) ? ActionResult.FAIL : ActionResult.PASS);
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) ->
                DomainManager.isJudged(player) ? ActionResult.FAIL : ActionResult.PASS);
        UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (DomainManager.isJudged(player)) return ActionResult.FAIL;
            // Prevent dyeing sheep/collars with Infinity technique dyes.
            if (InfinityTechniques.isTechnique(player.getStackInHand(hand))) {
                if (world instanceof ServerWorld sw && player instanceof ServerPlayerEntity sp) {
                    InfinityTechniques.useTechnique(sw, sp, player.getStackInHand(hand));
                }
                return ActionResult.SUCCESS;
            }
            // Right-click your own Nue to ride it.
            if (world instanceof ServerWorld && player instanceof ServerPlayerEntity sp
                    && Shikigami.tryRide(sp, entity)) {
                return ActionResult.SUCCESS;
            }
            return ActionResult.PASS;
        });

        // Defendants neither deal nor take damage.
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) ->
                !(DomainManager.isJudged(entity)
                        || (source.getAttacker() != null && DomainManager.isJudged(source.getAttacker()))));

        // Shatter World Cutting Slash if the player gets hit while charging it.
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, baseDamageTaken, damageTaken, blocked) -> {
            if (entity instanceof ServerPlayerEntity sp) {
                ShrineBlades.onPlayerDamaged(sp, damageTaken);
            }
        });

        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            // Shikigami never drop items or XP.
            if (Shikigami.interceptDeath(entity)) return false;
            if (entity instanceof ServerPlayerEntity p) {
                Shikigami.clearEggs(p);                 // unspawned eggs are deleted
                ShrineBlades.clearBlades(p);            // unused blades are deleted
                InfinityTechniques.clearTechniques(p);  // unused Infinity techniques are deleted
                keepCores(p);                           // Domain Cores are kept (cooldown unchanged)
            }
            return true;
        });

        // Wither from the verdict lasts until death.
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> DomainManager.uncurse(entity));
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayerEntity p = handler.getPlayer();
            if (p.getCommandTags().contains(DomainManager.CURSE_TAG)) DomainManager.curse(p);
        });

        // Dropped Domain Cores: fireproof, never despawn, rescued from the void. Also tracks Shikigami.
        ServerEntityEvents.ENTITY_LOAD.register((entity, world) -> {
            Shikigami.onLoad(entity, world);
            if (entity instanceof ItemEntity ie && DomainType.fromStack(ie.getStack()) != null) {
                ie.setInvulnerable(true);
                ie.setNeverDespawn();
                CORE_ITEMS.put(ie, world);
            }
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, world) -> {
            Shikigami.onUnload(entity);
            if (entity instanceof ItemEntity ie) CORE_ITEMS.remove(ie);
        });

        // Nobody inside an active domain can break blocks. Players outside still can.
        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, be) ->
                !(DomainManager.isJudged(player)
                        || (world instanceof ServerWorld sw && DomainManager.isInsideDomain(sw, player.getEntityPos()))));

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            DomainManager.tick(server);
            Shikigami.tick(server);
            ShrineBlades.tick(server);
            InfinityTechniques.tick(server);
            guardMace(server);
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                if (!p.isAlive()) continue;
                restoreCores(p);
                guardEnderChest(p);
            }
            rescueFromVoid(server);
        });
        // Restore terrain so a shutdown never leaves domain blocks behind.
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> DomainManager.endAll());
    }

    private static ActionResult tryActivate(PlayerEntity player, World world, Hand hand) {
        ItemStack stack = player.getStackInHand(hand);
        if (!stack.isOf(Items.HEAVY_CORE) || !player.isSneaking()) return ActionResult.PASS;

        DomainType type = DomainType.fromStack(stack);
        if (type == null) return ActionResult.PASS; // plain Heavy Core: vanilla placement

        // Client side (singleplayer): suppress block-placement prediction.
        if (!(world instanceof ServerWorld sw) || !(player instanceof ServerPlayerEntity sp)) {
            return ActionResult.SUCCESS;
        }

        // Cooldown is stored inside the item: it survives relogs, drops, chests and death.
        // It applies to EVERYONE, including creative mode.
        NbtComponent data = stack.get(DataComponentTypes.CUSTOM_DATA);
        NbtCompound nbt = data.copyNbt();
        long now = System.currentTimeMillis();
        long until = nbt.getLong("cd_until", 0L);

        if (until > now) {
            long sec = (until - now + 999) / 1000;
            sp.sendMessage(Text.literal("Domain Core recharging: "
                    + String.format("%d:%02d", sec / 60, sec % 60)).formatted(Formatting.RED), true);
            return ActionResult.FAIL;
        }

        DomainManager.activate(sw, sp, type);
        if (type == DomainType.MALEVOLENT_SHRINE) ShrineBlades.onPop(sp, sw);
        if (type == DomainType.INFINITE_VOID) InfinityTechniques.onVoidPop(sp, sw);

        // Chimera Shadow Garden also hands out the next Shikigami egg and sets its own cooldown
        // (30 minutes, then 40 minutes from the 11th pop onward).
        long cooldown = COOLDOWN_MS;
        if (type == DomainType.CHIMERA_SHADOW_GARDEN) cooldown = Shikigami.onChimeraPop(sp, sw);

        nbt.putLong("cd_until", now + cooldown);
        stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
        return ActionResult.SUCCESS;
    }

    // ------------------------------------------------------------- keep on death

    /** Parks the player's cores (with their slot) so they do not drop when the player dies. */
    private static void keepCores(ServerPlayerEntity p) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack s = inv.getStack(i);
            if (DomainType.fromStack(s) == null) continue;
            store(p, i, s.copy());
            inv.setStack(i, ItemStack.EMPTY);
        }

        ScreenHandler h = p.currentScreenHandler;
        ItemStack cursor = h.getCursorStack();
        if (DomainType.fromStack(cursor) != null) {
            store(p, -1, cursor.copy());
            h.setCursorStack(ItemStack.EMPTY);
        }

        int inputs = h instanceof CraftingScreenHandler ? 9 : (h instanceof PlayerScreenHandler ? 4 : 0);
        for (int i = 1; i <= inputs; i++) {
            ItemStack s = h.getSlot(i).getStack();
            if (DomainType.fromStack(s) == null) continue;
            store(p, -1, s.copy());
            h.getSlot(i).setStack(ItemStack.EMPTY);
        }
    }

    private static void store(ServerPlayerEntity p, int slot, ItemStack stack) {
        NbtCompound n = stack.get(DataComponentTypes.CUSTOM_DATA).copyNbt();
        n.putInt(KEPT_KEY, slot);
        stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(n));
        ItemStack rest = p.getEnderChestInventory().addStack(stack);
        if (!rest.isEmpty()) OVERFLOW.computeIfAbsent(p.getUuid(), k -> new ArrayList<>()).add(rest);
    }

    /** Gives parked cores back to the same slots once the player is alive again. */
    private static void restoreCores(ServerPlayerEntity p) {
        Inventory ec = p.getEnderChestInventory();
        for (int i = 0; i < ec.size(); i++) {
            ItemStack s = ec.getStack(i);
            if (DomainType.fromStack(s) == null) continue;
            if (!s.get(DataComponentTypes.CUSTOM_DATA).copyNbt().contains(KEPT_KEY)) continue;
            ec.setStack(i, ItemStack.EMPTY);
            giveBack(p, s.copy());
        }
        List<ItemStack> extra = OVERFLOW.remove(p.getUuid());
        if (extra != null) {
            for (ItemStack s : extra) giveBack(p, s);
        }
    }

    private static void giveBack(ServerPlayerEntity p, ItemStack stack) {
        NbtCompound n = stack.get(DataComponentTypes.CUSTOM_DATA).copyNbt();
        int slot = n.getInt(KEPT_KEY, -1);
        n.remove(KEPT_KEY);
        stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(n));

        PlayerInventory inv = p.getInventory();
        if (slot >= 0 && slot < inv.size() && inv.getStack(slot).isEmpty()) {
            inv.setStack(slot, stack);
            return;
        }
        inv.insertStack(stack);
        if (!stack.isEmpty()) p.dropItem(stack, false);
    }

    // ------------------------------------------------------------ ender chest guard

    /** True if the stack is a Domain Core, or holds one inside a shulker box or bundle (any depth). */
    private static boolean holdsCore(ItemStack s) {
        if (s == null || s.isEmpty()) return false;
        if (DomainType.fromStack(s) != null) return true;

        ContainerComponent box = s.get(DataComponentTypes.CONTAINER);
        if (box != null) {
            for (ItemStack in : box.iterateNonEmpty()) {
                if (holdsCore(in)) return true;
            }
        }
        BundleContentsComponent bundle = s.get(DataComponentTypes.BUNDLE_CONTENTS);
        if (bundle != null) {
            for (ItemStack in : bundle.iterate()) {
                if (holdsCore(in)) return true;
            }
        }
        return false;
    }

    /**
     * Domain Cores, Shikigami eggs, Shrine blades, and Infinity techniques cannot be stored in an
     * Ender Chest, not even inside shulker boxes or bundles.
     */
    private static void guardEnderChest(ServerPlayerEntity p) {
        Inventory ec = p.getEnderChestInventory();
        for (int i = 0; i < ec.size(); i++) {
            ItemStack s = ec.getStack(i);
            if (Shikigami.isEgg(s) || ShrineBlades.isBlade(s) || InfinityTechniques.isTechnique(s)) {
                ec.setStack(i, ItemStack.EMPTY);
                p.sendMessage(Text.literal("Domain items can't be stored in an Ender Chest.")
                        .formatted(Formatting.RED), true);
                continue;
            }
            if (!holdsCore(s) && !Shikigami.holdsEgg(s) && !ShrineBlades.holdsBlade(s)
                    && !InfinityTechniques.holdsTechnique(s)) continue;
            ec.setStack(i, ItemStack.EMPTY);
            ItemStack back = s.copy();
            p.getInventory().insertStack(back);
            if (!back.isEmpty()) p.dropItem(back, false);
            p.sendMessage(Text.literal("Domain Cores and special items can't be stored in an Ender Chest.")
                    .formatted(Formatting.RED), true);
        }
    }

    // ------------------------------------------------------------------- void

    /** A core that falls into the void reappears at the world spawn. */
    private static void rescueFromVoid(MinecraftServer server) {
        if (CORE_ITEMS.isEmpty()) return;
        for (Map.Entry<ItemEntity, ServerWorld> en : new ArrayList<>(CORE_ITEMS.entrySet())) {
            ItemEntity ie = en.getKey();
            ServerWorld w = en.getValue();
            if (ie.isRemoved()) {
                CORE_ITEMS.remove(ie);
                continue;
            }
            if (ie.getY() >= w.getBottomY() - 4) continue;

            WorldProperties.SpawnPoint spawn = server.getOverworld().getLevelProperties().getSpawnPoint();
            ServerWorld target = server.getWorld(spawn.getDimension());
            if (target == null) target = server.getOverworld();
            BlockPos pos = spawn.getPos();

            ItemEntity moved = new ItemEntity(target, pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5,
                    ie.getStack().copy());
            moved.setVelocity(Vec3d.ZERO);
            CORE_ITEMS.remove(ie);
            ie.discard();
            target.spawnEntity(moved);
        }
    }

    // ------------------------------------------------------------------- mace

    /** Stops stamped Domain Cores from being turned into a Mace (2x2 and 3x3 crafting grids). */
    private static void guardMace(MinecraftServer server) {
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            ScreenHandler h = p.currentScreenHandler;
            int inputs;
            if (h instanceof CraftingScreenHandler) inputs = 9;
            else if (h instanceof PlayerScreenHandler) inputs = 4;
            else continue;

            if (!h.getSlot(0).getStack().isOf(Items.MACE)) continue;
            for (int i = 1; i <= inputs; i++) {
                if (DomainType.fromStack(h.getSlot(i).getStack()) != null) {
                    h.getSlot(0).setStack(ItemStack.EMPTY);
                    h.sendContentUpdates();
                    break;
                }
            }
        }
    }
}
