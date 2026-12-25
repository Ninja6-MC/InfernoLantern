package com.ninja6.infernolantern;

import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.award.CampaignAwardCommand;
import com.ninja6.infernolantern.award.CampaignAwards;
import com.ninja6.infernolantern.prototype.RenderingPrototype;
import com.ninja6.infernolantern.prototype.PrototypeBucketGuard;
import com.ninja6.infernolantern.prototype.PrototypeCellGuard;
import com.ninja6.infernolantern.prototype.PrototypeLedger;
import com.ninja6.infernolantern.prototype.ItemPrototype;
import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.item.PaperItemFreeze;
import com.ninja6.infernolantern.pack.NativeJavaPackDelivery;
import com.ninja6.infernolantern.runtime.NativeCatalogRuntime;
import com.ninja6.infernolantern.runtime.PaperHeldReservationGuard;
import com.ninja6.infernolantern.runtime.PaperNativeGameplay;
import com.ninja6.infernolantern.runtime.PaperPortableStartup;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.NativePortableCustody;
import com.ninja6.infernolantern.repository.RepositoryException.CommitRevoked;
import com.ninja6.infernolantern.scheduling.PaperWorldScheduler;
import com.ninja6.infernolantern.structure.PaperFluidGuard;
import com.ninja6.infernolantern.structure.PaperPistonGuard;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Owns either the feasibility fixtures or the native catalog runtime for this startup. */
public final class InfernoLanternPlugin extends JavaPlugin {
    private static final String RELOAD_PERMISSION = "infernolantern.admin.reload";
    private static final String JAVA_PACK_CONFIG = "native-catalog.java-pack.";

    private RenderingPrototype prototype;
    private ItemPrototype items;
    private OverrideSessions override;
    private CampaignAwardCommand awards;
    private NativeCatalogRuntime nativeCatalog;
    private PaperNativeGameplay gameplay;
    private PaperPortableStartup custodyStartup;
    private CompactSettings compactSettings;
    private PaperHeldReservationGuard nativeHeldGuard;
    private PaperFluidGuard nativeHeldFluids;
    private PaperItemFreeze nativeFreeze;
    private JavaPackConfig javaPackConfig;
    private String javaPackStatus = "disabled";
    private NativeJavaPackDelivery javaPacks;
    private PaperWorldScheduler nativeScheduler;
    private ExecutorService catalogIo;
    private OwnerDispatch catalogDispatch;

    private boolean itemCreationEnabled() { return getConfig().getBoolean("prototype.enabled") && getConfig().getBoolean("prototype.item-lifecycle.enabled"); }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        startRuntime(getConfig().getBoolean("native-catalog.enabled"), this::startAccess,
                this::startNativeCatalog, this::startPrototypes, this::gameplayReady);
    }

    private void startAccess() {
        override = new OverrideSessions();
        override.start(getServer().getOnlinePlayers());
        getServer().getPluginManager().registerEvents(override, this);
        awards = new CampaignAwardCommand(getServer(), override, task -> getServer().getScheduler().runTask(this, task));
    }

    static boolean startRuntime(boolean useNativeCatalog, Runnable startAccess, Consumer<PaperItemFreeze> nativeStartup,
                                BooleanSupplier prototypeStartup, BooleanSupplier gameplayReady) {
        if (useNativeCatalog) {
            startAccess.run();
            nativeStartup.accept(new PaperItemFreeze(gameplayReady));
            return true;
        }
        if (!prototypeStartup.getAsBoolean()) return false;
        startAccess.run();
        return true;
    }

    private void startNativeCatalog(PaperItemFreeze freeze) {
        nativeFreeze = freeze;
        configureJavaPack();
        compactSettings = readCompactSettings();
        var heldGuard = new PaperHeldReservationGuard();
        nativeHeldGuard = heldGuard;
        getServer().getPluginManager().registerEvents(heldGuard, this);
        nativeHeldFluids = new PaperFluidGuard(heldGuard::reserved, cell -> false, heldGuard::reserved);
        getServer().getPluginManager().registerEvents(nativeHeldFluids, this);
        getServer().getPluginManager().registerEvents(new PaperPistonGuard(heldGuard::reserved), this);
        if (compactSettings != null) {
            custodyStartup = new PaperPortableStartup(this, heldGuard, compactSettings.groundPolicy(),
                    compactSettings.portableAwardProvider());
            getServer().getPluginManager().registerEvents(custodyStartup, this);
        }
        Path directory = getDataFolder().toPath();
        var cleanup = installNativePreservation(directory, freeze, listener -> getServer().getPluginManager().registerEvents(listener, this));
        nativeScheduler = new PaperWorldScheduler(this);
        catalogIo = Executors.newSingleThreadExecutor(task -> {
            Thread worker = new Thread(task, "infernolantern-catalog-io");
            worker.setDaemon(true);
            return worker;
        });
        OwnerDispatch dispatch = new OwnerDispatch(task -> {
            if (Bukkit.isPrimaryThread()) task.run();
            else getServer().getScheduler().runTask(this, task);
        });
        catalogDispatch = dispatch;
        if (custodyStartup != null && getServer().getOnlineMode() && compactSettings.protectionProvider().isEmpty()
                && javaPackConfig != null
                && javaPackConfig.combinedProvider() == null && javaPackConfig.overrideUrl() == null && !javaPackConfig.localOverride()) {
            custodyStartup.enableHeldRepair(override, catalog -> nativeCatalog != null && nativeCatalog.matchesHeldRepairCatalog(catalog),
                    this::startHeldRepairPack, (player, models) -> javaPacks == null ? null : javaPacks.readiness(player, models));
        }
        nativeCatalog = new NativeCatalogRuntime(directory, cleanup, catalogIo, nativeScheduler,
                javaPackConfig != null && javaPackConfig.localOverride(),
                cells -> dispatch.check(() -> {
                    boolean published = heldGuard.publish(custodyStartup == null ? cells : custodyStartup.heldRepairCells(cells));
                    if (published) retryStartupFluidTicks();
                    return published;
                }), custodyStartup);
        nativeCatalog.startup().thenAccept(result -> dispatch.check(() -> {
            updateJavaPacks(result);
            if (result != NativeCatalogRuntime.Result.PUBLISHED) {
                if (custodyStartup != null) custodyStartup.close();
                getLogger().warning("Native catalog startup did not publish. Check the catalog and storage status.");
            } else {
                startCompactGameplay();
            }
            return true;
        }));
    }

    private record CompactSettings(Map<String, CampaignAwards.Campaign> campaigns, String protectionProvider,
                                   GroundPolicy groundPolicy, String portableAwardProvider) {}

    /** Empty selects built-in protection only after the operator explicitly chose stock-paper. */
    static String compactProtectionProvider(Object mode, Object provider) {
        if ("stock-paper".equals(mode) && (provider == null || "".equals(provider))) return "";
        if ((mode == null || "named".equals(mode)) && provider instanceof String name
                && name.matches("[A-Za-z0-9_.-]{1,64}")) return name;
        throw new IllegalArgumentException("Choose named protection with a provider or stock-paper without one");
    }

    private CompactSettings readCompactSettings() {
        final String key = "native-catalog.compact-gameplay";
        if (!getConfig().getBoolean(key + ".enabled")) return null;
        try {
            String provider = compactProtectionProvider(getConfig().get(key + ".protection-mode"),
                    getConfig().get(key + ".protection-provider"));
            var configured = getConfig().getConfigurationSection(key + ".campaigns");
            if (javaPackConfig == null || configured == null) {
                throw new IllegalArgumentException("Compact gameplay requires Java pack, protection and campaign settings");
            }
            Map<String, Object> campaignFields = new HashMap<>();
            configured.getValues(false).forEach((id, fields) -> campaignFields.put(id,
                    fields instanceof ConfigurationSection section ? section.getValues(false) : fields));
            var campaigns = CampaignAwards.parse(campaignFields);
            if (campaigns.isEmpty() || campaigns.values().stream()
                    .anyMatch(campaign -> campaign.quantity() > NativePortableCustody.MAX_AWARD_ITEMS)) {
                throw new IllegalArgumentException("Compact gameplay requires campaigns within native award capacity");
            }
            Object policy = getConfig().get(key + ".ground-policy");
            if (policy != null && !(policy instanceof ConfigurationSection))
                throw new IllegalArgumentException("Compact ground policy requires a configuration section");
            var groundPolicy = parseCompactGroundPolicy(policy instanceof ConfigurationSection section
                    ? section.getValues(false) : Map.of());
            Object custody = getConfig().get(key + ".portable-award-provider", "");
            if (!(custody instanceof String name) || !name.isEmpty() && !name.matches("[A-Za-z0-9_.-]{1,64}"))
                throw new IllegalArgumentException("Portable award evidence requires a valid plugin name");
            return new CompactSettings(campaigns, provider, groundPolicy, name);
        } catch (IllegalArgumentException invalid) {
            getLogger().warning("Native compact gameplay configuration rejected. Check Java pack, protection, campaign, ground and portable award evidence settings.");
            return null;
        }
    }

    static GroundPolicy parseCompactGroundPolicy(Map<String, ?> values) {
        if (!Set.of("survives-fire-lava", "despawns").containsAll(values.keySet())
                || values.values().stream().anyMatch(value -> !(value instanceof Boolean)))
            throw new IllegalArgumentException("Compact ground policy requires supported boolean settings");
        return new GroundPolicy(!Boolean.FALSE.equals(values.get("survives-fire-lava")),
                !Boolean.FALSE.equals(values.get("despawns")));
    }

    private void startCompactGameplay() {
        var startup = custodyStartup;
        boolean worldCustody = startup != null && startup.hasWorldCustody();
        boolean heldCustody = worldCustody || startup != null && startup.hasAdditionalCustody();
        if (gameplay != null) return;
        if (startup == null || compactSettings == null || javaPacks == null) {
            rejectCompactStartup(startup, heldCustody);
            return;
        }
        if (!startup.configuredProviderAvailable()) {
            rejectCompactStartup(startup, heldCustody);
            getLogger().warning("The configured portable award evidence provider is unavailable.");
            return;
        }
        if (!startup.hasCustody()) startup.close();
        try {
            gameplay = new PaperNativeGameplay(this, nativeCatalog.owner(), nativeScheduler, override, awards,
                    () -> javaPacks, compactSettings.campaigns(), compactSettings.protectionProvider(),
                    compactSettings.groundPolicy(), catalogIo);
            var dispatch = catalogDispatch;
            var guard = nativeHeldGuard;
            gameplay.start(startup).whenComplete((ready, failure) -> dispatch.check(() -> {
                if (failure == null && Boolean.TRUE.equals(ready)) {
                    startup.close();
                    if (worldCustody && guard.publish(Set.of())) retryStartupFluidTicks();
                } else {
                    rejectCompactStartup(startup, heldCustody);
                    getLogger().warning("Native compact gameplay startup failed.");
                }
                return true;
            }));
        } catch (RuntimeException unavailable) {
            rejectCompactStartup(startup, heldCustody);
            getLogger().warning("Native compact gameplay could not start.");
        }
    }

    private void rejectCompactStartup(PaperPortableStartup startup, boolean heldCustody) {
        var rejected = gameplay;
        gameplay = null;
        try {
            if (heldCustody) holdCompactStartup();
        } finally {
            try {
                if (rejected != null) rejected.close();
            } finally {
                if (startup != null) startup.close();
            }
        }
    }

    private void retryStartupFluidTicks() {
        var fluids = nativeHeldFluids;
        getServer().getScheduler().runTask(this, () -> fluids.retryReleased(getServer()::getWorld));
    }

    private void holdCompactStartup() {
        nativeCatalog.holdWorldCustody();
        updateJavaPacks(NativeCatalogRuntime.Result.UNAVAILABLE);
    }

    private boolean gameplayReady() { return gameplay != null && gameplay.ready(); }

    private void configureJavaPack() {
        javaPackConfig = null;
        javaPackStatus = "disabled";
        if (!getConfig().getBoolean(JAVA_PACK_CONFIG + "direct-java-only")) return;
        try {
            javaPackConfig = parseJavaPackConfig(getConfig().get(JAVA_PACK_CONFIG + "url"),
                    getConfig().get(JAVA_PACK_CONFIG + "mode"), getConfig().get(JAVA_PACK_CONFIG + "override-url"),
                    getConfig().get(JAVA_PACK_CONFIG + "required"), getConfig().get(JAVA_PACK_CONFIG + "local-override"),
                    getConfig().get(JAVA_PACK_CONFIG + "combined-provider"));
            javaPackStatus = "waiting for catalog publication";
        } catch (IllegalArgumentException invalid) {
            javaPackStatus = "configuration rejected";
            getLogger().warning("Java pack delivery configuration rejected. Check the mode, HTTPS URLs, pack flags, and provider.");
        }
    }

    record JavaPackConfig(URI url, URI overrideUrl, boolean required, boolean localOverride, String combinedProvider) {}

    static JavaPackConfig parseJavaPackConfig(Object url, Object mode, Object overrideUrl, Object required,
            Object localOverride, Object combinedProvider) {
        if (required != null && !(required instanceof Boolean)) {
            throw new IllegalArgumentException("Java pack required flag must be a boolean");
        }
        if (localOverride != null && !(localOverride instanceof Boolean)) {
            throw new IllegalArgumentException("Local Java override flag must be a boolean");
        }
        boolean local = Boolean.TRUE.equals(localOverride);
        if ("combined".equals(mode)) {
            if (configured(url) || configured(overrideUrl) || Boolean.TRUE.equals(required) || local
                    || !(combinedProvider instanceof String name) || !name.matches("[A-Za-z0-9_.-]{1,64}")) {
                throw new IllegalArgumentException("Combined Java packs require only an exact external provider name");
            }
            return new JavaPackConfig(null, null, false, false, name);
        }
        if (configured(combinedProvider)) throw new IllegalArgumentException("A combined provider requires combined mode");
        URI override;
        if (mode == null || "default".equals(mode)) {
            if (local || configured(overrideUrl)) {
                throw new IllegalArgumentException("A Java pack override requires stacked mode");
            }
            override = null;
        } else if ("stacked".equals(mode)) {
            override = parseJavaPackUrl(overrideUrl);
        } else {
            throw new IllegalArgumentException("Unsupported bundled Java pack mode");
        }
        URI base = parseJavaPackUrl(url);
        if (base.equals(override)) throw new IllegalArgumentException("Stacked pack URLs must be distinct");
        return new JavaPackConfig(base, override, Boolean.TRUE.equals(required), local, null);
    }

    private static boolean configured(Object value) {
        return value != null && !"".equals(value);
    }

    static URI parseJavaPackUrl(Object raw) {
        if (!(raw instanceof String value)) throw new IllegalArgumentException("Java pack URL must be a string");
        URI url = URI.create(value);
        if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                || url.getUserInfo() != null || url.getFragment() != null || url.getPort() > 65_535) {
            throw new IllegalArgumentException("Invalid HTTPS pack URL");
        }
        return url;
    }

    private boolean startHeldRepairPack(java.util.UUID contributor) {
        if (javaPacks != null || javaPackConfig == null || nativeCatalog == null) return false;
        var pack = nativeCatalog.heldRepairPack(javaPackConfig.url(), javaPackConfig.required());
        if (pack == null) return false;
        javaPacks = new NativeJavaPackDelivery(getServer(), pack,
                (task, delay) -> getServer().getScheduler().runTaskLater(this, task, delay));
        try {
            if (javaPacks.startHeld(listener -> getServer().getPluginManager().registerEvents(listener, this), contributor)) return true;
        } catch (RuntimeException unavailable) {
            getLogger().warning("Held repair Java pack delivery could not start.");
        }
        stopJavaPacks();
        return false;
    }

    private void updateJavaPacks(NativeCatalogRuntime.Result result) {
        if (javaPackConfig == null) return;
        if (result == NativeCatalogRuntime.Result.UNAVAILABLE) {
            javaPackStatus = "catalog unavailable";
            stopJavaPacks();
        } else if (result == NativeCatalogRuntime.Result.PUBLISHED && javaPacks != null) {
            javaPacks.releaseHeld();
        } else if (result == NativeCatalogRuntime.Result.PUBLISHED) {
            String provider = javaPackConfig.combinedProvider();
            var pack = provider == null
                    ? nativeCatalog.javaPack(javaPackConfig.url(), javaPackConfig.overrideUrl(), javaPackConfig.required())
                    : nativeCatalog.javaCombinedPack();
            if (pack == null) {
                javaPackStatus = javaPackConfig.localOverride()
                        ? "local override unavailable or rejected; check the generated archive and restart"
                        : "verified bundled pack plan unavailable";
                return;
            }
            javaPacks = new NativeJavaPackDelivery(getServer(), pack,
                    (task, delay) -> getServer().getScheduler().runTaskLater(this, task, delay), provider);
            try {
                javaPacks.start(listener -> getServer().getPluginManager().registerEvents(listener, this));
            } catch (RuntimeException unavailable) {
                javaPackStatus = "unavailable";
                stopJavaPacks();
                getLogger().warning("Bundled Java pack delivery could not start.");
            }
        }
    }

    private void stopJavaPacks() {
        var delivery = javaPacks;
        javaPacks = null;
        if (delivery != null) {
            try {
                delivery.close();
            } catch (RuntimeException unavailable) {
                getLogger().warning("Bundled Java pack delivery closed with a client removal failure.");
            }
        }
    }

    static PrototypeLedger.CleanupInspection installNativePreservation(Path directory, PaperItemFreeze freeze,
            Consumer<Listener> register) {
        register.accept(freeze);
        var cleanup = PrototypeLedger.inspectCleanup(directory);
        if (!cleanup.cells().isEmpty()) {
            var guard = new PrototypeCellGuard(cleanup.cells()::contains);
            register.accept(guard);
            register.accept(new PrototypeBucketGuard(guard::recorded));
        }
        return cleanup;
    }

    private boolean startPrototypes() {
        double offset = getConfig().getDouble("prototype.visual-y-offset", 0.0);
        if (!Double.isFinite(offset) || Math.abs(offset) > 3) {
            getLogger().severe("prototype.visual-y-offset must be finite and between -3 and 3.");
            getServer().getPluginManager().disablePlugin(this);
            return false;
        }
        try {
            // Recovery runs even when creation is disabled after a previous test.
            prototype = new RenderingPrototype(this);
        } catch (IOException | RuntimeException failure) {
            getLogger().severe("Prototype cleanup manifest could not be loaded. Preserve it and inspect locally before testing.");
            getServer().getPluginManager().disablePlugin(this);
            return false;
        }
        items = new ItemPrototype(this, this::itemCreationEnabled, new GroundPolicy(
                getConfig().getBoolean("prototype.item-lifecycle.survives-fire-lava", true),
                getConfig().getBoolean("prototype.item-lifecycle.despawns", true)));
        return true;
    }

    @Override
    public void onDisable() {
        if (gameplay != null) gameplay.close();
        if (custodyStartup != null) custodyStartup.close();
        if (awards != null) awards.close();
        if (override != null) override.close();
        if (nativeHeldGuard != null) nativeHeldGuard.close();
        if (nativeCatalog != null) nativeCatalog.close();
        if (catalogDispatch != null) catalogDispatch.close();
        stopJavaPacks();
        if (nativeScheduler != null) nativeScheduler.close();
        if (catalogIo != null) catalogIo.shutdown();
        if (nativeFreeze != null) nativeFreeze.close();
        if (items != null) items.close();
        if (prototype != null) prototype.close();
        nativeCatalog = null;
        nativeHeldGuard = null;
        nativeHeldFluids = null;
        catalogDispatch = null;
        nativeScheduler = null;
        catalogIo = null;
        nativeFreeze = null;
        gameplay = null;
        custodyStartup = null;
        items = null;
        prototype = null;
    }

    private void reload(CommandSender sender, String label, String[] args) {
        if (!sender.hasPermission(RELOAD_PERMISSION)) {
            sender.sendMessage("You do not have permission to reload the catalog.");
            return;
        }
        if (args.length != 1) {
            sender.sendMessage("Use /" + label + " reload.");
            return;
        }
        if (nativeCatalog == null) {
            sender.sendMessage("Native catalog mode is disabled. Select it in config.yml and restart.");
            return;
        }
        if (compactSettings != null && !gameplayReady()) {
            sender.sendMessage("Native gameplay is unavailable. Check startup status before reloading.");
            return;
        }
        CommitPermit authority = new CommitPermit();
        if (sender instanceof Player player) {
            var session = override.capture(player);
            if (session == null) {
                sender.sendMessage("The player session is unavailable.");
                return;
            }
            authority = session.connectionPermit();
        }
        CommitPermit request = authority;
        OwnerDispatch dispatch = catalogDispatch;
        nativeCatalog.reload(request, () -> dispatch.check(() -> authorizedReload(sender, request)))
                .thenAccept(result -> dispatch.check(() -> {
                    updateJavaPacks(result);
                    if (result == NativeCatalogRuntime.Result.PUBLISHED && gameplayReady()) gameplay.catalogChanged();
                    if (authorizedReload(sender, request)) sender.sendMessage(switch (result) {
                        case PUBLISHED -> gameplayReady() ? "Catalog published." : "Catalog published. Native gameplay remains unavailable.";
                        case REJECTED -> "Catalog reload rejected. Check the file and current permissions.";
                        case UNAVAILABLE -> "Native catalog runtime is unavailable.";
                        case BUSY -> "Native catalog startup or reload is in progress.";
                    });
                    return true;
                }));
    }

    private static boolean authorizedReload(CommandSender sender, CommitPermit authority) {
        try {
            authority.requireValid();
            return sender.hasPermission(RELOAD_PERMISSION);
        } catch (CommitRevoked revoked) {
            return false;
        }
    }

    /** Catalog callbacks never depend on a loaded world or survive the owner lifetime. */
    private static final class OwnerDispatch implements AutoCloseable {
        private final Consumer<Runnable> schedule;
        private final Set<CompletableFuture<Boolean>> pending = ConcurrentHashMap.newKeySet();
        private volatile boolean closed;

        private OwnerDispatch(Consumer<Runnable> schedule) { this.schedule = schedule; }

        private CompletableFuture<Boolean> check(BooleanSupplier action) {
            var result = new CompletableFuture<Boolean>();
            pending.add(result);
            result.whenComplete((allowed, failure) -> pending.remove(result));
            if (closed) {
                result.complete(false);
                return result;
            }
            try {
                schedule.accept(() -> {
                    if (result.isDone()) return;
                    try {
                        result.complete(!closed && action.getAsBoolean());
                    } catch (RuntimeException failure) {
                        result.completeExceptionally(failure);
                    }
                });
            } catch (RuntimeException unavailable) {
                result.complete(false);
            }
            return result;
        }

        @Override
        public void close() {
            closed = true;
            pending.forEach(future -> future.complete(false));
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String action = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        switch (action) {
            case "help" -> {
                sender.sendMessage("/" + label + " help");
                if (sender.hasPermission("infernolantern.admin.status")) sender.sendMessage("/" + label + " status");
                if (sender.hasPermission(RELOAD_PERMISSION)) sender.sendMessage("/" + label + " reload");
                override.help(sender, label);
                awards.help(sender, label);
                if (prototype != null && sender.isOp() && getConfig().getBoolean("prototype.enabled")) sender.sendMessage("/" + label + " prototype [place|remove|cleanup] - disposable rendering fixtures");
                if (items != null && sender.isOp() && itemCreationEnabled()) sender.sendMessage("/" + label + " prototype item - one disposable item in an empty selected slot");
            }
            case "status" -> {
                if (!sender.hasPermission("infernolantern.admin.status")) sender.sendMessage("You do not have permission to inspect status.");
                else if (nativeCatalog != null) sender.sendMessage("Native runtime: " + nativeCatalog.status(gameplayReady())
                        + ". Java pack delivery: " + (javaPacks == null ? javaPackStatus : javaPacks.status()) + ".");
                else sender.sendMessage("Rendering prototype: " + (getConfig().getBoolean("prototype.enabled") ? "enabled" : "disabled")
                        + "; active fixtures=" + prototype.count() + "; cleanup cells=" + prototype.pendingCleanupCells() + prototype.combatStatus() + ". Runtime feasibility evidence pending. Item prototype: " + items.status() + ".");
            }
            case "reload" -> reload(sender, label, args);
            case "override" -> override.command(sender, label, args);
            case "award" -> awards.command(sender, label, args);
            case "prototype" -> {
                if (prototype == null) sender.sendMessage("Prototype fixtures are unavailable in native catalog mode.");
                else if (!(sender instanceof Player player)) sender.sendMessage("Prototype fixtures require a player session.");
                else if (args.length >= 2 && args[1].equalsIgnoreCase("item")) {
                    if (args.length != 2) player.sendMessage("Use /" + label + " prototype item with an empty selected hotbar slot.");
                    else items.command(player);
                } else prototype.command(player, Arrays.copyOfRange(args, 1, args.length));
            }
            default -> sender.sendMessage("Unknown action. Use /" + label + " help.");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            var actions = new java.util.ArrayList<>(List.of("help"));
            if (sender.hasPermission("infernolantern.admin.status")) actions.add("status");
            if (sender.hasPermission(RELOAD_PERMISSION)) actions.add("reload");
            if (override.available(sender)) actions.add("override");
            if (awards.available(sender)) actions.add("award");
            if (prototype != null && sender.isOp() && getConfig().getBoolean("prototype.enabled")) actions.add("prototype");
            return actions.stream().filter(action -> action.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("override")) return override.complete(sender, args[1]);
        if (args.length == 2 && args[0].equalsIgnoreCase("prototype") && prototype != null && sender.isOp() && getConfig().getBoolean("prototype.enabled"))
            return (itemCreationEnabled() ? List.of("place", "remove", "cleanup", "item") : List.of("place", "remove", "cleanup")).stream().filter(action -> action.startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
        return List.of();
    }
}
