package io.github.atlas2832.flymanager;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.logging.LogUtils;
import io.github.atlas2832.flymanager.network.FlyNetwork;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import org.slf4j.Logger;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Mod(FlyManager.MODID)
public final class FlyManager {
    public static final String MODID = "flymanager";
    private static final Logger LOGGER = LogUtils.getLogger();

    // Abilities -> (modId -> request info). Weak keys: auto-cleaned on GC.
    private static final Map<Abilities, Map<String, RequestInfo>> REQUESTS =
        Collections.synchronizedMap(new WeakHashMap<>());

    // Per-mod request state with duplicate write counter.
    private static final class RequestInfo {
        volatile boolean currentValue;
        int duplicateCount;
    }

    private static final int MAX_DUP_COUNT = 1000;
    // Abilities -> owning player UUID (linked on login/respawn/command).
    private static final Map<Abilities, UUID> ABILITY_OWNER = Collections.synchronizedMap(new WeakHashMap<>());
    // player UUID -> override (absent = normal OR logic). Server-side only.
    private static final Map<UUID, Boolean> PLAYER_OVERRIDES = new ConcurrentHashMap<>();
    // player UUID -> live server player, used to push ability changes to the client.
    private static final Map<UUID, ServerPlayer> SERVER_PLAYERS = new ConcurrentHashMap<>();
    // Abilities instances owned by the client (LocalPlayer), not by the integrated server.
    // Client values are authoritative and only change through server packets.
    private static final Set<Abilities> CLIENT_ABILITIES =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    // Overrides are stored in the world folder so they survive relog/restart.
    private static final String OVERRIDE_FILE = "flymanager-overrides.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final class OverrideData {
        Map<String, Boolean> overrides = new LinkedHashMap<>();
    }

    public FlyManager() {
        MinecraftForge.EVENT_BUS.register(this);
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, Config.SPEC);
        FlyNetwork.register();
    }

    // Called by transformed bytecode instead of `PUTFIELD Abilities.mayfly`.
    // Same stack shape ([abilitiesRef, value]) as the replaced instruction.
    public static void setRequested(Abilities abilities, boolean value) {
        if (abilities == null) {
            logWarn("setRequested called with null abilities");
            return;
        }

        String modId = getCallerModId();
        boolean isVanilla = "minecraft".equals(modId) || "forge".equals(modId);
        boolean clientSync = isClientAbilitySync();

        // Client-side ability data is authoritative from the server. Letting
        // client MODs write it here lets the client and server disagree (client
        // mayfly=true, server false), which produces "flying but taking fall damage".
        if (!clientSync && isClientAbilities(abilities)) {
            logInfo("setRequested: ignored client-side mayfly={} from {} (server-authoritative)", value, modId);
            return;
        }

        Map<String, RequestInfo> modRequests = REQUESTS.computeIfAbsent(abilities, k -> new ConcurrentHashMap<>());

        RequestInfo info = modRequests.computeIfAbsent(modId, k -> new RequestInfo());
        boolean isToggle;
        synchronized (info) {
            isToggle = info.currentValue != value;
            if (isToggle) {
                info.currentValue = value;
                info.duplicateCount = 0; // reset on toggle
            } else if (!isVanilla && info.duplicateCount < MAX_DUP_COUNT) {
                info.duplicateCount++; // duplicate write (skip vanilla/forge)
            }
        }

        logInfo("setRequested: modId={} value={} abilities={}", modId, value, abilities);
        // The client's ability packet reflects the server's arbitration result.
        boolean effective = clientSync ? value : computeEffective(abilities, modRequests);
        int dup;
        synchronized (info) {
            dup = info.duplicateCount;
        }
        logInfo("setRequested: modId={} value={} effective={} dup={}",
            modId, value, effective, dup);
        // Direct write (this class is excluded from transformation).
        // applyEffective notifies the client when the value actually changes.
        applyEffective(abilities, effective);
        // A denied grant can leave the client with a stale ability state.
        if (value && !effective && isToggle) {
            syncAbilities(abilities);
        }
    }

    // Revoking flight also clears flying (vanilla pairs them; otherwise stuck flying).
    // Granting never auto-flies.
    private static void applyEffective(Abilities abilities, boolean effective) {
        boolean changed = abilities.mayfly != effective;
        abilities.mayfly = effective;
        if (!effective && abilities.flying) {
            abilities.flying = false;
            changed = true;
        }
        if (changed) syncAbilities(abilities);
    }

    // Server-side abilities are authoritative; the client only learns about them
    // through ClientboundPlayerAbilitiesPacket.
    private static void syncAbilities(Abilities abilities) {
        if (isClientAbilities(abilities)) return;
        UUID owner = ABILITY_OWNER.get(abilities);
        if (owner == null) return;
        ServerPlayer player = SERVER_PLAYERS.get(owner);
        if (player != null && player.getAbilities() == abilities) {
            player.onUpdateAbilities();
        }
    }

    // LocalPlayer's Abilities instance. Its values must only change through the
    // server's ability packet; otherwise client-only mods can desync it from the
    // server (client mayfly=true, server false -> flying but taking fall damage).
    private static boolean isClientAbilities(Abilities abilities) {
        return CLIENT_ABILITIES.contains(abilities);
    }

    // Called by transformed bytecode instead of `PUTFIELD Abilities.flying`.
    // Blocks flying=true without flight permission, and suppresses mod-written
    // flying=false while flight is still permitted by another mod.
    // Vanilla writes pass through except for the permission check.
    public static void setFlying(Abilities abilities, boolean value) {
        if (abilities == null) {
            logWarn("setFlying called with null abilities");
            return;
        }
        // The client's ability packet already contains the server's decision.
        if (isClientAbilitySync()) {
            abilities.flying = value;
            return;
        }
        boolean clientSide = CLIENT_ABILITIES.contains(abilities);
        boolean mayfly = clientSide
            ? abilities.mayfly
            : computeEffective(abilities, REQUESTS.getOrDefault(abilities, Map.of()));

        if (value) {
            if (!mayfly) {
                logInfo("setFlying: blocked flying=true (no flight permission)");
                boolean wasFlying = abilities.flying;
                abilities.flying = false;
                // The client toggles flight locally before the server sees it.
                // If the server denies it, the client must be corrected even when
                // the server's flying flag was already false.
                if (!clientSide && (wasFlying || isServerboundAbilityUpdate())) {
                    syncAbilities(abilities);
                }
                return;
            }
        } else if (abilities.flying && Config.preventForcedDrop) {
            String modId = getCallerModId();
            if (!"minecraft".equals(modId) && !"forge".equals(modId) && mayfly) {
                logInfo("setFlying: suppressed flying=false from mod {} (flight still permitted)", modId);
                return;
            }
        }
        if (abilities.flying != value) {
            abilities.flying = value;
            syncAbilities(abilities);
        }
    }

    // Resolves the writing mod at runtime. The first frame outside this mod is
    // the writer; vanilla/Forge writers collapse into a single "minecraft" slot.
    public static String getCallerModId() {
        StackWalker walker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
        return walker.walk(frames -> frames
            .map(StackWalker.StackFrame::getDeclaringClass)
            .filter(c -> c != null)
            .filter(c -> !c.getName().startsWith("io.github.atlas2832.flymanager."))
            .findFirst()
            .map(c -> {
                String name = c.getName();
                if (name.startsWith("net.minecraft.") || name.startsWith("com.mojang.")) {
                    return "minecraft";
                }
                if (name.startsWith("net.minecraftforge.")) {
                    return "forge";
                }
                Module module = c.getModule();
                String modId = module != null ? module.getName() : null;
                return modId != null ? modId : "unknown";
            })
            .orElse("unknown")
        );
    }

    // True when the write originates from the client's server-ability sync.
    private static boolean isClientAbilitySync() {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> frames
            .map(StackWalker.StackFrame::getDeclaringClass)
            .filter(c -> c != null)
            .filter(c -> !c.getName().startsWith("io.github.atlas2832.flymanager."))
            .findFirst()
            .map(c -> "net.minecraft.client.multiplayer.ClientPacketListener".equals(c.getName()))
            .orElse(false)
        );
    }

    // True when the write came from ServerboundPlayerAbilitiesPacket handling.
    private static boolean isServerboundAbilityUpdate() {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> frames
            .map(StackWalker.StackFrame::getDeclaringClass)
            .filter(c -> c != null)
            .filter(c -> !c.getName().startsWith("io.github.atlas2832.flymanager."))
            .findFirst()
            .map(c -> "net.minecraft.server.network.ServerGamePacketListenerImpl".equals(c.getName()))
            .orElse(false)
        );
    }

    // Precedence: per-player override > OR of mod requests (server side only).
    private static boolean computeEffective(Abilities abilities, Map<String, RequestInfo> modRequests) {
        UUID owner = ABILITY_OWNER.get(abilities);
        if (owner != null) {
            Boolean override = PLAYER_OVERRIDES.get(owner);
            if (override != null) {
                logInfo("computeEffective: override FOUND for UUID={} -> {}", owner, override);
                return override;
            } else {
                logInfo("computeEffective: NO override for UUID={}, falling back to OR", owner);
            }
        } else {
            logInfo("computeEffective: NO owner mapping for abilities={}, falling back to OR", abilities);
        }
        boolean orResult = modRequests.values().stream().anyMatch(info -> info.currentValue);
        logInfo("computeEffective: OR result={}", orResult);
        return orResult;
    }

    private static void recompute(Abilities abilities) {
        if (abilities == null) return;
        Map<String, RequestInfo> modRequests = REQUESTS.getOrDefault(abilities, Map.of());
        boolean effective = computeEffective(abilities, modRequests);
        if (abilities.mayfly != effective || (!effective && abilities.flying)) {
            logInfo("recompute: effective={} requests={}", effective, modRequests);
            applyEffective(abilities, effective);
        }
    }

    public static void linkAbilities(Player player) {
        if (player == null) return;
        Abilities abilities = player.getAbilities();
        UUID uuid = player.getUUID();
        ABILITY_OWNER.put(abilities, uuid);
        if (!(player instanceof ServerPlayer serverPlayer)) {
            // Client abilities are driven exclusively by ability packets.
            CLIENT_ABILITIES.add(abilities);
            return;
        }
        SERVER_PLAYERS.put(uuid, serverPlayer);
        // Re-apply an existing override to the new Abilities instance.
        if (PLAYER_OVERRIDES.containsKey(uuid)) {
            recompute(abilities);
            syncAbilities(abilities);
        }
    }

    // Applies an override sent by the server to the client-side LocalPlayer.
    // Only non-null overrides change the local value; disabling lets the next
    // ability packet carry the server's OR result.
    public static void acceptClientOverride(UUID uuid, Boolean override) {
        if (override == null) return;
        List<Abilities> targets = new ArrayList<>();
        synchronized (CLIENT_ABILITIES) {
            for (Abilities abilities : CLIENT_ABILITIES) {
                if (uuid.equals(ABILITY_OWNER.get(abilities))) {
                    targets.add(abilities);
                }
            }
        }
        for (Abilities abilities : targets) {
            abilities.mayfly = override;
            if (!override && abilities.flying) {
                abilities.flying = false;
            }
        }
    }

    public static void clearClientOverrides() {
        synchronized (CLIENT_ABILITIES) {
            CLIENT_ABILITIES.clear();
        }
    }

    @SubscribeEvent
    public void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
        Player player = event.getEntity();
        linkAbilities(player);
        if (player instanceof ServerPlayer serverPlayer) {
            FlyNetwork.sendOverride(serverPlayer, PLAYER_OVERRIDES.get(serverPlayer.getUUID()));
        }
    }

    @SubscribeEvent
    public void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        Player player = event.getEntity();
        ABILITY_OWNER.remove(player.getAbilities());
        if (player instanceof ServerPlayer serverPlayer) {
            SERVER_PLAYERS.remove(serverPlayer.getUUID(), serverPlayer);
        }
    }

    @SubscribeEvent
    public void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent event) {
        // linkAbilities re-applies any stored override to the new Abilities instance.
        Player player = event.getEntity();
        linkAbilities(player);
        if (player instanceof ServerPlayer serverPlayer) {
            FlyNetwork.sendOverride(serverPlayer, PLAYER_OVERRIDES.get(serverPlayer.getUUID()));
        }
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        loadOverrides(event.getServer());
    }

    @SubscribeEvent
    public void onServerStopped(ServerStoppedEvent event) {
        PLAYER_OVERRIDES.clear();
        SERVER_PLAYERS.clear();
        REQUESTS.clear();
        ABILITY_OWNER.clear();
    }

    private static Path overrideFile(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve(OVERRIDE_FILE);
    }

    private static void loadOverrides(MinecraftServer server) {
        Path file = overrideFile(server);
        if (!Files.exists(file)) return;
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            OverrideData data = GSON.fromJson(reader, OverrideData.class);
            if (data == null || data.overrides == null) return;
            int loaded = 0;
            for (Map.Entry<String, Boolean> entry : data.overrides.entrySet()) {
                try {
                    PLAYER_OVERRIDES.put(UUID.fromString(entry.getKey()), entry.getValue());
                    loaded++;
                } catch (IllegalArgumentException ignored) {
                }
            }
            logInfo("loadOverrides: loaded {} overrides from {}", loaded, file);
        } catch (Exception e) {
            LOGGER.warn("loadOverrides: failed for {}", file, e);
        }
    }

    private static void saveOverrides(MinecraftServer server) {
        Path file = overrideFile(server);
        OverrideData data = new OverrideData();
        PLAYER_OVERRIDES.forEach((uuid, value) -> data.overrides.put(uuid.toString(), value));
        try {
            Files.createDirectories(file.getParent());
            try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                GSON.toJson(data, writer);
            }
            logInfo("saveOverrides: saved {} overrides to {}", data.overrides.size(), file);
        } catch (Exception e) {
            LOGGER.warn("saveOverrides: failed for {}", file, e);
        }
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(
            Commands.literal("flymanager")
                .then(Commands.literal("status")
                    .executes(ctx -> showStatus(ctx.getSource(), null))
                    .then(Commands.argument("targets", EntityArgument.players())
                        .executes(ctx -> showStatus(ctx.getSource(), EntityArgument.getPlayers(ctx, "targets")))))
                .then(Commands.literal("override")
                    .requires(source -> source.hasPermission(2))
                    .then(modeNode("true", Boolean.TRUE))
                    .then(modeNode("false", Boolean.FALSE))
                    .then(modeNode("disabled", null)))
        );
    }

    private static LiteralArgumentBuilder<CommandSourceStack> modeNode(String mode, Boolean override) {
        return Commands.literal(mode)
            .executes(ctx -> applyOverride(ctx.getSource(), null, override, mode))
            .then(Commands.argument("targets", EntityArgument.players())
                .executes(ctx -> applyOverride(ctx.getSource(), EntityArgument.getPlayers(ctx, "targets"), override, mode)));
    }

    private static Collection<ServerPlayer> resolveTargets(CommandSourceStack source, Collection<ServerPlayer> targets) throws CommandSyntaxException {
        return targets != null ? targets : List.of(source.getPlayerOrException());
    }

    private static int applyOverride(CommandSourceStack source, Collection<ServerPlayer> targets,
            Boolean override, String modeName) throws CommandSyntaxException {
        targets = resolveTargets(source, targets);
        String names = targets.stream()
            .map(p -> p.getGameProfile().getName())
            .collect(Collectors.joining(", "));
        for (ServerPlayer player : targets) {
            Abilities abilities = player.getAbilities();
            linkAbilities(player);
            UUID uuid = player.getUUID();
            if (override == null) {
                PLAYER_OVERRIDES.remove(uuid);
                logInfo("applyOverride: REMOVED override for UUID={}", uuid);
            } else {
                PLAYER_OVERRIDES.put(uuid, override);
                logInfo("applyOverride: SET override for UUID={} -> {}", uuid, override);
            }
            recompute(abilities);
            syncAbilities(abilities);
            FlyNetwork.sendOverride(player, override);
        }
        saveOverrides(source.getServer());
        String msg = override == null
            ? "FlyManager override DISABLED (normal OR logic) for: " + names
            : "FlyManager override " + modeName.toUpperCase() + " for: " + names;
        source.sendSuccess(() -> Component.literal(msg), true);
        logInfo("flymanager override {} by {} for [{}]", modeName, source.getTextName(), names);
        return Command.SINGLE_SUCCESS;
    }

    private static int showStatus(CommandSourceStack source, Collection<ServerPlayer> targets) throws CommandSyntaxException {
        targets = resolveTargets(source, targets);
        for (ServerPlayer player : targets) {
            Abilities abilities = player.getAbilities();
            Map<String, RequestInfo> requests = REQUESTS.getOrDefault(abilities, Map.of());
            boolean effective = computeEffective(abilities, requests);
            Boolean override = PLAYER_OVERRIDES.get(player.getUUID());

            StringBuilder reqStr = new StringBuilder();
            boolean first = true;
            for (Map.Entry<String, RequestInfo> e : requests.entrySet()) {
                String modId = e.getKey();
                if (!first) reqStr.append('\n');
                first = false;
                RequestInfo info = e.getValue();
                int dup;
                synchronized (info) {
                    dup = info.duplicateCount;
                    info.duplicateCount = 0;
                }

                reqStr.append("    ").append(modId)
                    .append(" = ").append(info.currentValue);
                if (!"minecraft".equals(modId) && !"forge".equals(modId)) {
                    reqStr.append(" (dup=").append(dup).append(')');
                }
            }

            String reqDisplay = first ? " (none)" : "\n" + reqStr;

            source.sendSuccess(() -> Component.literal(
                player.getGameProfile().getName()
                    + "\n  effective: " + effective
                    + "\n  mayfly: " + abilities.mayfly
                    + "\n  flying: " + abilities.flying
                    + "\n  requests:" + reqDisplay
                    + "\n  override: " + (override != null ? override : "none")), false);
        }
        return Command.SINGLE_SUCCESS;
    }

    private static void logInfo(String msg, Object... args) {
        if (Config.logEnabled) LOGGER.info(msg, args);
    }
    private static void logWarn(String msg, Object... args) {
        if (Config.logEnabled) LOGGER.warn(msg, args);
    }
}
