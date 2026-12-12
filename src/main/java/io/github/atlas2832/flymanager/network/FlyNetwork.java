package io.github.atlas2832.flymanager.network;

import io.github.atlas2832.flymanager.FlyManager;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.Optional;

public final class FlyNetwork {
    private static final String PROTOCOL = "1";
    private static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
        new ResourceLocation(FlyManager.MODID, "main"),
        () -> PROTOCOL,
        NetworkRegistry.acceptMissingOr(PROTOCOL::equals),
        NetworkRegistry.acceptMissingOr(PROTOCOL::equals)
    );

    private FlyNetwork() {
    }

    public static void register() {
        CHANNEL.registerMessage(0, OverridePacket.class,
            OverridePacket::encode,
            OverridePacket::decode,
            OverridePacket::handle,
            Optional.of(NetworkDirection.PLAY_TO_CLIENT));
    }

    public static void sendOverride(ServerPlayer player, Boolean override) {
        if (player.connection == null || !CHANNEL.isRemotePresent(player.connection.connection)) {
            return;
        }
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player),
            new OverridePacket(player.getUUID(), override));
    }
}
