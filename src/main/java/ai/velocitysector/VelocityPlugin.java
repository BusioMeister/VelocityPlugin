package ai.velocitysector;

import ai.aisector.shared.RedisChannels;
import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.math.BigDecimal;
import java.nio.file.Path;

@Plugin(id = "velocitysector", name = "VelocitySector", version = "2.0.0", description = "Plugin zarządzający przenoszeniem graczy między sektorami")
public class VelocityPlugin {
    private static final int MAX_REDIS_MESSAGE_CHARS = 1_048_576;

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDirectory;

    private RedisManager redisManager;
    private MongoDBManager mongoDBManager;
    private PlayerSectorPersistence playerSectorPersistence;
    private OnlinePlayersListener onlinePlayersListener;
    private MaintenanceManager maintenanceManager;
    private WhitelistCommand whitelistCommand;
    private ScheduledTask globalPlayerPublisherTask;
    private SectorStatistics sectorStatistics;
    private volatile boolean shuttingDown;

    private final Map<java.util.UUID, PendingTpaRequest> tpaRequests = new ConcurrentHashMap<>();
    private final Map<String, String> lastMessagerMap = new ConcurrentHashMap<>();

    @Inject
    public VelocityPlugin(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        logger.info("VelocitySector Plugin został uruchomiony!");
        try {
            Messages.initialize(dataDirectory);
        } catch (java.io.IOException error) {
            logger.warn("Could not load messages.properties; defaults remain active", error);
        }
        ServerListMotd motd = new ServerListMotd(dataDirectory, logger);
        proxy.getEventManager().register(this, motd);
        if (Boolean.getBoolean("aisector.localOfflineSkins")) {
            proxy.getEventManager().register(this, new LocalOfflineSkins(proxy));
            logger.info("Local offline skin lookup enabled (loopback only).");
        }
        proxy.getCommandManager().register(proxy.getCommandManager().metaBuilder("motd").plugin(this).build(), motd);
        onlinePlayersListener = new OnlinePlayersListener();
        try {
            sectorStatistics = new SectorStatistics(dataDirectory, proxy, onlinePlayersListener, logger);
        } catch (java.io.IOException | java.security.cert.CertificateException | RuntimeException error) {
            logger.error("Could not configure sector telemetry; VelocitySector will not start", error);
            return;
        }
        boolean redisEnabled = Boolean.parseBoolean(System.getProperty("aisector.redis.enabled", "true"));
        if (!redisEnabled && sectorStatistics.readsRedis()) throw new IllegalStateException("Running without Redis requires Netty mode");
        String redisHost = System.getProperty("aisector.redis.host",
                System.getenv().getOrDefault("AISECTOR_REDIS_HOST", "127.0.0.1"));
        int redisPort = Integer.parseInt(System.getProperty("aisector.redis.port",
                System.getenv().getOrDefault("AISECTOR_REDIS_PORT", "6379")));
        String redisPassword = System.getProperty("aisector.redis.password",
                System.getenv().getOrDefault("AISECTOR_REDIS_PASSWORD", ""));
        if (redisEnabled) redisManager = new RedisManager(redisHost, redisPort, redisPassword,
                message -> logger.warn("{}", message));
        if (sectorStatistics.readsRedis()) redisManager.subscribe(new redis.clients.jedis.JedisPubSub() {
            @Override public void onMessage(String channel, String request) {
                if (!Messages.RELOAD_CHANNEL.equals(channel) || request == null || request.length() != 36) return;
                try {
                    java.util.UUID.fromString(request);
                    Messages.reload();
                } catch (IllegalArgumentException | java.io.IOException error) {
                    logger.warn("Could not apply network message reload", error);
                }
            }
        }, Messages.RELOAD_CHANNEL);
        String mongoUri = System.getProperty("aisector.mongodb.uri",
                System.getenv().getOrDefault("AISECTOR_MONGODB_URI", "mongodb://127.0.0.1:27017"));
        String mongoDatabase = System.getProperty("aisector.mongodb.database",
                System.getenv().getOrDefault("AISECTOR_MONGODB_DATABASE", "users"));
        mongoDBManager = new MongoDBManager(mongoUri, mongoDatabase);
        boolean mongoBans = Boolean.parseBoolean(System.getProperty("aisector.moderation.mongo",
                System.getenv().getOrDefault("AISECTOR_MODERATION_MONGO", "false")));
        if (mongoBans && sectorStatistics.readsRedis()) throw new IllegalStateException("Mongo bans require sector Netty mode");
        var bans = mongoBans ? new ai.aisector.shared.database.NetworkBans(mongoDBManager) : null;
        boolean mongoMaintenance = Boolean.getBoolean("aisector.maintenance.mongo");
        var maintenanceStore = new MaintenanceStore(redisManager,
                mongoMaintenance ? new ai.aisector.shared.database.MaintenanceAccess(mongoDBManager) : null);
        String lockedSpawn = System.getProperty("aisector.locked-spawn",
                System.getenv().getOrDefault("AISECTOR_LOCKED_SPAWN", ""));
        if (!lockedSpawn.isEmpty() && !PlayerSectorPersistence.isValidSectorName(lockedSpawn))
            throw new IllegalArgumentException("Invalid aisector.locked-spawn name");
        SpawnExitGate spawnExitGate = new SpawnExitGate(lockedSpawn, !redisEnabled);
        playerSectorPersistence = new PlayerSectorPersistence(mongoDBManager, lockedSpawn.isEmpty() ? "Sector1" : lockedSpawn);
        boolean mongoSeams = Boolean.getBoolean("aisector.transfer.mongo-seams");
        if (mongoSeams && (sectorStatistics.readsRedis() || !"Spawn".equals(lockedSpawn)))
            throw new IllegalStateException("Mongo seams require Netty mode and the locked Spawn layout");
        if (!redisEnabled && (!mongoBans || !mongoMaintenance || !mongoSeams))
            throw new IllegalStateException("Running without Redis requires Mongo moderation, maintenance and durable transfers");
        var durableSeams = mongoSeams ? new DurableSeamRouter(proxy, new ai.aisector.shared.database.SectorTransfers(mongoDBManager),
                sectorStatistics, playerSectorPersistence, spawnExitGate, logger) : null;
        if (sectorStatistics.readsRedis()) redisManager.psubscribe(onlinePlayersListener, RedisChannels.ONLINE_PLAYERS_PATTERN);

        CommandMeta meta = proxy.getCommandManager()
                .metaBuilder("vwhitelist")
                .plugin(this)
                .aliases("vw", "whitelist")
                .build();
        whitelistCommand = new WhitelistCommand(proxy, this, maintenanceStore, mongoDBManager);
        proxy.getCommandManager().register(meta, whitelistCommand);

        NetworkListener networkListener = new NetworkListener(proxy, redisManager, mongoDBManager, tpaRequests,
                onlinePlayersListener, logger, spawnExitGate, sectorStatistics, durableSeams) {};
        var plannedShutdown = new PlannedShutdown(this, proxy, redisManager, logger, sectorStatistics);
        sectorStatistics.routeQueries((sector, query) -> {
            if (query.kind() == ai.aisector.shared.net.SectorQuery.Kind.TRANSFER_SESSION
                    || query.kind() == ai.aisector.shared.net.SectorQuery.Kind.DURABLE_SEAM
                    || query.kind() == ai.aisector.shared.net.SectorQuery.Kind.DURABLE_RETURN) {
                if (durableSeams == null || shuttingDown)
                    throw new IllegalStateException("Durable seams are unavailable");
                if (query.kind() == ai.aisector.shared.net.SectorQuery.Kind.TRANSFER_SESSION)
                    return java.util.concurrent.CompletableFuture.completedFuture(
                            durableSeams.sourceSession(sector, java.util.UUID.fromString(query.argument())));
                var request = ai.aisector.shared.net.SectorTransferRequest.parse(query.argument());
                return query.kind() == ai.aisector.shared.net.SectorQuery.Kind.DURABLE_RETURN
                        ? durableSeams.returnToSpawn(sector, request)
                        : durableSeams.dispatch(sector, request);
            }
            if (query.kind() == ai.aisector.shared.net.SectorQuery.Kind.SECTOR_TRANSFER) {
                if (sectorStatistics.readsRedis() || shuttingDown)
                    throw new IllegalStateException("Netty sector transfer unavailable");
                return networkListener.handleNettyTransfer(sector, query.argument());
            }
            if (query.kind() == ai.aisector.shared.net.SectorQuery.Kind.ADMIN_TP_REQUEST) {
                if (sectorStatistics.readsRedis() || shuttingDown)
                    throw new IllegalStateException("Netty admin teleport unavailable");
                return networkListener.handleNettyAdminTeleportRequest(sector, query.argument());
            }
            if (query.kind() == ai.aisector.shared.net.SectorQuery.Kind.SHUTDOWN_ACK)
                return java.util.concurrent.CompletableFuture.completedFuture(plannedShutdown.acceptCheckpointAck(sector, query.argument()));
            if (query.kind() == ai.aisector.shared.net.SectorQuery.Kind.MAINTENANCE) {
                if (sectorStatistics.readsRedis()) throw new IllegalStateException("Netty maintenance control disabled");
                handleMaintenance(query.argument());
                return java.util.concurrent.CompletableFuture.completedFuture("1");
            }
            if (query.kind() == ai.aisector.shared.net.SectorQuery.Kind.MODERATION) {
                if (sectorStatistics.readsRedis() || shuttingDown)
                    throw new IllegalStateException("Netty moderation unavailable");
                var payload = com.google.gson.JsonParser.parseString(query.argument()).getAsJsonObject();
                var announcement = moderationAnnouncement(payload.getAsJsonObject("broadcast"));
                var kick = payload.has("kick") ? moderationKick(payload.getAsJsonObject("kick")) : null;
                announceModeration(announcement);
                if (kick != null) disconnectModerationTarget(kick);
                return java.util.concurrent.CompletableFuture.completedFuture("ok");
            }
            String result = networkListener.handleQuery(sector, query);
            if (query.kind() == ai.aisector.shared.net.SectorQuery.Kind.RELOAD_MESSAGES) {
                scheduleProxyTask(() -> {
                    try {
                        Messages.reload();
                    } catch (java.io.IOException error) {
                        logger.warn("Could not reload proxy messages", error);
                    }
                });
            }
            return java.util.concurrent.CompletableFuture.completedFuture(result);
        });
        if (redisEnabled) redisManager.subscribe(
                networkListener,
                 RedisChannels.LEGACY_TP_REQUEST,
                 RedisChannels.INVSEE_REQUEST, RedisChannels.BAN_BROADCAST,
                 RedisChannels.BAN_KICK, RedisChannels.PACKET
        );
        if (sectorStatistics.readsRedis()) redisManager.subscribe(new redis.clients.jedis.JedisPubSub() {
            @Override public void onMessage(String channel, String message) { networkListener.onMessage(channel, message); }
        }, RedisChannels.SECTOR_STATS, RedisChannels.GUI_DATA_REQUEST, RedisChannels.SECTOR_REQUEST,
                RedisChannels.SECTOR_TRANSFER, RedisChannels.TPA_REQUEST, RedisChannels.TPA_ACCEPT,
                RedisChannels.ADMIN_TP_REQUEST, RedisChannels.ADMIN_LOCATION_RESPONSE,
                RedisChannels.SUMMON_REQUEST, RedisChannels.SEND_REQUEST, RedisChannels.SAVE_PLAYER_DATA_ACK);


        proxy.getChannelRegistrar().register(VelocityGlobalChat.CHANNEL);
        proxy.getChannelRegistrar().register(CombatGate.CHANNEL);
        proxy.getEventManager().register(this, new CombatGate());
        proxy.getChannelRegistrar().register(FixedTabLayout.CHANNEL);
        proxy.getEventManager().register(this, new FixedTabLayout());
        proxy.getEventManager().register(this, spawnExitGate);
        proxy.getEventManager().register(this,
                new PlayerDisconnectListener(playerSectorPersistence, logger, tpaRequests, networkListener));
        if (durableSeams != null) {
            proxy.getEventManager().register(this, durableSeams);
            logger.info("Mongo seam transfers enabled for GameWest and GameEast.");
        }
        proxy.getEventManager().register(this, durableSeams == null
                ? new PlayerJoinVelocityListener(this, playerSectorPersistence, proxy, logger)
                : new PlayerJoinVelocityListener(durableSeams::initialRoute, proxy, logger));
        proxy.getEventManager().register(this, new VelocityGlobalChat(proxy, logger));
        proxy.getEventManager().register(this, plannedShutdown);
        proxy.getCommandManager().register(proxy.getCommandManager().metaBuilder("redeploy-stop").plugin(this).build(), plannedShutdown);
        logger.info("Planned shutdown checkpoints enabled.");
        proxy.getEventManager().register(this, new TabCompleteListener(onlinePlayersListener));
        proxy.getEventManager().register(this, new BanLoginListener(redisManager, logger, bans));
        proxy.getEventManager().register(this, new MaintenanceLoginListener(maintenanceStore, logger));


        maintenanceManager = new MaintenanceManager(this, redisManager, proxy, logger, maintenanceStore,
                sectorStatistics.readsRedis());

        // 4) Publikacja globalnej listy graczy (jak dotąd)
        globalPlayerPublisherTask = proxy.getScheduler()
                .buildTask(this, new GlobalPlayerListPublisher(redisManager, onlinePlayersListener, logger, sectorStatistics))
                .repeat(3L, TimeUnit.SECONDS)
                .schedule();

        // 5) Subskrypcja sterowania przerwą techniczną
        if (sectorStatistics.readsRedis()) redisManager.subscribe(new redis.clients.jedis.JedisPubSub() {
            @Override public void onMessage(String channel, String message) {
                if (!RedisChannels.MAINTENANCE_TOGGLE.equals(channel)) return;
                if (message == null || message.length() > MAX_REDIS_MESSAGE_CHARS) {
                    logger.warn("Ignoring empty or oversized maintenance toggle message");
                    return;
                }
                try {
                    handleMaintenance(message);
                } catch (RuntimeException exception) {
                    logger.warn("Ignoring malformed maintenance toggle message: {}", exception.getMessage());
                }
            }
        }, RedisChannels.MAINTENANCE_TOGGLE);

        // Mongo moderation sends its effects through the Netty proxy request.
        if (!mongoBans) redisManager.subscribe(new redis.clients.jedis.JedisPubSub() {
            @Override public void onMessage(String channel, String message) {
                if (message == null || message.length() > MAX_REDIS_MESSAGE_CHARS) {
                    logger.warn("Ignoring empty or oversized ban control message on {}", channel);
                    return;
                }
                try {
                    var data = com.google.gson.JsonParser.parseString(message).getAsJsonObject();
                    if (RedisChannels.BAN_BROADCAST.equals(channel)) announceModeration(moderationAnnouncement(data));
                    else if (RedisChannels.BAN_KICK.equals(channel)) disconnectModerationTarget(moderationKick(data));
                } catch (RuntimeException exception) {
                    logger.warn("Ignoring malformed ban message on channel {}: {}", channel, exception.getMessage());
                }
            }
        }, RedisChannels.BAN_BROADCAST, RedisChannels.BAN_KICK);

        logger.info("Uruchomiono cykliczne wysyłanie globalnej listy graczy.");
    }

    private void handleMaintenance(String message) {
        var manager = maintenanceManager;
        if (manager == null || shuttingDown) throw new IllegalStateException("Maintenance is unavailable");
        var json = com.google.gson.JsonParser.parseString(message).getAsJsonObject();
        String action = boundedString(json, "action", null, 3);
        String by = boundedString(json, "by", "Konsola", 64);
        int seconds = boundedInteger(json, "countdown", 30, 0, 300);
        if ("on".equals(action)) {
            manager.startCountdown(by, seconds);
        } else if ("off".equals(action) && (!json.has("countdown") || seconds == 0)) {
            manager.disableMaintenance().whenComplete((disabled, error) -> {
                if (error != null) logger.warn("Could not disable maintenance", error);
                if (Boolean.TRUE.equals(disabled) && !shuttingDown) {
                    scheduleProxyTask(() -> {
                        if (manager.isMaintenanceEnabled()) return;
                        proxy.getAllPlayers().forEach(player -> player.sendMessage(Component.text(
                                Messages.text("velocity-plugin.przerwa-techniczna-zakonczona-whitelista-wylaczona"))));
                    });
                }
            });
        } else throw new IllegalArgumentException("Invalid maintenance action");
    }

    private record ModerationKick(java.util.UUID player, String message) {}

    private static ModerationKick moderationKick(com.google.gson.JsonObject data) {
        return new ModerationKick(java.util.UUID.fromString(boundedString(data, "uuid", null, 36)),
                boundedString(data, "message", null, 512));
    }

    private static String moderationAnnouncement(com.google.gson.JsonObject data) {
        String type = boundedString(data, "type", null, 16);
        String name = boundedString(data, "name", null, 64);
        String by = boundedString(data, "by", null, 64);
        String reason = boundedString(data, "reason", null, 256);
        if ("kick".equals(type)) return Messages.text("moderation.kick", name, reason, by);
        if (!"user".equals(type) && !"ip".equals(type)) throw new IllegalArgumentException("type");
        if (!data.has("perm") || !data.get("perm").isJsonPrimitive() || !data.getAsJsonPrimitive("perm").isBoolean())
            throw new IllegalArgumentException("perm");
        long minutes = boundedLong(data, "minutes", 0, 0, Long.MAX_VALUE);
        String time = data.get("perm").getAsBoolean() ? Messages.text("moderation.permanent") : Messages.text("moderation.minutes", minutes);
        return Messages.text(type.equals("ip") ? "moderation.ban-ip" : "moderation.ban", name, time, reason, by);
    }

    private void announceModeration(String text) {
        if (!shuttingDown) proxy.getAllPlayers().forEach(player -> player.sendMessage(Component.text(text)));
    }

    private void disconnectModerationTarget(ModerationKick kick) {
        if (!shuttingDown) proxy.getPlayer(kick.player).ifPresent(player -> player.disconnect(Component.text(kick.message)));
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        shuttingDown = true;
        if (globalPlayerPublisherTask != null) {
            globalPlayerPublisherTask.cancel();
            globalPlayerPublisherTask = null;
        }
        if (whitelistCommand != null) whitelistCommand.close();
        if (sectorStatistics != null) sectorStatistics.close();
        if (maintenanceManager != null) {
            maintenanceManager.close();
            maintenanceManager = null;
        }
        if (redisManager != null) {
            redisManager.close();
            logger.info("Zamknięto połączenie z Redis.");
        }
        if (mongoDBManager != null) {
            mongoDBManager.close();
            logger.info("Zamknięto połączenie z MongoDB.");
        }
    }

    public Map<String, String> getLastMessagerMap() { return lastMessagerMap; }
    public Map<java.util.UUID, PendingTpaRequest> getTpaRequests() { return tpaRequests; }

    private void scheduleProxyTask(Runnable task) {
        if (shuttingDown) return;
        try {
            proxy.getScheduler().buildTask(this, task).schedule();
        } catch (RuntimeException ignoredShutdown) {
            logger.debug("Skipping proxy task during shutdown");
        }
    }

    private static String boundedString(com.google.gson.JsonObject json, String field, String fallback, int max) {
        if (!json.has(field)) return fallback;
        if (!json.get(field).isJsonPrimitive() || !json.getAsJsonPrimitive(field).isString())
            throw new IllegalArgumentException(field);
        String value = json.get(field).getAsString();
        if (value.isBlank() || value.length() > max) throw new IllegalArgumentException(field);
        return value;
    }

    private static int boundedInteger(com.google.gson.JsonObject json, String field, int fallback, int min, int max) {
        long value = boundedLong(json, field, fallback, min, max);
        return (int) value;
    }

    private static long boundedLong(com.google.gson.JsonObject json, String field, long fallback, long min, long max) {
        if (!json.has(field)) return fallback;
        if (!json.get(field).isJsonPrimitive() || !json.getAsJsonPrimitive(field).isNumber())
            throw new IllegalArgumentException(field);
        final long value;
        try {
            value = json.get(field).getAsBigDecimal().longValueExact();
        } catch (ArithmeticException | NumberFormatException malformed) {
            throw new IllegalArgumentException(field);
        }
        if (value < min || value > max)
            throw new IllegalArgumentException(field);
        return value;
    }
}
