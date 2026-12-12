package io.github.atlas2832.flymanager.network;

import io.github.atlas2832.flymanager.FlyManager;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;

import java.util.UUID;
import java.util.function.Supplier;

public final class OverridePacket {
    private final UUID target;
    private final Boolean override;

    public OverridePacket(UUID target, Boolean override) {
        this.target = target;
        this.override = override;
    }

    public void encode(FriendlyByteBuf buf) {
        buf.writeUUID(target);
        buf.writeBoolean(override != null);
        if (override != null) {
            buf.writeBoolean(override);
        }
    }

    public static OverridePacket decode(FriendlyByteBuf buf) {
        UUID target = buf.readUUID();
        Boolean override = buf.readBoolean() ? buf.readBoolean() : null;
        return new OverridePacket(target, override);
    }

    public void handle(Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> FlyManager.acceptClientOverride(target, override));
        ctx.get().setPacketHandled(true);
    }
}
