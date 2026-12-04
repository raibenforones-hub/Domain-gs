package com.palautog.domainexpansion;

import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.effect.StatusEffect;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.particle.ParticleEffect;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.entry.RegistryEntry;

public enum DomainType {
    INFINITE_VOID("infinite_void", "Infinite Void", ParticleTypes.PORTAL,
            fxs(fx(StatusEffects.SPEED, 1), fx(StatusEffects.STRENGTH, 4)),
            fxs(fx(StatusEffects.BLINDNESS, 0), fx(StatusEffects.SLOWNESS, 19), fx(StatusEffects.MINING_FATIGUE, 2)),
            0f, 0, false, true, Special.NONE,
            new Palette(Blocks.POLISHED_BLACKSTONE, Blocks.OBSIDIAN, Blocks.POLISHED_BLACKSTONE_BRICKS,
                    Blocks.AMETHYST_BLOCK, Blocks.CRYING_OBSIDIAN)),

    MALEVOLENT_SHRINE("malevolent_shrine", "Malevolent Shrine", ParticleTypes.CRIMSON_SPORE,
            fxs(fx(StatusEffects.STRENGTH, 4)),
            fxs(fx(StatusEffects.WITHER, 0)),
            7.0f, 20, false, false, Special.NONE,
            new Palette(Blocks.DEEPSLATE_TILES, Blocks.RED_NETHER_BRICKS, Blocks.STRIPPED_CRIMSON_STEM,
                    Blocks.CHISELED_NETHER_BRICKS, Blocks.NETHER_WART_BLOCK)),

    COFFIN_IRON_MOUNTAIN("coffin_iron_mountain", "Coffin of the Iron Mountain", ParticleTypes.FLAME,
            fxs(fx(StatusEffects.FIRE_RESISTANCE, 0), fx(StatusEffects.STRENGTH, 0)),
            fxs(),
            0f, 0, true, false, Special.FIREBALLS,
            new Palette(Blocks.MAGMA_BLOCK, Blocks.NETHERRACK, Blocks.POLISHED_BASALT,
                    Blocks.IRON_BLOCK, Blocks.CHISELED_DEEPSLATE)),

    CHIMERA_SHADOW_GARDEN("chimera_shadow_garden", "Chimera Shadow Garden", ParticleTypes.SCULK_SOUL,
            fxs(fx(StatusEffects.SPEED, 2), fx(StatusEffects.JUMP_BOOST, 1)),
            fxs(fx(StatusEffects.DARKNESS, 0), fx(StatusEffects.WITHER, 0)),
            0f, 0, false, true, Special.NONE,
            new Palette(Blocks.MOSS_BLOCK, Blocks.SCULK, Blocks.STRIPPED_DARK_OAK_LOG,
                    Blocks.SCULK, Blocks.DEEPSLATE_BRICKS)),

    CAPTIVATING_SKANDHA("captivating_skandha", "Captivating Skandha", ParticleTypes.NAUTILUS,
            fxs(fx(StatusEffects.REGENERATION, 1), fx(StatusEffects.RESISTANCE, 0),
                    fx(StatusEffects.DOLPHINS_GRACE, 0), fx(StatusEffects.STRENGTH, 4),
                    fx(StatusEffects.WATER_BREATHING, 0)),
            fxs(fx(StatusEffects.SLOWNESS, 1), fx(StatusEffects.WEAKNESS, 1)),
            0f, 0, false, false, Special.FLOOD,
            new Palette(Blocks.PRISMARINE_BRICKS, Blocks.DARK_PRISMARINE, Blocks.PRISMARINE,
                    Blocks.PRISMARINE_BRICKS, Blocks.DARK_PRISMARINE)),

    IDLE_DEATH_GAMBLE("idle_death_gamble", "Idle Death Gamble", ParticleTypes.TOTEM_OF_UNDYING,
            fxs(fx(StatusEffects.STRENGTH, 4), fx(StatusEffects.SPEED, 1),
                    fx(StatusEffects.RESISTANCE, 29), fx(StatusEffects.REGENERATION, 29),
                    fx(StatusEffects.SATURATION, 29), fx(StatusEffects.ABSORPTION, 3)),
            fxs(),
            0f, 0, false, false, Special.JACKPOT,
            new Palette(Blocks.QUARTZ_BLOCK, Blocks.RED_CONCRETE, Blocks.QUARTZ_PILLAR,
                    Blocks.GOLD_BLOCK, Blocks.EMERALD_BLOCK)),

    EMBODIMENT_OF_PERFECTION("embodiment_of_perfection", "Embodiment of Perfection", ParticleTypes.SOUL,
            fxs(fx(StatusEffects.RESISTANCE, 1), fx(StatusEffects.STRENGTH, 2)),
            fxs(fx(StatusEffects.WEAKNESS, 2), fx(StatusEffects.NAUSEA, 0)),
            0f, 0, false, false, Special.FANGS,
            new Palette(Blocks.DEEPSLATE_TILES, Blocks.SOUL_SOIL, Blocks.POLISHED_DEEPSLATE,
                    Blocks.CRYING_OBSIDIAN, Blocks.CHISELED_DEEPSLATE)),

    HANAMI_FLOWER_FIELD("hanami_flower_field", "Hanami's Flower Field", ParticleTypes.CHERRY_LEAVES,
            fxs(),
            fxs(),
            0f, 0, false, false, Special.FLOWERS,
            new Palette(Blocks.GRASS_BLOCK, Blocks.MOSS_BLOCK, Blocks.OAK_LOG,
                    Blocks.OAK_LEAVES, Blocks.POPPY)),

    DEADLY_SENTENCING("deadly_sentencing", "Deadly Sentencing", ParticleTypes.SOUL,
            fxs(),
            fxs(),
            0f, 0, false, true, Special.COURT,
            new Palette(Blocks.POLISHED_DIORITE, Blocks.POLISHED_BLACKSTONE, Blocks.QUARTZ_PILLAR,
                    Blocks.DARK_OAK_PLANKS, Blocks.DEEPSLATE_BRICKS));

    public enum Special { NONE, FIREBALLS, FANGS, FLOOD, JACKPOT, FLOWERS, COURT }

    public record Fx(RegistryEntry<StatusEffect> effect, int amp) {}
    public record Palette(Block floorA, Block floorB, Block pillar, Block cap, Block accent) {}

    public final String id;
    public final String displayName;
    public final ParticleEffect particle;
    public final Fx[] casterFx;
    public final Fx[] enemyFx;
    public final float slashDamage;   // damage per slash (0 = no slashes)
    public final int slashInterval;   // ticks between slashes
    public final boolean ignite;      // targets burn continuously
    public final boolean affectAll;   // true = every living entity except the caster
    public final Special special;
    public final Palette palette;

    DomainType(String id, String displayName, ParticleEffect particle, Fx[] casterFx, Fx[] enemyFx,
               float slashDamage, int slashInterval, boolean ignite, boolean affectAll,
               Special special, Palette palette) {
        this.id = id;
        this.displayName = displayName;
        this.particle = particle;
        this.casterFx = casterFx;
        this.enemyFx = enemyFx;
        this.slashDamage = slashDamage;
        this.slashInterval = slashInterval;
        this.ignite = ignite;
        this.affectAll = affectAll;
        this.special = special;
        this.palette = palette;
    }

    /** Only the classic domains build the black dome. */
    public boolean hasDome() {
        return special != Special.JACKPOT && special != Special.FLOWERS && special != Special.COURT;
    }

    private static Fx fx(RegistryEntry<StatusEffect> e, int amp) { return new Fx(e, amp); }
    private static Fx[] fxs(Fx... a) { return a; }

    /** Returns the domain encoded in a stamped Heavy Core, or null for any other stack. */
    public static DomainType fromStack(ItemStack stack) {
        if (stack == null || !stack.isOf(Items.HEAVY_CORE)) return null;
        NbtComponent data = stack.get(DataComponentTypes.CUSTOM_DATA);
        if (data == null) return null;
        String id = data.copyNbt().getString("domain_type", "");
        for (DomainType t : values()) if (t.id.equals(id)) return t;
        return null;
    }
}
