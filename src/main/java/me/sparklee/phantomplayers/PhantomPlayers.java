package me.sparklee.phantomplayers;

import me.sparklee.phantomplayers.chat.ChatConfigLoader;
import me.sparklee.phantomplayers.chat.ChatManager;
import me.sparklee.phantomplayers.command.PhantomCommand;
import me.sparklee.phantomplayers.config.ConfigLoader;
import me.sparklee.phantomplayers.config.ConfigManager;
import me.sparklee.phantomplayers.config.Settings;
import me.sparklee.phantomplayers.identity.IdentityManager;
import me.sparklee.phantomplayers.integration.PlaceholderIntegration;
import me.sparklee.phantomplayers.integration.PlaceholderStats;
import me.sparklee.phantomplayers.metrics.Metrics;
import me.sparklee.phantomplayers.names.NamePool;
import me.sparklee.phantomplayers.names.NamePoolManager;
import me.sparklee.phantomplayers.platform.CompatibilityException;
import me.sparklee.phantomplayers.platform.NmsLoader;
import me.sparklee.phantomplayers.platform.NmsPackets;
import me.sparklee.phantomplayers.platform.PaperSchedulerService;
import me.sparklee.phantomplayers.platform.PlatformInfo;
import me.sparklee.phantomplayers.population.PopulationRegistry;
import me.sparklee.phantomplayers.population.SpawnService;
import me.sparklee.phantomplayers.presentation.PlayerConnectionListener;
import me.sparklee.phantomplayers.presentation.PresentationManager;
import me.sparklee.phantomplayers.presentation.StatusListener;
import me.sparklee.phantomplayers.skin.SkinService;
import me.sparklee.phantomplayers.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
public final class PhantomPlayers extends JavaPlugin {

    private final Metrics metrics = new Metrics();

    private PlatformInfo platformInfo;
    private ConfigManager configManager;
    private NamePoolManager namePoolManager;
    private IdentityManager identityManager;
    private PopulationRegistry registry;
    private PaperSchedulerService scheduler;
    private NmsPackets packets;
    private SkinService skins;
    private PresentationManager presentation;
    private ChatManager chatManager;
    private SpawnService spawnService;
    private PlaceholderIntegration placeholders;
    private final AtomicBoolean reloading = new AtomicBoolean();
    private volatile boolean stopping;
    private final AtomicBoolean placeholderLogged = new AtomicBoolean();

    @Override
    public void onEnable() {
        if (!getDataFolder().exists() && !getDataFolder().mkdirs()) {
            getLogger().severe("Could not create plugin data directory.");
        }
        saveDefaultConfig();
        saveResourceIfMissing("names.txt");
        saveResourceIfMissing("chat.yml");

        platformInfo = PlatformInfo.detect();
        getLogger().info("Detected " + platformInfo.summary());

        configManager = new ConfigManager(getDataFolder().toPath(), getLogger());
        ConfigLoader.LoadResult configResult = configManager.loadInitial();
        if (configResult.hasErrors()) {
            getLogger().warning("config.yml contained " + configResult.errors().size()
                    + " problem(s); built-in defaults were used for those settings.");
        }

        namePoolManager = new NamePoolManager(getDataFolder().toPath(), getLogger());
        NamePool pool;
        try {
            pool = namePoolManager.load();
        } catch (IOException exception) {
            getLogger().severe("Unable to read names.txt: " + exception.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        if (pool.isEmpty()) {
            getLogger().warning("names.txt contains no usernames; spawnall will have nothing to spawn.");
        }

        identityManager = new IdentityManager(getDataFolder().toPath(), getLogger());
        identityManager.load(pool);
        if (identityManager.isDirty()) {
            try {
                identityManager.saveNow();
            } catch (IOException exception) {
                getLogger().warning("Unable to save players.yml: " + exception.getMessage());
            }
        }

        scheduler = new PaperSchedulerService(this);
        Settings settings = configManager.settings();
        registry = new PopulationRegistry(settings.population().recentNameMemory());

        skins = new SkinService(this, scheduler, metrics);
        skins.apply(settings.profiles());

        try {
            packets = NmsLoader.create(platformInfo, getLogger(),
                    settings.compatibility().allowUntestedAdapters());
        } catch (CompatibilityException exception) {
            getLogger().severe("PhantomPlayers cannot start on this server:");
            getLogger().severe(exception.getMessage());
            skins.close();
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        presentation = new PresentationManager(this, packets, scheduler, skins, settings);
        presentation.start();
        getServer().getPluginManager().registerEvents(new PlayerConnectionListener(presentation), this);
        getServer().getPluginManager().registerEvents(new StatusListener(this::getSettings, registry,
                identityManager), this);

        chatManager = new ChatManager(this, scheduler, registry, metrics);
        ChatConfigLoader.Result chatResult = chatManager.load();
        if (chatResult.hasErrors()) {
            for (String error : chatResult.errors()) {
                getLogger().warning("chat.yml: " + error);
            }
        }
        chatManager.apply(chatResult.config(), settings.chat().broadcastToConsole());

        placeholders = new PlaceholderIntegration(
                getServer().getPluginManager().getPlugin("PlaceholderAPI") != null);
        if (placeholders.available() && placeholders.install(this::placeholderStats, getDescription().getVersion(),
                expansion -> expansion.register()) && placeholderLogged.compareAndSet(false, true)) {
            getLogger().info("PlaceholderAPI expansion \"phantomplayers\" is registered.");
        }

        spawnService = new SpawnService(configManager, registry, identityManager, presentation, skins, scheduler,
                metrics);
        PhantomCommand command = new PhantomCommand(this, spawnService, registry, identityManager);
        PluginCommand pluginCommand = getCommand("fp");
        if (pluginCommand == null) {
            getLogger().severe("Command /fp is missing from plugin.yml; disabling.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        pluginCommand.setExecutor(command);
        pluginCommand.setTabCompleter(command);

        getLogger().info("Enabled with " + pool.size() + " pool names, " + identityManager.size()
                + " stored identities, max population " + settings.population().maxActive()
                + (chatManager.isRunning() ? ", simulated chat on" : ", simulated chat off") + ".");
    }

    @Override
    public void onDisable() {
        stopping = true;
        if (spawnService != null) {
            spawnService.stop();
        }
        if (placeholders != null) {
            placeholders.uninstall();
        }
        if (chatManager != null) {
            chatManager.stop();
        }
        if (presentation != null) {
            presentation.stop();
        }
        if (registry != null) {
            registry.removeAll();
        }
        if (identityManager != null && identityManager.isDirty()) {
            try {
                identityManager.saveNow();
            } catch (IOException exception) {
                getLogger().warning("Unable to save players.yml during shutdown: " + exception.getMessage());
            }
        }
        if (skins != null) {
            skins.close();
        }
        getLogger().info("Disabled.");
    }

    public void reloadAll(CommandSender sender) {
        if (!reloading.compareAndSet(false, true)) {
            sender.sendMessage(Text.warn("Reload already in progress."));
            return;
        }
        var reply = spawnService.replyTo(sender);
        var folder = getDataFolder().toPath();
        var logger = getLogger();
        sender.sendMessage(Text.info("Reading configuration..."));
        scheduler.runAsync(() -> {
            try {
                var configResult = configManager.parse();
                var chatResult = chatManager.load();
                if (configResult.hasErrors() || chatResult.hasErrors()) {
                    scheduler.runGlobal(() -> {
                        reloading.set(false);
                        if (!stopping) {
                            configResult.errors().forEach(error -> reply.accept(Text.error(error)));
                            chatResult.errors().forEach(error -> reply.accept(Text.error(error)));
                            reply.accept(Text.error("Reload aborted; no changes were applied."));
                        }
                    });
                    return;
                }
                NamePool pool = namePoolManager.load();
                IdentityManager parsed = new IdentityManager(folder, logger);
                parsed.load(pool);
                if (parsed.isDirty() && !stopping) {
                    parsed.saveNow();
                }
                if (!stopping) {
                    scheduler.runGlobal(() -> {
                        try {
                            if (!stopping) {
                                applyReload(configResult, chatResult, pool, parsed, reply);
                            }
                        } finally {
                            reloading.set(false);
                        }
                    });
                }
            } catch (IOException | RuntimeException exception) {
                reloading.set(false);
                if (!stopping) {
                    scheduler.runGlobal(() -> reply.accept(Text.error("Reload failed: " + exception.getMessage())));
                }
            }
        });
    }

    private void applyReload(ConfigLoader.LoadResult configResult, ChatConfigLoader.Result chatResult,
                             NamePool pool, IdentityManager parsed,
                             java.util.function.Consumer<net.kyori.adventure.text.Component> reply) {
        synchronized (spawnService) {
            spawnService.cancelBatch();
            configManager.apply(configResult.settings());
            identityManager.replaceWith(parsed);
            registry.snapshot().forEach(fake -> identityManager.ensure(fake.identity().name()));
        }

        Settings next = configResult.settings();
        registry.setRecentMemory(next.population().recentNameMemory());
        presentation.updateSettings(next);
        skins.apply(next.profiles());
        chatManager.apply(chatResult.config(), next.chat().broadcastToConsole());
        if (placeholders != null && placeholders.available() && placeholders.install(this::placeholderStats,
                getDescription().getVersion(), expansion -> expansion.register())
                && placeholderLogged.compareAndSet(false, true)) {
            getLogger().info("PlaceholderAPI expansion \"phantomplayers\" is registered.");
        }
        presentation.syncAll();

        reply.accept(Text.success("Reloaded configuration, " + pool.size() + " pool names, "
                + identityManager.size() + " identities, and " + chatResult.config().templates().size()
                + " chat templates."));
        if (!chatResult.config().canRun() && chatResult.config().settings().enabled()) {
            reply.accept(Text.warn("Simulated chat is not running because no valid templates are loaded."));
        }
    }

    private void saveResourceIfMissing(String resource) {
        File target = new File(getDataFolder(), resource);
        if (target.exists()) {
            return;
        }
        try {
            saveResource(resource, false);
        } catch (IllegalArgumentException exception) {
            getLogger().warning("Unable to write default " + resource + ": " + exception.getMessage());
        }
    }

    private PlaceholderStats placeholderStats() {
        Settings current = settings();
        int active = registry.activeCount();
        int configured = identityManager.enabledCount();
        return new PlaceholderStats(active, getServer().getOnlinePlayers().size(),
                current.population().maxActive(), configured, active, Math.max(0, configured - active));
    }

    public Settings settings() {
        return configManager.settings();
    }

    public Settings getSettings() {
        return settings();
    }

    public PlatformInfo platformInfo() {
        return platformInfo;
    }

    public NmsPackets packets() {
        return packets;
    }

    public Metrics metrics() {
        return metrics;
    }

    public SkinService skins() {
        return skins;
    }

    public ChatManager chatManager() {
        return chatManager;
    }

    public PopulationRegistry registry() {
        return registry;
    }

    public IdentityManager identities() {
        return identityManager;
    }

    public NamePoolManager namePoolManager() {
        return namePoolManager;
    }

    public ConfigManager configManager() {
        return configManager;
    }

    public SpawnService spawnService() {
        return spawnService;
    }

    public PlaceholderIntegration placeholders() {
        return placeholders;
    }

    public PresentationManager presentation() {
        return presentation;
    }
}
