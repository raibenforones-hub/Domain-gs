package com.palautog.domainexpansion;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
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

    @Override
    public void onInitialize() {
        UseItemCallback.EVENT.register((player, world, hand) -> tryActivate(player, world, hand));
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> tryActivate(player, world, hand));

        // Nobody inside an active domain can break blocks. Players outside still can.
        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, be) ->
                !(world instanceof ServerWorld sw && DomainManager.isInsideDomain(sw, player.getEntityPos())));

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            DomainManager.tick();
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

        if (DomainManager.isDomainNear(sw, sp.getEntityPos())) {
            sp.sendMessage(Text.literal("Another domain is already active within "
                    + (int) DomainManager.MIN_SPACING + " blocks!").formatted(Formatting.RED), true);
            return ActionResult.FAIL;
        }

        if (!player.isCreative()) stack.decrement(1);
        DomainManager.activate(sw, sp, type);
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
