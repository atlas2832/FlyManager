package io.github.atlas2832.flymanager;

import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.config.ModConfigEvent;

@Mod.EventBusSubscriber(modid = FlyManager.MODID, bus = Mod.EventBusSubscriber.Bus.MOD)
public class Config {
    private static final ForgeConfigSpec.Builder BUILDER = new ForgeConfigSpec.Builder();

    public static final ForgeConfigSpec.BooleanValue LOG_ENABLED = BUILDER
        .comment("Enable FlyManager debug logging")
        .define("logEnabled", false);

    public static final ForgeConfigSpec.BooleanValue PREVENT_FORCED_DROP = BUILDER
        .comment("Suppress mod-written flying=false while flight is still permitted by another mod")
        .define("preventForcedDrop", true);

    public static final ForgeConfigSpec SPEC = BUILDER.build();

    public static volatile boolean logEnabled;
    public static volatile boolean preventForcedDrop;

    @SubscribeEvent
    static void onLoad(final ModConfigEvent event) {
        logEnabled = LOG_ENABLED.get();
        preventForcedDrop = PREVENT_FORCED_DROP.get();
    }
}