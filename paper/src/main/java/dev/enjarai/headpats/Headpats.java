package dev.enjarai.headpats;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public final class Headpats extends JavaPlugin implements Listener {
    private static final String UPDATE_CHANNEL = "headpats:petting";
    private static final String SYNC_CHANNEL = "cardinal-components:entity_sync";
    private static final String PETTING_COMPONENT = "headpats:petting";

    private final Map<UUID, UUID> pettingMap = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> pettedCounts = new ConcurrentHashMap<>();
    private final Map<Integer, UUID> entityIds = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> playerEntityIds = new ConcurrentHashMap<>();

    private BukkitTask cleanupTask;
    private boolean folia;
    private boolean foliaCleanupScheduled;

    @Override
    public void onEnable() {
        folia = isFolia();

        for (Player player : getServer().getOnlinePlayers()) {
            trackEntityId(player);
        }

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getMessenger().registerOutgoingPluginChannel(this, SYNC_CHANNEL);
        getServer().getMessenger().registerIncomingPluginChannel(this, UPDATE_CHANNEL, (channel, player, message) ->
                handlePettingUpdate(player, message));

        scheduleCleanup();
        getLogger().info("Headpats sync enabled for Minecraft 1.21.11" + (folia ? " on Folia." : "."));
    }

    private void handlePettingUpdate(Player player, byte[] message) {
        trackEntityId(player);

        int pettedEntityId;
        try {
            pettedEntityId = ByteBuffer.wrap(message).getInt();
        } catch (RuntimeException e) {
            getLogger().warning("Received invalid headpats packet from " + player.getName() + ".");
            return;
        }

        var playerUuid = player.getUniqueId();
        var newPettedUuid = pettedEntityId == -1 ? null : entityIds.get(pettedEntityId);
        var oldPettedUuid = pettingMap.get(playerUuid);

        if (Objects.equals(oldPettedUuid, newPettedUuid)) {
            return;
        }

        if (oldPettedUuid != null) {
            decrementPettedCount(oldPettedUuid);
        }

        if (newPettedUuid == null) {
            pettingMap.remove(playerUuid);
        } else {
            pettingMap.put(playerUuid, newPettedUuid);
            pettedCounts.merge(newPettedUuid, 1, Integer::sum);
        }

        sendSyncFor(playerUuid);
        if (oldPettedUuid != null) {
            sendSyncFor(oldPettedUuid);
        }
        if (newPettedUuid != null && !newPettedUuid.equals(oldPettedUuid)) {
            sendSyncFor(newPettedUuid);
        }
    }

    private byte[] getSyncBuf(int networkId, UUID uuid) {
        var pettingBuf = new ByteArrayOutputStream();

        // CCA header
        writeVarInt(pettingBuf, networkId);
        pettingBuf.write(0);
        writeUtf(pettingBuf, PETTING_COMPONENT, 32767);

        // payload
        var subBuf = new ByteArrayOutputStream();
        var pettedUuid = pettingMap.get(uuid);
        subBuf.write(pettedUuid == null ? 0 : 1);
        if (pettedUuid != null) {
            writeLong(subBuf, pettedUuid.getMostSignificantBits());
            writeLong(subBuf, pettedUuid.getLeastSignificantBits());
        }
        writeInt(subBuf, pettedCounts.getOrDefault(uuid, 0));

        var payload = subBuf.toByteArray();
        writeVarInt(pettingBuf, payload.length);
        pettingBuf.write(payload, 0, payload.length);

        return pettingBuf.toByteArray();
    }

    private void sendSyncFor(UUID uuid) {
        var entityId = playerEntityIds.get(uuid);
        if (entityId != null) {
            sendSyncBuf(getSyncBuf(entityId, uuid));
        }
    }

    private void sendSyncBuf(byte[] buf) {
        for (Player recipient : getServer().getOnlinePlayers()) {
            runForPlayer(recipient, () -> {
                if (recipient.isOnline()) {
                    recipient.sendPluginMessage(this, SYNC_CHANNEL, buf);
                }
            });
        }
    }

    private void trackEntityId(Player player) {
        var uuid = player.getUniqueId();
        var entityId = player.getEntityId();
        var previousEntityId = playerEntityIds.put(uuid, entityId);
        if (previousEntityId != null && previousEntityId != entityId) {
            entityIds.remove(previousEntityId);
        }
        entityIds.put(entityId, uuid);
    }

    private void forgetEntityId(Player player) {
        var uuid = player.getUniqueId();
        var entityId = playerEntityIds.remove(uuid);
        if (entityId != null) {
            entityIds.remove(entityId);
        }
    }

    private void decrementPettedCount(UUID uuid) {
        pettedCounts.computeIfPresent(uuid, (key, value) -> value <= 1 ? null : value - 1);
    }

    private void cleanupPettedCounts() {
        for (UUID uuid : pettedCounts.keySet()) {
            if (!pettingMap.containsValue(uuid)) {
                pettedCounts.remove(uuid);
                sendSyncFor(uuid);
            }
        }
    }

    @Override
    public void onDisable() {
        getServer().getMessenger().unregisterOutgoingPluginChannel(this);
        getServer().getMessenger().unregisterIncomingPluginChannel(this);
        if (cleanupTask != null) {
            cleanupTask.cancel();
        } else if (foliaCleanupScheduled) {
            cancelFoliaTasks();
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        trackEntityId(event.getPlayer());
    }

    @EventHandler
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        trackEntityId(event.getPlayer());
    }

    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        runForPlayer(event.getPlayer(), () -> trackEntityId(event.getPlayer()));
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        var uuid = event.getPlayer().getUniqueId();
        forgetEntityId(event.getPlayer());

        var oldPettedUuid = pettingMap.remove(uuid);
        if (oldPettedUuid != null) {
            decrementPettedCount(oldPettedUuid);
            sendSyncFor(oldPettedUuid);
        }

        var pettersToUpdate = ConcurrentHashMap.<UUID>newKeySet();
        pettingMap.entrySet().removeIf(entry -> {
            if (entry.getValue().equals(uuid)) {
                pettersToUpdate.add(entry.getKey());
                return true;
            }
            return false;
        });
        pettersToUpdate.forEach(this::sendSyncFor);

        pettedCounts.remove(uuid);
    }

    private void scheduleCleanup() {
        if (folia) {
            foliaCleanupScheduled = scheduleFoliaCleanup();
            if (!foliaCleanupScheduled) {
                getLogger().severe("Could not schedule Folia cleanup task. Disabling Headpats sync.");
                getServer().getPluginManager().disablePlugin(this);
            }
            return;
        }

        cleanupTask = getServer().getScheduler().runTaskTimer(this, this::cleanupPettedCounts, 20L, 20L);
    }

    private boolean scheduleFoliaCleanup() {
        try {
            var scheduler = getServer().getClass().getMethod("getGlobalRegionScheduler").invoke(getServer());
            var runAtFixedRate = scheduler.getClass().getMethod(
                    "runAtFixedRate",
                    org.bukkit.plugin.Plugin.class,
                    Consumer.class,
                    long.class,
                    long.class
            );

            runAtFixedRate.invoke(scheduler, this, (Consumer<Object>) task -> cleanupPettedCounts(), 20L, 20L);
            return true;
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            return false;
        }
    }

    private void cancelFoliaTasks() {
        try {
            var scheduler = getServer().getClass().getMethod("getGlobalRegionScheduler").invoke(getServer());
            var cancelTasks = scheduler.getClass().getMethod("cancelTasks", org.bukkit.plugin.Plugin.class);
            cancelTasks.invoke(scheduler, this);
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            getLogger().warning("Could not cancel Folia scheduled tasks cleanly.");
        }
    }

    private void runForPlayer(Player player, Runnable task) {
        if (!folia) {
            task.run();
            return;
        }

        try {
            var scheduler = player.getClass().getMethod("getScheduler").invoke(player);
            var execute = scheduler.getClass().getMethod(
                    "execute",
                    org.bukkit.plugin.Plugin.class,
                    Runnable.class,
                    Runnable.class,
                    long.class
            );
            execute.invoke(scheduler, this, task, null, 1L);
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            getLogger().warning("Could not schedule a Folia entity task for " + player.getName() + ".");
        }
    }

    private static boolean isFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static void writeUtf(ByteArrayOutputStream out, String value, int maxLength) {
        if (value.length() > maxLength) {
            throw new IllegalArgumentException("String is too long.");
        }

        var bytes = value.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeVarInt(ByteArrayOutputStream out, int value) {
        while ((value & -128) != 0) {
            out.write(value & 127 | 128);
            value >>>= 7;
        }
        out.write(value);
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value >>> 24 & 255);
        out.write(value >>> 16 & 255);
        out.write(value >>> 8 & 255);
        out.write(value & 255);
    }

    private static void writeLong(ByteArrayOutputStream out, long value) {
        out.write((int) (value >>> 56) & 255);
        out.write((int) (value >>> 48) & 255);
        out.write((int) (value >>> 40) & 255);
        out.write((int) (value >>> 32) & 255);
        out.write((int) (value >>> 24) & 255);
        out.write((int) (value >>> 16) & 255);
        out.write((int) (value >>> 8) & 255);
        out.write((int) value & 255);
    }
}
