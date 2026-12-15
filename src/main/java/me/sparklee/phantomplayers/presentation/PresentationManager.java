package me.sparklee.phantomplayers.presentation;

import me.sparklee.phantomplayers.config.Settings;
import me.sparklee.phantomplayers.names.NameRules;
import me.sparklee.phantomplayers.ping.PingManager;
import me.sparklee.phantomplayers.platform.Cancellable;
import me.sparklee.phantomplayers.platform.NmsPackets;
import me.sparklee.phantomplayers.platform.SchedulerService;
import me.sparklee.phantomplayers.population.ActiveFakePlayer;
import me.sparklee.phantomplayers.population.SpawnPoint;
import me.sparklee.phantomplayers.skin.SkinData;
import me.sparklee.phantomplayers.skin.SkinService;
import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns all presentation state: global player-info entries and per-viewer
 * virtual entities. Every player-facing send is scheduled on that viewer's
 * entity scheduler (or the global/region scheduler) so the same code path is
 * safe on Paper and Folia.
 */
public final class PresentationManager {

    private static final byte SKIN_PARTS = (byte) 0x7F;

    private final Plugin plugin;
    private final NmsPackets packets;
    private final SchedulerService scheduler;
    private final SkinService skins;
    private final PingManager pings;
    private final JoinQuitCompatibility joinQuit = new JoinQuitCompatibility();
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Set<Entry> falling = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean syncRunning = new AtomicBoolean();

    private volatile Settings settings;
    private Cancellable syncTask;
    private Cancellable fallTask;

    public PresentationManager(Plugin plugin, NmsPackets packets, SchedulerService scheduler,
                               SkinService skins, Settings settings) {
        this.plugin = plugin;
        this.packets = packets;
        this.scheduler = scheduler;
        this.skins = skins;
        this.settings = settings;
        this.pings = new PingManager(scheduler::runGlobalLater, this::onPingChanged, new Random());
        this.pings.apply(settings.ping());
    }

    public synchronized void start() {
        if (syncTask != null) {
            syncTask.cancel();
        }
        if (fallTask != null) {
            fallTask.cancel();
            fallTask = null;
        }
        long interval = settings.presentation().syncIntervalTicks();
        syncTask = scheduler.runGlobalRepeating(interval, interval, () -> syncAll(false));
        if (settings.presentation().gravity()) {
            fallTask = scheduler.runGlobalRepeating(2L, 2L, this::tickGravity);
        }
    }

    public synchronized void stop() {
        falling.clear();
        pings.stop();
        if (syncTask != null) {
            syncTask.cancel();
            syncTask = null;
        }
        if (fallTask != null) {
            fallTask.cancel();
            fallTask = null;
        }
        List<ActiveFakePlayer> active = new ArrayList<>();
        for (Entry entry : entries.values()) {
            active.add(entry.fake);
        }
        try {
            removeFakes(active);
        } catch (RuntimeException ignored) {
            entries.clear();
        }
    }

    public void updateSettings(Settings next) {
        Settings previous = this.settings;
        this.settings = next;
        if (previous.presentation().syncIntervalTicks() != next.presentation().syncIntervalTicks()
                || previous.presentation().gravity() != next.presentation().gravity()
                || syncTask == null) {
            start();
        }
        if (previous.presentation().gravity() != next.presentation().gravity()) {
            if (next.presentation().gravity()) {
                entries.values().forEach(this::beginFall);
            } else {
                falling.clear();
            }
        }
        if (!previous.ping().equals(next.ping())) {
            pings.apply(next.ping());
            List<Entry> all = new ArrayList<>(entries.values());
            for (Entry entry : all) {
                entry.latency = pings.allocate(entry.fake.identity().name());
            }
        }
    }

    public boolean isPresented(String name) {
        return entries.containsKey(NameRules.key(name));
    }

    public void addFakes(List<ActiveFakePlayer> fakes) {
        if (fakes.isEmpty()) {
            return;
        }
        List<Entry> added = new ArrayList<>(fakes.size());
        for (ActiveFakePlayer fake : fakes) {
            String key = NameRules.key(fake.identity().name());
            Entry entry = new Entry(fake, skins.cached(fake.identity().name()));
            if (entries.putIfAbsent(key, entry) == null) {
                entry.latency = pings.allocate(fake.identity().name());
                added.add(entry);
            }
        }
        if (added.isEmpty()) {
            return;
        }
        for (Entry entry : added) {
            joinQuit.recordSpawn(entry.fake.identity().name());
        }
        sendTab(added);
        for (Entry entry : added) {
            allocateAndSend(entry);
        }
    }

    public void removeFakes(List<ActiveFakePlayer> fakes) {
        if (fakes.isEmpty()) {
            return;
        }
        List<UUID> ids = new ArrayList<>(fakes.size());
        List<Entry> removed = new ArrayList<>(fakes.size());
        for (ActiveFakePlayer fake : fakes) {
            Entry entry = entries.remove(NameRules.key(fake.identity().name()));
            if (entry != null) {
                falling.remove(entry);
                removed.add(entry);
                ids.add(entry.fake.identity().uuid());
                joinQuit.recordDespawn(entry.fake.identity().name());
                pings.forget(entry.fake.identity().name());
            }
        }
        if (removed.isEmpty()) {
            return;
        }
        if (Bukkit.getOnlinePlayers().isEmpty()) {
            return;
        }
        Object removePacket = packets.tabRemove(ids);
        // One entity task per viewer, instead of one for every (viewer, fake) pair.
        int[] entityIds = removed.stream().mapToInt(e -> e.entityId.get()).filter(id -> id > 0).toArray();
        Object removeEntities = entityIds.length == 0 ? null : packets.removeEntities(entityIds);
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            scheduler.runForPlayer(viewer, () -> {
                if (viewer.isOnline()) {
                    packets.send(viewer, removePacket);
                    if (removeEntities != null) {
                        packets.send(viewer, removeEntities);
                    }
                }
            });
        }
    }

    public boolean hasSkin(String key, SkinData skin) {
        Entry entry = entries.get(key);
        return entry != null && Objects.equals(entry.skin, skin);
    }

    public void updateSkin(String name, SkinData skin) {
        Entry entry = entries.get(NameRules.key(name));
        if (entry == null) {
            return;
        }
        if (Objects.equals(skin, entry.skin)) {
            return;
        }
        entry.skin = skin;
        sendTab(List.of(entry));

        int entityId = entry.entityId.get();
        if (entityId <= 0) {
            return;
        }
        for (UUID viewerId : List.copyOf(entry.viewers)) {
            Player viewer = Bukkit.getPlayer(viewerId);
            if (viewer == null) {
                continue;
            }
            scheduler.runForPlayer(viewer, () -> {
                if (!viewer.isOnline() || entries.get(NameRules.key(name)) != entry
                        || !entry.viewers.contains(viewerId)) {
                    return;
                }
                Location location = fakeLocation(entry);
                if (location == null) {
                    return;
                }
                Object add = packets.addEntity(entityId, entry.fake.identity().uuid(), location);
                packets.send(viewer, packets.removeEntities(new int[]{entityId}));
                packets.send(viewer, add);
                sendMetadata(viewer, entityId);
            });
        }
    }

    public void syncViewer(Player viewer) {
        if (!viewer.isOnline()) {
            return;
        }
        List<Entry> snapshot = List.copyOf(entries.values());
        if (snapshot.isEmpty()) {
            return;
        }
        sendTabTo(viewer, tabPackets(snapshot));
        scheduleReconcile(viewer, snapshot);
    }

    public void resyncViewer(Player viewer) {
        forgetViewer(viewer.getUniqueId());
        syncViewer(viewer);
    }

    /**
     * Re-asserts the player-info entries and virtual entities right away and a few more times
     * shortly after the client has spawned. Three things can otherwise lose the presentation for
     * a rejoining player: the entity scheduler is not running yet during the join event, the
     * client is still loading chunks when entity packets arrive, and the server's own initial
     * player-info packet is sent after {@link PlayerJoinEvent}.
     */
    public void onViewerJoin(Player viewer) {
        resyncViewer(viewer);
        JoinResync.schedule(scheduler, viewer, () -> retryViewerJoin(viewer),
                exception -> warn("schedule join retry for " + viewer.getName(), exception));
    }

    private void retryViewerJoin(Player viewer) {
        if (!viewer.isOnline()) {
            return;
        }
        List<Entry> snapshot = List.copyOf(entries.values());
        if (snapshot.isEmpty()) {
            return;
        }
        sendTabTo(viewer, tabPackets(snapshot));
        // Clear the membership outside the entity task so a dropped task still lets the periodic
        // reconciliation re-add the entities instead of believing the viewer already has them.
        forgetViewer(viewer.getUniqueId());
        scheduleReconcile(viewer, snapshot);
    }

    private void scheduleReconcile(Player viewer, List<Entry> snapshot) {
        try {
            scheduler.runForPlayer(viewer, () -> {
                if (viewer.isOnline()) {
                    reconcile(viewer, snapshot);
                }
            });
        } catch (RuntimeException exception) {
            warn("schedule viewer reconciliation", exception);
        }
    }

    public void forgetViewer(UUID viewerId) {
        for (Entry entry : entries.values()) {
            entry.viewers.remove(viewerId);
        }
    }

    public void syncAll() {
        syncAll(true);
    }

    private void syncAll(boolean refreshTab) {
        if (entries.isEmpty() || !syncRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            List<Entry> snapshot = List.copyOf(entries.values());
            if (snapshot.isEmpty()) {
                return;
            }
            // Spawn, join retries, reload, skin and ping changes already update the TAB list.
            if (refreshTab) {
                sendTab(snapshot);
            }
            for (Player viewer : Bukkit.getOnlinePlayers()) {
                scheduleReconcile(viewer, snapshot);
            }
            for (Entry entry : snapshot) {
                if (entry.entityId.get() <= 0) {
                    allocateAndSend(entry);
                }
            }
        } finally {
            syncRunning.set(false);
        }
    }

    private void reconcile(Player viewer, Collection<Entry> snapshot) {
        if (!viewer.isOnline()) {
            forgetViewer(viewer.getUniqueId());
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        Location viewerLocation = viewer.getLocation();
        World viewerWorld = viewer.getWorld();
        double maxDistance = settings.presentation().entityViewDistance();
        double maxDistanceSquared = maxDistance * maxDistance;

        List<Entry> toAdd = new ArrayList<>();
        List<Integer> toRemove = new ArrayList<>();
        for (Entry entry : snapshot) {
            if (entries.get(NameRules.key(entry.fake.identity().name())) != entry) {
                continue;
            }
            double dx = viewerLocation.getX() - entry.x;
            double dy = viewerLocation.getY() - entry.y;
            double dz = viewerLocation.getZ() - entry.z;
            boolean eligible = viewerWorld.getName().equals(entry.fake.location().world())
                    && dx * dx + dy * dy + dz * dz <= maxDistanceSquared;
            int entityId = entry.entityId.get();
            if (!eligible) {
                if (entityId > 0 && entry.viewers.remove(viewerId)) {
                    toRemove.add(entityId);
                }
            } else if (entityId > 0 && !entry.viewers.contains(viewerId)) {
                toAdd.add(entry);
            }
        }
        if (!toRemove.isEmpty()) {
            int[] ids = new int[toRemove.size()];
            for (int index = 0; index < ids.length; index++) {
                ids[index] = toRemove.get(index);
            }
            packets.send(viewer, packets.removeEntities(ids));
        }
        for (Entry entry : toAdd) {
            Location location = fakeLocation(entry);
            if (location == null) {
                continue;
            }
            int entityId = entry.entityId.get();
            if (entityId <= 0) {
                continue;
            }
            entry.viewers.add(viewerId);
            packets.send(viewer, packets.addEntity(entityId, entry.fake.identity().uuid(), location));
            sendMetadata(viewer, entityId);
        }
    }

    private void allocateAndSend(Entry entry) {
        SpawnPoint point = entry.fake.location();
        World world = Bukkit.getWorld(point.world());
        if (world == null) {
            return;
        }
        Location location = new Location(world, point.x(), point.y(), point.z(), point.yaw(), point.pitch());
        try {
            scheduler.runAtLocation(world, location, () -> {
                if (entries.get(NameRules.key(entry.fake.identity().name())) != entry) {
                    return;
                }
                if (entry.entityId.get() <= 0) {
                    int entityId = packets.allocateEntityId(world, location);
                    if (entityId > 0) {
                        entry.entityId.set(entityId);
                    }
                }
                sendEntityToEligible(entry);
                beginFall(entry);
            });
        } catch (RuntimeException ignored) {
            // Scheduler unavailable during shutdown.
        }
    }

    private void sendEntityToEligible(Entry entry) {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            scheduler.runForPlayer(viewer, () -> sendEntityToViewer(entry, viewer));
        }
    }

    private void sendEntityToViewer(Entry entry, Player viewer) {
        if (entries.get(NameRules.key(entry.fake.identity().name())) != entry) {
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        if (!viewer.isOnline()) {
            entry.viewers.remove(viewerId);
            return;
        }
        int entityId = entry.entityId.get();
        if (entityId <= 0) {
            return;
        }
        Location location = fakeLocation(entry);
        if (location == null) {
            return;
        }
        boolean eligible = Objects.equals(viewer.getWorld(), location.getWorld())
                && viewer.getLocation().distanceSquared(location)
                <= settings.presentation().entityViewDistance() * settings.presentation().entityViewDistance();
        if (!eligible) {
            if (entry.viewers.remove(viewerId)) {
                packets.send(viewer, packets.removeEntities(new int[]{entityId}));
            }
            return;
        }
        if (entry.viewers.add(viewerId)) {
            packets.send(viewer, packets.addEntity(entityId, entry.fake.identity().uuid(), location));
            sendMetadata(viewer, entityId);
        }
    }

    private void sendMetadata(Player viewer, int entityId) {
        if (!settings.presentation().skinLayers()) {
            return;
        }
        Object metadata = packets.metadata(entityId, SKIN_PARTS);
        if (metadata != null) {
            packets.send(viewer, metadata);
        }
    }

    private void sendTab(List<Entry> snapshot) {
        if (snapshot.isEmpty() || Bukkit.getOnlinePlayers().isEmpty()) {
            return;
        }
        List<Object> updates = tabPackets(snapshot);
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            sendTabTo(viewer, updates);
        }
    }

    private List<Object> tabPackets(List<Entry> snapshot) {
        // Keep textured profiles in small packets, even with a large population.
        List<Object> result = new ArrayList<>();
        for (int start = 0; start < snapshot.size(); start += 128) {
            result.add(buildTab(snapshot.subList(start, Math.min(start + 128, snapshot.size()))));
        }
        return List.copyOf(result);
    }

    private Object buildTab(List<Entry> snapshot) {
        List<NmsPackets.TabEntry> profiles = new ArrayList<>(snapshot.size());
        boolean listed = settings.presentation().tabList();
        for (Entry entry : snapshot) {
            profiles.add(new NmsPackets.TabEntry(entry.fake.identity().uuid(), entry.fake.identity().name(),
                    entry.skin, listed, entry.latency));
        }
        return packets.tabUpsert(profiles);
    }

    private void onPingChanged(Collection<String> names) {
        if (names.isEmpty()) {
            return;
        }
        List<Entry> updated = new ArrayList<>(names.size());
        for (String key : names) {
            Entry entry = entries.get(key);
            if (entry != null) {
                entry.latency = pings.current(entry.fake.identity().name());
                updated.add(entry);
            }
        }
        if (!updated.isEmpty()) {
            sendTab(updated);
        }
    }

    private void sendTabTo(Player viewer, List<Object> updates) {
        scheduler.runForPlayer(viewer, () -> {
            if (viewer.isOnline()) {
                try {
                    for (Object packet : updates) {
                        packets.send(viewer, packet);
                    }
                } catch (RuntimeException exception) {
                    warn("send player-info update to " + viewer.getName(), exception);
                }
            }
        });
    }

    private void scheduleEntitySend(Player viewer, Object packet) {
        scheduler.runForPlayer(viewer, () -> {
            if (viewer.isOnline()) {
                packets.send(viewer, packet);
            }
        });
    }

    private void beginFall(Entry entry) {
        if (!settings.presentation().gravity()) {
            return;
        }
        int entityId = entry.entityId.get();
        if (entityId <= 0) {
            return;
        }
        SpawnPoint point = entry.fake.location();
        World world = Bukkit.getWorld(point.world());
        if (world == null) {
            return;
        }
        Location probe = new Location(world, entry.x, entry.y, entry.z);
        try {
            scheduler.runAtLocation(world, probe, () -> {
                if (entries.get(NameRules.key(entry.fake.identity().name())) != entry
                        || entry.entityId.get() != entityId) {
                    return;
                }
                if (!settings.presentation().gravity()
                        || !world.isChunkLoaded(probe.getBlockX() >> 4, probe.getBlockZ() >> 4)) {
                    return;
                }
                int groundY = world.getHighestBlockYAt(probe.getBlockX(), probe.getBlockZ(),
                        HeightMap.MOTION_BLOCKING_NO_LEAVES);
                double targetY = Math.max(world.getMinHeight() + 1.0D, groundY + 1.0D);
                if (entry.y <= targetY) {
                    falling.remove(entry);
                    return;
                }
                entry.fallTargetY = targetY;
                entry.fallVelocity = 0.0D;
                falling.add(entry);
                if (!settings.presentation().gravity()
                        || entries.get(NameRules.key(entry.fake.identity().name())) != entry) {
                    falling.remove(entry);
                }
            });
        } catch (RuntimeException ignored) {
            // Scheduler unavailable during shutdown.
        }
    }

    private void tickGravity() {
        if (!settings.presentation().gravity() || falling.isEmpty()) {
            return;
        }
        for (Entry entry : falling) {
            int entityId = entry.entityId.get();
            if (entityId <= 0) {
                falling.remove(entry);
                continue;
            }
            double velocity = Math.min(4.0D, entry.fallVelocity + 0.16D);
            double nextY = entry.y - velocity;
            if (nextY <= entry.fallTargetY) {
                nextY = entry.fallTargetY;
                falling.remove(entry);
            } else {
                entry.fallVelocity = velocity;
            }
            entry.y = nextY;
            if (entry.viewers.isEmpty()) {
                continue;
            }
            Location location = fakeLocation(entry);
            if (location == null) {
                falling.remove(entry);
                continue;
            }
            Object packet = packets.teleportEntity(entityId, location);
            for (UUID viewerId : List.copyOf(entry.viewers)) {
                Player viewer = Bukkit.getPlayer(viewerId);
                if (viewer != null) {
                    scheduleEntitySend(viewer, packet);
                }
            }
        }
    }

    private Location fakeLocation(Entry entry) {
        SpawnPoint point = entry.fake.location();
        World world = Bukkit.getWorld(point.world());
        if (world == null) {
            return null;
        }
        return new Location(world, entry.x, entry.y, entry.z, entry.yaw, entry.pitch);
    }

    private void warn(String action, RuntimeException exception) {
        plugin.getLogger().warning("Unable to " + action + ": " + exception.getClass().getSimpleName()
                + (exception.getMessage() == null ? "" : ": " + exception.getMessage()));
    }

    public JoinQuitCompatibility joinQuit() {
        return joinQuit;
    }

    public PingManager pings() {
        return pings;
    }

    private static final class Entry {
        private final ActiveFakePlayer fake;
        private final AtomicInteger entityId = new AtomicInteger(-1);
        private final Set<UUID> viewers = ConcurrentHashMap.newKeySet();
        private volatile SkinData skin;
        private volatile int latency;
        private volatile double x;
        private volatile double y;
        private volatile double z;
        private volatile float yaw;
        private volatile float pitch;
        private volatile double fallVelocity;
        private volatile double fallTargetY;

        private Entry(ActiveFakePlayer fake, SkinData skin) {
            this.fake = fake;
            this.skin = skin;
            SpawnPoint point = fake.location();
            this.x = point.x();
            this.y = point.y();
            this.z = point.z();
            this.yaw = point.yaw();
            this.pitch = point.pitch();
        }
    }
}
