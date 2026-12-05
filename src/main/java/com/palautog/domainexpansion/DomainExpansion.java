package com.palautog.domainexpansion;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.player.PlayerEntity;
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
import net.minecraft.world.World;

public class DomainExpansion implements ModInitializer {
    public static final String MOD_ID = "domainexpansion";
    public static final long COOLDOWN_MS = 30L * 60L * 1000L; // 30 minutes

    @Override
    public void onInitialize() {
        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (DomainManager.isJudged(player)) return ActionResult.FAIL;
            return tryActivate(player, world, hand);
        });

        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (DomainManager.isJudged(player)) return ActionResult.FAIL;
            if (player instanceof ServerPlayerEntity sp && DomainManager.handleSignClick(sp, hit.getBlockPos())) {
                return ActionResult.SUCCESS;
            }

            // Domain Cores can never be placed as a block.
            ItemStack held = player.getStackInHand(hand);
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
        UseEntityCallback.EVENT.register((player, world, hand, entity, hit) ->
                DomainManager.isJudged(player) ? ActionResult.FAIL : ActionResult.PASS);

        // Defendants neither deal nor take damage.
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) ->
                !(DomainManager.isJudged(entity)
                        || (source.getAttacker() != null && DomainManager.isJudged(source.getAttacker()))));

        // Wither from the verdict lasts until death.
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> DomainManager.uncurse(entity));
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayerEntity p = handler.getPlayer();
            if (p.getCommandTags().contains(DomainManager.CURSE_TAG)) DomainManager.curse(p);
        });

        // Nobody inside an active domain can break blocks. Players outside still can.
        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, be) ->
                !(DomainManager.isJudged(player)
                        || (world instanceof ServerWorld sw && DomainManager.isInsideDomain(sw, player.getEntityPos()))));

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            DomainManager.tick(server);
            guardMace(server);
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

        // Cooldown is stored inside the item, so it survives relogs, drops and chests.
        NbtComponent data = stack.get(DataComponentTypes.CUSTOM_DATA);
        NbtCompound nbt = data.copyNbt();
        long now = System.currentTimeMillis();
        long until = nbt.getLong("cd_until", 0L);

        if (!player.isCreative() && until > now) {
            long sec = (until - now + 999) / 1000;
            sp.sendMessage(Text.literal("Domain Core recharging: "
                    + String.format("%d:%02d", sec / 60, sec % 60)).formatted(Formatting.RED), true);
            return ActionResult.FAIL;
        }

        DomainManager.activate(sw, sp, type);

        if (!player.isCreative()) {
            nbt.putLong("cd_until", now + COOLDOWN_MS);
            stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
        }
        return ActionResult.SUCCESS;
    }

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
