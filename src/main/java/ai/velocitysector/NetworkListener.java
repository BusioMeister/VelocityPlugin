package ai.velocitysector;

import ai.velocitysector.redis.packet.*;
import ai.aisector.shared.RedisChannels;
import ai.aisector.shared.net.SectorQuery;
import ai.aisector.shared.net.SectorTransferRequest;
import ai.aisector.shared.PacketEnvelope;
import ai.aisector.shared.packet.*;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bson.Document;
import org.slf4j.Logger;
import redis.clients.jedis.JedisPubSub;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public abstract class NetworkListener extends JedisPubSub {

    private final ProxyServer proxy;
    private final RedisManager redisManager;
    private final OnlinePlayersListener onlinePlayersListener;
    private final MongoDBManager mongoDBManager;
    private final Map<UUID, PendingTpaRequest> tpaRequests;
    private final Logger logger;
    private final SpawnExitGate spawnExitGate;

    private final Gson gson = new Gson();
    private final SectorStatistics sectorStats;
    private final DurableSeamRouter durableTransfers;
    private final Map<String, PendingTransfer> pendingTransfers = new ConcurrentHashMap<>();
    private final Map<UUID, String> pendingTransferByPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, AdminLookup> adminLookups = new ConcurrentHashMap<>();
    private final AsyncKeyedSequencer<UUID> transferRequestSequencer = new AsyncKeyedSequencer<>();
    private static final String DELETE_PENDING_TARGET_SCRIPT = "if redis.call('get', KEYS[1]) == ARGV[1] "
            + "then local deleted = 0; "
            + "if redis.call('get', KEYS[2]) == ARGV[2] then deleted = redis.call('del', KEYS[2]); end; "
            + "redis.call('del', KEYS[1]); return deleted; else return 0 end";
    private static final String STORE_PENDING_TARGET_SCRIPT = "if redis.call('exists', KEYS[3], KEYS[4], KEYS[5]) ~= 0 "
            + "then return 0 end; redis.call('setex', KEYS[1], ARGV[1], ARGV[2]); "
            + "redis.call('setex', KEYS[2], ARGV[1], ARGV[3]); return 1";
    private static final String PUBLISH_SAVE_REQUEST_SCRIPT = "redis.call('setex', KEYS[1], ARGV[1], ARGV[2]); "
            + "if ARGV[5] == 'netty' then return 1; end; "
            + "local subscribers = redis.call('publish', ARGV[3], ARGV[4]); "
            + "if subscribers == 0 and redis.call('get', KEYS[1]) == ARGV[2] then "
            + "redis.call('del', KEYS[1]); end; return subscribers";
    private static final String CLEAR_SAVE_REQUEST_SCRIPT = "if redis.call('get', KEYS[1]) == ARGV[1] "
            + "then return redis.call('del', KEYS[1]); end; return 0";
    private static final String ABORT_TRANSFER_SAVE_SCRIPT =
            "if redis.call('get', KEYS[1]) == ARGV[1] then redis.call('del', KEYS[1]); end; "
            + "local snapshot = redis.call('get', KEYS[3]); "
            + "if not snapshot or redis.call('get', KEYS[2]) ~= ARGV[1] .. ':' .. snapshot then return 0; end; "
             + "redis.call('del', KEYS[2], KEYS[3]); "
             + "if ARGV[4] == 'netty' then return 1; end; return redis.call('publish', ARGV[2], ARGV[3])";
    private static final String CLAIM_SECTOR_TRANSFER_SCRIPT =
            "local raw = redis.call('get', KEYS[1]); if not raw then return 0 end; "
             + "local t = cjson.decode(raw); "
             + "if t.id ~= ARGV[1] or t.state ~= 'pending' or string.lower(t.source) ~= string.lower(ARGV[2]) "
             + "or string.lower(t.destination) ~= string.lower(ARGV[3]) then return 0 end; "
             + "if ARGV[4] == 'netty' then "
             + "if t.transport ~= 'netty' or t.exit ~= ARGV[5] then return 0 end; "
             + "elseif t.transport == 'netty' then return 0 end; "
            + "t.state = 'claimed'; redis.call('set', KEYS[1], cjson.encode(t), 'KEEPTTL'); return 1";
    private static final String FINISH_SECTOR_TRANSFER_SCRIPT =
            "local raw = redis.call('get', KEYS[1]); if not raw then return 0 end; "
            + "local t = cjson.decode(raw); if t.id ~= ARGV[1] or t.state ~= 'claimed' then return 0 end; "
            + "if ARGV[2] == 'abort' then "
            + "for key, value in pairs(t.entries) do "
            + "if redis.call('get', key) == value then redis.call('del', key); end; end; "
             + "if ARGV[5] ~= 'netty' then redis.call('publish', ARGV[3], ARGV[4]); end; end; "
             + "return redis.call('del', KEYS[1])";

    private record PendingTransfer(Player player, RegisteredServer destination,
                                   String requesterName, String completionMessage,
                                   String cleanupKey, String cleanupValue, String cleanupTokenKey,
                                   String cleanupToken, String adminPurpose, ServerConnection saveSource) {
        PendingTransfer(Player player, RegisteredServer destination, String requesterName, String completionMessage,
                        String cleanupKey, String cleanupValue, String cleanupTokenKey, String cleanupToken) {
            this(player, destination, requesterName, completionMessage, cleanupKey, cleanupValue,
                    cleanupTokenKey, cleanupToken, null, null);
        }
    }

    private record AdminLookup(UUID id, Player admin, ServerConnection source, Player target, ServerConnection destination) {
        boolean current() {
            return admin.getCurrentServer().orElse(null) == source && target.getCurrentServer().orElse(null) == destination;
        }
    }


    public NetworkListener(ProxyServer proxy, RedisManager redisManager, MongoDBManager mongoDBManager,
                           Map<UUID, PendingTpaRequest> tpaRequests,
                           OnlinePlayersListener onlinePlayersListener, Logger logger, SpawnExitGate spawnExitGate,
                           SectorStatistics sectorStats, DurableSeamRouter durableTransfers) {
        this.proxy = proxy;
        this.redisManager = redisManager;
        this.onlinePlayersListener = onlinePlayersListener;
        this.mongoDBManager = mongoDBManager;
        this.tpaRequests = tpaRequests;
        this.logger = logger;
        this.spawnExitGate = spawnExitGate;
        this.sectorStats = sectorStats;
        this.durableTransfers = durableTransfers;
    }

    private static final LegacyComponentSerializer LEGACY =
            LegacyComponentSerializer.legacySection();

    private Component lc(String msg) {
        return LEGACY.deserialize(msg);
    }


    @Override
    public void onMessage(String channel, String message) {
        if (message == null || message.length() > 1_048_576) {
            logger.warn("Ignoring empty or oversized Redis message on channel {}", channel);
            return;
        }
        try {
            dispatchMessage(channel, message);
        } catch (RuntimeException exception) {
            logger.warn("Ignoring malformed Redis message on channel {}: {}", channel, exception.getMessage());
        }
    }

    private void dispatchMessage(String channel, String message) {
        if (channel.equals(RedisChannels.SECTOR_TRANSFER)) {
            var request = SectorTransferRequest.parse(message);
            handleTransfer(null, request).exceptionally(error -> {
                logger.warn("Could not claim legacy sector transfer {} for {}", request.operation(), request.player(), error);
                return false;
            });
            return;
        }

        JsonObject data;
        try {
            data = gson.fromJson(message, JsonObject.class);
        } catch (Exception e) {
            logger.error("Błąd podczas parsowania JSON z kanału " + channel, e);
            return;
        }
        if (data == null) {
            logger.warn("Ignoring empty JSON message on channel {}", channel);
            return;
        }

        if (channel.equals(RedisChannels.SAVE_PLAYER_DATA_ACK)) {
            handleSaveAcknowledgement(data, null);
            return;
        }

        if (channel.equals(RedisChannels.PACKET)) {
            try {
                PacketEnvelope env = gson.fromJson(message, PacketEnvelope.class);
                if (env == null || !env.isValid()) {
                    logger.warn("Odrzucono nieprawidłowy pakiet Redis.");
                    return;
                }

                if (env.id == GuildTagUpdatePacket.ID) {
                    if (!sectorStats.readsRedis()) return;
                    JsonCodec<GuildTagUpdatePacket> codec = new JsonCodec<>(GuildTagUpdatePacket.class);
                    GuildTagUpdatePacket pkt = codec.decode(env.payload);

                UUID viewerId;
                try {
                    viewerId = UUID.fromString(pkt.viewerUuid);
                } catch (Exception e) {
                    logger.warn("GuildTagUpdatePacket: invalid viewerUuid={}", pkt.viewerUuid);
                    return;
                }

                proxy.getPlayer(viewerId).ifPresentOrElse(viewer -> {
                    // serwer na którym aktualnie jest viewer (tam trzeba wykonać scoreboard/team)
                    String targetServer = viewer.getCurrentServer()
                            .map(sc -> sc.getServerInfo().getName())
                            .orElse(null);

                    if (targetServer == null) {
                        logger.warn("GuildTagUpdatePacket: viewer {} has no current server", viewer.getUsername());
                        return;
                    }

                    // publikujemy NA OSOBNY KANAŁ per-serwer, którego słuchają spigoty
                    String serverChannel = RedisChannels.packetForServer(targetServer);
                    logger.info("TAG-FWD viewer={} -> channel={}", viewer.getUsername(), serverChannel);

                    redisManager.executeAsync(jedis -> jedis.publish(serverChannel, gson.toJson(env)))
                            .exceptionally(error -> {
                                logger.error("GuildTagUpdatePacket: publish failed to {}", serverChannel, error);
                                return null;
                            });
                }, () -> logger.warn("GuildTagUpdatePacket: viewer not online uuid={}", viewerId));

                    return; // ważne: kończymy obsługę tego pakietu
                }
            } catch (RuntimeException exception) {
                logger.warn("Nie udało się obsłużyć pakietu Redis: {}", exception.getMessage());
                return;
            }
        }

            // --- POSPRZĄTANA I UJEDNOLICONA SEKCJA DLA KOMEND TP ---
        if (channel.equals(RedisChannels.ADMIN_TP_REQUEST)) {
            handleAdminTeleportRequest(data);
        } else if (channel.equals(RedisChannels.ADMIN_LOCATION_RESPONSE)) {
            handleLocationResponseAndTransfer(data, null);
        } else if (channel.equals(RedisChannels.TPA_REQUEST)) {
            handleTpaRequest(data, null);
        } else if (channel.equals(RedisChannels.TPA_ACCEPT)) {
            handleTpaAccept(data, null);
        } else if (channel.equals(RedisChannels.SUMMON_REQUEST)) {
            handleSummonRequest(data, null);
        } else if (channel.equals(RedisChannels.SECTOR_REQUEST)) {
            handleSektorRequest(data);
        } else if (channel.equals(RedisChannels.SEND_REQUEST)) {
            handleSendRequest(data, null);
        } else if (channel.equals(RedisChannels.SECTOR_STATS)) {
            String sector = data.get("sectorName").getAsString();
            proxy.getServer(sector).ifPresent(server -> sectorStats.fromRedis(server.getServerInfo().getName(), data));
        } else if (channel.equals(RedisChannels.GUI_DATA_REQUEST)) {
            handleGuiDataRequest(data);
        } else if (channel.equals(RedisChannels.INVSEE_REQUEST)) {
            handleInvseeRequest(data);
        }
    }
    private void handleAdminTeleportRequest(JsonObject data) {
        String adminUUID = data.get("adminUUID").getAsString();
        String targetName = data.get("targetName").getAsString();

        Optional<Player> targetOpt = proxy.getPlayer(targetName);
        if (!targetOpt.isPresent()) {
            proxy.getPlayer(UUID.fromString(adminUUID)).ifPresent(admin ->
                    admin.sendMessage(
                            r("Gracz o nicku '")
                                    .append(y(targetName))
                                    .append(r(Messages.text("network-listener.nie-jest-online")))
                    ));
            return;
        }

        redisManager.executeAsync(jedis -> jedis.publish(RedisChannels.GET_LOCATION_FOR_ADMIN_TP, data.toString()))
                .whenComplete((ignored, error) -> {
            if (error != null) {
                logger.error("[TP] Nie udało się wysłać prośby o lokalizację dla {}", targetName, error);
                return;
            }
            logger.info("[TP] Wysyłam prośbę o lokalizację gracza {} dla admina {}", targetName, adminUUID);
        });
    }

    CompletableFuture<String> handleNettyAdminTeleportRequest(String sector, String argument) {
        var data = gson.fromJson(argument, JsonObject.class);
        validatePlayerName(data, "targetName");
        UUID adminId = UUID.fromString(data.get("adminUUID").getAsString());
        var admin = proxy.getPlayer(adminId).orElseThrow();
        var source = admin.getCurrentServer().filter(connection -> sector.equals(connection.getServerInfo().getName())).orElseThrow();
        adminLookups.remove(adminId);
        var target = proxy.getPlayer(data.get("targetName").getAsString()).orElse(null);
        var destination = target == null ? null : target.getCurrentServer().orElse(null);
        if (destination == null) {
            admin.sendMessage(lc(Messages.text("network-listener.gracz-o-nicku-nie-jest-online-w",
                    data.get("targetName").getAsString())));
            return CompletableFuture.completedFuture("1");
        }
        var lookup = new AdminLookup(UUID.randomUUID(), admin, source, target, destination);
        adminLookups.put(adminId, lookup);
        CompletableFuture.delayedExecutor(8, TimeUnit.SECONDS).execute(() -> {
            if (adminLookups.remove(adminId, lookup) && proxy.getPlayer(adminId).orElse(null) == admin) {
                admin.sendMessage(lc(Messages.text("network-listener.nie-udalo-sie-przygotowac-teleportacji")));
            }
        });
        var request = new JsonObject();
        request.addProperty("requestId", lookup.id().toString());
        request.addProperty("adminUUID", adminId.toString());
        request.addProperty("targetName", target.getUsername());
        request.addProperty("targetUUID", target.getUniqueId().toString());
        return sectorStats.sendNotice(SectorQuery.Kind.ADMIN_TP_LOOKUP, request.toString(),
                        Set.of(destination.getServerInfo().getName()))
                .thenApply(sent -> {
                    if (sent != 1) throw new IllegalStateException("Netty admin teleport destination is unavailable");
                    return "1";
                }).whenComplete((ignored, error) -> {
                    if (error != null) adminLookups.remove(adminId, lookup);
                });
    }

    private void acceptNettyAdminLocation(String sector, JsonObject data) {
        UUID adminId = UUID.fromString(data.get("adminUUID").getAsString());
        var lookup = adminLookups.get(adminId);
        if (lookup == null || !lookup.id().toString().equals(data.get("requestId").getAsString())
                || !lookup.target().getUniqueId().toString().equals(data.get("targetUUID").getAsString())
                || !sector.equals(data.get("targetServerName").getAsString())
                || !sector.equals(lookup.destination().getServerInfo().getName())
                || !lookup.current() || proxy.getPlayer(adminId).orElse(null) != lookup.admin()
                || proxy.getPlayer(lookup.target().getUniqueId()).orElse(null) != lookup.target()) {
            throw new IllegalStateException("Admin teleport location no longer matches an active lookup");
        }
        TpaLocation.parse(data.getAsJsonObject("location"));
        if (!adminLookups.remove(adminId, lookup)) throw new IllegalStateException("Admin teleport lookup already consumed");
        handleLocationResponseAndTransfer(data, lookup);
    }

    // Metoda, która kończy proces teleportacji po otrzymaniu lokalizacji
    private void handleLocationResponseAndTransfer(JsonObject data, AdminLookup lookup) {
        String adminUUIDString = data.get("adminUUID").getAsString();
        UUID adminUUID = UUID.fromString(adminUUIDString);
        Optional<Player> adminOpt = proxy.getPlayer(adminUUID);

        if (!adminOpt.isPresent()) return;

        JsonObject locationJson = data.getAsJsonObject("location");
        String targetServerName = data.get("targetServerName").getAsString();
        TpaLocation.parse(locationJson);
        if (targetServerName == null || !targetServerName.matches("[A-Za-z0-9_-]{1,64}")) {
            logger.warn("Ignoring admin teleport response with invalid backend name");
            return;
        }
        Optional<RegisteredServer> targetServerOpt = proxy.getServer(targetServerName);

        if (!targetServerOpt.isPresent()) {
            adminOpt.get().sendMessage(
                    r(Messages.text("network-listener.wystapil-blad-serwer-docelowy-nie-istnieje"))
            );
            return;
        }

        String targetKey = "player:final_teleport_target:" + adminUUIDString;
        String cleanupToken = UUID.randomUUID().toString();
        String cleanupTokenKey = targetKey + ":request";
        Player admin = adminOpt.get();
        RegisteredServer targetServer = targetServerOpt.get();
        UUID targetId = UUID.fromString(data.get("targetUUID").getAsString());
        if (proxy.getPlayer(targetId).flatMap(Player::getCurrentServer)
                .filter(connection -> connection.getServer().equals(targetServer)).isEmpty()) {
            admin.sendMessage(lc(Messages.text("network-listener.gracz-zmienil-sektor-sprobuj-ponownie")));
            return;
        }
        if (tryDurableAdminTransfer(admin, targetServer, SectorTransferRequest.ADMIN_TP,
                locationJson.toString(), admin.getUsername(), null, () -> lookup == null || lookup.current())) return;
        storePendingTargetAsync(targetKey, locationJson.toString(), cleanupTokenKey, cleanupToken)
                .whenComplete((ignored, error) -> {
                    if (proxy.getPlayer(admin.getUniqueId()).orElse(null) != admin || (lookup != null && !lookup.current())) {
                        cleanupPendingTarget(new PendingTransfer(admin, targetServer, null, null,
                                targetKey, locationJson.toString(), cleanupTokenKey, cleanupToken));
                        return;
                    }
                    if (error != null) {
                        logger.error("Could not save admin teleport target for {}", admin.getUsername(), error);
                        admin.sendMessage(lc(Messages.text("network-listener.nie-udalo-sie-przygotowac-teleportacji")));
                        return;
                    }
                    requestSaveThenTransfer(admin, targetServer, admin.getUsername(), null,
                             targetKey, locationJson.toString(), cleanupTokenKey, cleanupToken, cleanupToken, "admin-tp");
                    logger.info("[TP] Zlecono zapis przed przeniesieniem admina {} na serwer {}",
                            admin.getUsername(), targetServerName);
                });
    }

    private void handleInvseeRequest(JsonObject data) {
        String adminName = data.get("adminName").getAsString();
        String targetName = data.get("targetName").getAsString();
        String targetSector = onlinePlayersListener.getPlayerSector(targetName);
        if (targetSector != null) {
            redisManager.executeAsync(jedis -> jedis.publish(RedisChannels.INVSEE_GET_DATA, data.toString()))
                    .exceptionally(error -> {
                        logger.error("Could not request invsee data for {}", targetName, error);
                        return null;
                    });
        } else {
            sendMessageToPlayer(adminName, Messages.text("network-listener.gracz-o-nicku-nie-jest-online-w", targetName));
        }
    }

    private void handleTpaRequest(JsonObject data, String sourceSector) {
        String requesterName = data.get("requester").getAsString();
        String targetName = data.get("target").getAsString();
        Optional<Player> requesterOpt = proxy.getPlayer(requesterName);
        Optional<Player> targetOpt = proxy.getPlayer(targetName);
        if (sourceSector != null) requireCommandSource(requesterOpt.orElseThrow(), sourceSector);
        if (!requesterOpt.isPresent() || !targetOpt.isPresent()) {
            logger.warn("[TPA] Nie znaleziono gracza wysyłającego lub docelowego.");

            // powiadom requestera (jeśli istnieje)
            if (requesterOpt.isPresent()) {
                sendMessageToPlayer(requesterName, Messages.text("network-listener.gracz-o-nicku-nie-jest-online-w", targetName));
            }
            // opcjonalnie: jeśli requester nie istnieje, to i tak nic nie wyślesz

            return;
        }
        if (requesterName.equalsIgnoreCase(targetName)) {
            sendMessageToPlayer(requesterName, Messages.text("network-listener.nie-mozesz-wyslac-prosby-do-samego-siebie"));
            return;
        }

        Player requester = requesterOpt.get();
        Player target = targetOpt.get();
        UUID targetUuid = target.getUniqueId();
        PendingTpaRequest pending = PendingTpaRequest.create(requester.getUniqueId());
        java.util.concurrent.atomic.AtomicBoolean acceptanceInProgress = new java.util.concurrent.atomic.AtomicBoolean();
        tpaRequests.compute(targetUuid, (ignored, current) -> {
            if (current != null && current.claimed()) {
                acceptanceInProgress.set(true);
                return current;
            }
            return pending;
        });
        if (acceptanceInProgress.get()) {
            requester.sendMessage(r(Messages.text("network-listener.odbiorca-wlasnie-akceptuje-poprzednia-prosbe-sprobuj-ponownie")));
            return;
        }
        CompletableFuture.delayedExecutor(60, TimeUnit.SECONDS).execute(() -> {
            java.util.concurrent.atomic.AtomicBoolean expired = new java.util.concurrent.atomic.AtomicBoolean();
            tpaRequests.computeIfPresent(targetUuid, (ignored, current) -> {
                if (!current.requestId().equals(pending.requestId())) return current;
                expired.set(true);
                return null;
            });
            if (!expired.get()) return;
            proxy.getPlayer(pending.requesterUuid()).ifPresent(expiredRequester ->
                    expiredRequester.sendMessage(r(Messages.text("network-listener.twoja-prosba-o-teleportacje-wygasla"))));
        });
        logger.info("[TPA] Dodano prośbę od " + requester.getUsername() + " do " + target.getUsername() + ". Mapa próśb: " + tpaRequests);
        requester.sendMessage(g(Messages.text("network-listener.teleport-request-sent")).append(y(target.getUsername())));


        target.sendMessage(
                prefixTpa()
                        .append(g("Gracz ").append(y(requester.getUsername()))
                                .append(g(Messages.text("network-listener.chce-sie-do-ciebie-przeteleportowac-wpisz")))
                                .append(gr("/tpaccept")
                                        .clickEvent(ClickEvent.runCommand("/tpaccept")))
                        ));

    }


    private void handleTpaAccept(JsonObject data, String sourceSector) {
        String accepterName = data.get("accepter").getAsString();

        Optional<Player> accepterOpt = proxy.getPlayer(accepterName);
        if (!accepterOpt.isPresent()) return;

        Player accepter = accepterOpt.get();
        ServerConnection verifiedSource = sourceSector == null ? null : requireCommandSource(accepter, sourceSector);

        UUID accepterUuid = accepter.getUniqueId();
        PendingTpaRequest pending = tpaRequests.get(accepterUuid);
        if (pending == null) {
            accepter.sendMessage(
                    r(Messages.text("network-listener.nie-masz-zadnych-oczekujacych-prosb"))
            );

            return;
        }
        if (pending.isExpired(System.nanoTime())) {
            tpaRequests.remove(accepterUuid, pending);
            accepter.sendMessage(r(Messages.text("network-listener.ta-prosba-o-teleportacje-juz-wygasla")));
            proxy.getPlayer(pending.requesterUuid()).ifPresent(requester ->
                    requester.sendMessage(r(Messages.text("network-listener.twoja-prosba-o-teleportacje-wygasla"))));
            return;
        }
        if (pending.claimed()) {
            accepter.sendMessage(r(Messages.text("network-listener.ta-prosba-jest-juz-obslugiwana")));
            return;
        }
        PendingTpaRequest claimed = pending.claim();
        if (!tpaRequests.replace(accepterUuid, pending, claimed)) {
            accepter.sendMessage(r(Messages.text("network-listener.prosba-zostala-juz-obsluzona-lub-wygasla")));
            return;
        }
        UUID requesterUuid = pending.requesterUuid();

        Optional<Player> requesterOpt = proxy.getPlayer(requesterUuid);
        if (requesterOpt.isEmpty()) {
            tpaRequests.remove(accepterUuid, claimed);
            accepter.sendMessage(r(Messages.text("network-listener.gracz-skladajacy-prosbe-nie-jest-juz-online")));
            return;
        }
        Player requester = requesterOpt.get();
        try {

            Optional<ServerConnection> reqServerOpt = requester.getCurrentServer();
            Optional<ServerConnection> accServerOpt = accepter.getCurrentServer();
            if (reqServerOpt.isEmpty() || accServerOpt.isEmpty()
                    || (verifiedSource != null && verifiedSource != accServerOpt.get())) {
                logger.warn("[TPA] requester lub accepter nie ma currentServer ({} / {})",
                        requester.getUsername(), accepter.getUsername());
                tpaRequests.replace(accepterUuid, claimed, pending);
                accepter.sendMessage(r(Messages.text("network-listener.nie-udalo-sie-ustalic-serwera-gracza-prosba")));
                return;
            }

            String reqServerName = reqServerOpt.get().getServerInfo().getName();
            String accServerName = accServerOpt.get().getServerInfo().getName();

            // 1) Ten sam serwer -> teleport lokalny (stary kanał zostaje)
            if (reqServerName.equals(accServerName)) {
                logger.info("[TPA] Gracze {} i {} są na tym samym serwerze ({}). Zlecam teleport lokalny.",
                        requester.getUsername(), accepter.getUsername(), reqServerName);

                TpaLocation loc = TpaLocation.parse(data.getAsJsonObject("location"));

                LocalTpaTeleportPacket p = new LocalTpaTeleportPacket();
                p.playerToTeleportName = requester.getUsername();
                p.playerToTeleportUuid = requester.getUniqueId().toString();
                p.world = loc.world();
                p.x = loc.x();
                p.y = loc.y();
                p.z = loc.z();
                p.yaw = loc.yaw();
                p.pitch = loc.pitch();
                p.message = Messages.text("network-listener.teleport-completed");

                var publish = dispatchTpa(SectorQuery.Kind.TPA_LOCAL, p, requester, reqServerOpt.get());
                finishTpaAcceptance(accepter, requester, pending, claimed, publish);
                return;
            }

            // 2) Różne serwery -> warmup (NOWY kanał aisector:packet)
            logger.info("[TPA] Gracze {} ({}) i {} ({}) są na różnych serwerach. Zlecam warmup pakietem.",
                    requester.getUsername(), reqServerName, accepter.getUsername(), accServerName);

            TpaLocation loc = TpaLocation.parse(data.getAsJsonObject("location"));

            TpaInitiateWarmupPacket p = new TpaInitiateWarmupPacket();
            p.requesterName = requester.getUsername();
            p.requesterUuid = requester.getUniqueId().toString();
            p.targetServerName = accServerName;
            p.world = loc.world();
            p.x = loc.x();
            p.y = loc.y();
            p.z = loc.z();
            p.yaw = loc.yaw();
            p.pitch = loc.pitch();

            var publish = dispatchTpa(SectorQuery.Kind.TPA_WARMUP, p, requester, reqServerOpt.get());
            finishTpaAcceptance(accepter, requester, pending, claimed, publish);
        } catch (RuntimeException exception) {
            tpaRequests.replace(accepterUuid, claimed, pending);
            logger.warn("Could not prepare TPA acceptance for {}", requester.getUsername(), exception);
            accepter.sendMessage(r(Messages.text("network-listener.nie-udalo-sie-przygotowac-teleportacji-sprobuj-ponownie")));
        }
    }

    private CompletableFuture<Void> dispatchTpa(SectorQuery.Kind kind, ai.aisector.shared.Packet packet,
                                                Player player, ServerConnection source) {
        String sector = source.getServerInfo().getName();
        String payload = gson.toJson(packet);
        if (!sectorStats.readsRedis()) {
            if (player.getCurrentServer().orElse(null) != source)
                return CompletableFuture.failedFuture(new IllegalStateException("TPA requester changed sector"));
            return sectorStats.sendNotice(kind, payload, Set.of(sector)).thenAccept(sent -> {
                if (sent != 1) throw new IllegalStateException("Netty sector unavailable: " + sector);
            });
        }
        String channel = RedisChannels.packetForServer(sector);
        return redisManager.executeAsync(jedis -> {
            if (new RedisPacketPublisher().publish(jedis, channel, packet, payload) == 0L)
                throw new IllegalStateException("No server is subscribed to " + channel);
            return null;
        });
    }

    private void finishTpaAcceptance(Player accepter, Player requester, PendingTpaRequest pending,
                                     PendingTpaRequest claimed, CompletableFuture<Void> publish) {
        publish.whenComplete((ignored, error) -> {
            if (error == null) {
                if (!tpaRequests.remove(accepter.getUniqueId(), claimed)) return;
            accepter.sendMessage(gr(Messages.text("network-listener.teleport-request-accepted")).append(y(requester.getUsername())));
                requester.sendMessage(gr("Gracz ").append(y(accepter.getUsername()))
                        .append(gr(Messages.text("network-listener.zaakceptowal-twoja-prosbe"))));
                return;
            }

            logger.error("Could not publish TPA acceptance for {}", requester.getUsername(), error);
            if (pending.isExpired(System.nanoTime())) {
                tpaRequests.remove(accepter.getUniqueId(), claimed);
                accepter.sendMessage(r(Messages.text("network-listener.prosba-o-teleportacje-wygasla-przed-wykonaniem")));
            } else if (tpaRequests.replace(accepter.getUniqueId(), claimed, pending)) {
                accepter.sendMessage(r(Messages.text("network-listener.nie-udalo-sie-zlecic-teleportacji-prosba-pozostala")));
            }
        });
    }



    private void handleSummonRequest(JsonObject data, String sourceSector) {
        String adminUUID = data.get("adminUUID").getAsString();
        String targetName = data.get("targetName").getAsString();
        JsonObject adminLocation = data.getAsJsonObject("adminLocation");

        Optional<Player> adminOpt = proxy.getPlayer(UUID.fromString(adminUUID));
        Player administrator = adminOpt.orElse(null);
        ServerConnection verifiedSource = sourceSector == null ? null : requireCommandSource(adminOpt.orElseThrow(), sourceSector);
        Optional<Player> targetOpt = proxy.getPlayer(targetName);

        if (!adminOpt.isPresent() || !targetOpt.isPresent()) {
            proxy.getPlayer(UUID.fromString(adminUUID)).ifPresent(admin ->
                    admin.sendMessage(
                            r("Gracz o nicku '")
                                    .append(y(targetName))
                                    .append(r(Messages.text("network-listener.nie-jest-online")))
                    ));

            return;
        }

        Player target = targetOpt.get();
        Optional<RegisteredServer> adminServerOpt = adminOpt.get().getCurrentServer().map(ServerConnection::getServer);
        if (adminServerOpt.isEmpty()) {
            sendMessageToPlayer(adminOpt.get().getUsername(), Messages.text("network-listener.nie-udalo-sie-ustalic-serwera-administratora"));
            return;
        }
        RegisteredServer adminServer = adminServerOpt.get();
        if (!adminServer.getServerInfo().getName().equals(data.get("adminServer").getAsString())) {
            sendMessageToPlayer(adminOpt.get().getUsername(), Messages.text("network-listener.zmieniles-sektor-ponow-przywolanie"));
            return;
        }
        boolean operator = data.has("operator") && data.get("operator").isJsonPrimitive()
                && data.getAsJsonPrimitive("operator").isBoolean() && data.get("operator").getAsBoolean();
        boolean fromSpawn = spawnExitGate.onSpawn(target);
        if (fromSpawn && !operator) {
            sendMessageToPlayer(adminOpt.get().getUsername(), Messages.text("network-listener.tylko-operator-moze-przywolac-gracza-ze-spawnu"));
            return;
        }
        TpaLocation.parse(adminLocation);

        String targetKey = "player:final_teleport_target:" + target.getUniqueId();
        String cleanupToken = UUID.randomUUID().toString();
        String cleanupTokenKey = targetKey + ":request";
        String adminName = adminOpt.get().getUsername();
        if (tryDurableAdminTransfer(target, adminServer, SectorTransferRequest.ADMIN_SUMMON,
                adminLocation.toString(), adminName, null,
                () -> verifiedSource == null || isCurrent(verifiedSource, administrator))) return;
        storePendingTargetAsync(targetKey, adminLocation.toString(), cleanupTokenKey, cleanupToken)
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        logger.error("Could not save summon target for {}", target.getUsername(), error);
                        sendMessageToPlayer(adminName, Messages.text("network-listener.nie-udalo-sie-przygotowac-przeniesienia-gracza"));
                        return;
                    }
                    if (verifiedSource != null && !isCurrent(verifiedSource, administrator)) {
                        cleanupPendingTarget(new PendingTransfer(target, adminServer, adminName, null,
                                targetKey, adminLocation.toString(), cleanupTokenKey, cleanupToken));
                        return;
                    }
                    requestSaveThenTransfer(target, adminServer, adminName, null,
                             targetKey, adminLocation.toString(), cleanupTokenKey, cleanupToken, cleanupToken,
                             fromSpawn && operator ? "admin-summon" : null);
                    logger.info("[Summon] Zlecono przeniesienie gracza {} do administratora {} na serwerze {}",
                            target.getUsername(), adminName, adminServer.getServerInfo().getName());
                });
    }

    private void handleSendRequest(JsonObject data, String sourceSector) {
        String requesterName = data.get("requesterName").getAsString();
        String targetName = data.get("targetName").getAsString();
        String targetSectorName = data.get("targetSector").getAsString();
        Player requester = sourceSector == null || !data.has("requesterUuid") ? null
                : proxy.getPlayer(UUID.fromString(data.get("requesterUuid").getAsString())).orElseThrow();
        ServerConnection verifiedSource = requester == null ? null : requireCommandSource(requester, sourceSector);
        if (requester != null && !requester.getUsername().equals(requesterName))
            throw new IllegalArgumentException("Invalid sender for forced transfer");

        Optional<Player> targetOpt = proxy.getPlayer(targetName);
        if (!targetOpt.isPresent()) {
            sendMessageToPlayer(requesterName, Messages.text("network-listener.gracz-o-nicku-nie-jest-online-w", targetName));
            return;
        }

        Optional<RegisteredServer> serverOpt = proxy.getServer(targetSectorName);
        if (!serverOpt.isPresent()) {
            sendMessageToPlayer(requesterName, Messages.text("network-listener.serwer-o-nazwie-nie-istnieje", targetSectorName));
            return;
        }

        Player targetPlayer = targetOpt.get();

        String targetKey = "player:force_sector_spawn:" + targetPlayer.getUniqueId();
        String cleanupToken = UUID.randomUUID().toString();
        String cleanupTokenKey = targetKey + ":request";
        RegisteredServer destination = serverOpt.get();
        String confirmation = Messages.text("network-listener.sent-player", targetName, targetSectorName);
        if (tryDurableAdminTransfer(targetPlayer, destination, SectorTransferRequest.ADMIN_SEND, null, requesterName, confirmation,
                () -> verifiedSource == null || isCurrent(verifiedSource, requester)))
            return;
        storePendingTargetAsync(targetKey, targetSectorName, cleanupTokenKey, cleanupToken)
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        logger.error("Could not save forced sector {} for {}", targetSectorName,
                                targetPlayer.getUsername(), error);
                        sendMessageToPlayer(requesterName, Messages.text("network-listener.nie-udalo-sie-przygotowac-przeniesienia-gracza"));
                        return;
                    }
                    if (verifiedSource != null && !isCurrent(verifiedSource, requester)) {
                        cleanupPendingTarget(new PendingTransfer(targetPlayer, destination, requesterName, null,
                                targetKey, targetSectorName, cleanupTokenKey, cleanupToken));
                        return;
                    }
                    requestSaveThenTransfer(targetPlayer, destination, requesterName,
                    confirmation,
                            targetKey, targetSectorName, cleanupTokenKey, cleanupToken, cleanupToken);
                });
    }

    CompletableFuture<String> handleNettyTransfer(String authenticatedSector, String argument) {
        if (redisManager == null) return CompletableFuture.completedFuture("rejected");
        return handleTransfer(authenticatedSector, SectorTransferRequest.parse(argument))
                .thenApply(dispatched -> dispatched ? "dispatched" : "rejected");
    }

    private boolean tryDurableAdminTransfer(Player player, RegisteredServer destination, String kind, String location,
                                             String requester, String confirmation, java.util.function.BooleanSupplier commandCurrent) {
        if (durableTransfers == null) return false;
        String source = player.getCurrentServer().map(connection -> connection.getServerInfo().getName()).orElse("");
        if (!SectorTransferRequest.isAdminRoute(source, destination.getServerInfo().getName(), kind)) {
            if (redisManager != null) return false;
            if (source.equals(destination.getServerInfo().getName()) && confirmation != null)
                sendMessageToPlayer(requester, confirmation);
            else sendMessageToPlayer(requester, Messages.text("network-listener.failed-target-connect"));
            return true;
        }
        durableTransfers.requestAdminSave(player, destination, kind, location, commandCurrent).whenComplete((ignored, error) -> {
            if (error == null) {
                if (confirmation != null) sendMessageToPlayer(requester, confirmation);
            } else {
                logger.warn("Administrative transfer of {} could not be confirmed", player.getUsername(), error);
                sendMessageToPlayer(requester, Messages.text("network-listener.failed-player-save"));
            }
        });
        return true;
    }

    private CompletableFuture<Boolean> handleTransfer(String authenticatedSector, SectorTransferRequest request) {
        if (SectorTransferRequest.RESPAWN.equals(request.exit()) || SectorTransferRequest.RETURN_TO_SPAWN.equals(request.exit())
                || SectorTransferRequest.WARMUP.equals(request.exit()) || SectorTransferRequest.isAdminKind(request.exit()))
            return CompletableFuture.completedFuture(false);
        UUID uuid = request.player();
        UUID transferId = request.operation();
        String targetServerName = request.destination();
        boolean spawnExit = isSpawnExitRoute(request.exit());
        var player = proxy.getPlayer(uuid).orElse(null);
        var source = player == null ? null : player.getCurrentServer().orElse(null);
        if (source == null) return CompletableFuture.completedFuture(false);
        String sourceName = source.getServerInfo().getName();
        if (authenticatedSector != null && !authenticatedSector.equals(sourceName))
            return CompletableFuture.completedFuture(false);
        return redisManager.executeAsync(jedis -> jedis.eval(CLAIM_SECTOR_TRANSFER_SCRIPT,
                     java.util.List.of("player:sector_transfer:" + uuid),
                     java.util.List.of(transferId.toString(), sourceName, targetServerName,
                             authenticatedSector == null ? "redis" : "netty", request.exit())))
                .thenApply(claim -> {
                if (!(claim instanceof Number status) || status.longValue() != 1) return false;
                if (proxy.getPlayer(uuid).orElse(null) != player || player.getCurrentServer().orElse(null) != source)
                    return false;
                RegisteredServer server = proxy.getServer(targetServerName).orElse(null);
                boolean onSpawn = spawnExitGate.onSpawn(player);
                if (server == null || spawnExit != onSpawn || (spawnExit && spawnExitGate.isSpawn(targetServerName))) {
                    finishSectorTransfer(uuid, transferId, true, authenticatedSector);
                    return false;
                }
                SpawnExitGate.Permit permit = spawnExit ? spawnExitGate.authorize(player, server) : null;
                player.createConnectionRequest(server).connect().whenComplete((result, error) -> {
                    if (permit != null) spawnExitGate.revoke(permit);
                    if (error != null || result == null || !result.isSuccessful()) {
                        if (error == null && result != null
                                && result.getStatus() != com.velocitypowered.api.proxy.ConnectionRequestBuilder.Status.CONNECTION_IN_PROGRESS
                                && player.getCurrentServer().orElse(null) == source) {
                            finishSectorTransfer(uuid, transferId, true, authenticatedSector);
                        }
                        logger.warn("Sector transfer {} for {} to {} failed", transferId, player.getUsername(), targetServerName, error);
                        return;
                    }
                    finishSectorTransfer(uuid, transferId, false, authenticatedSector);
                    Document update = new Document("$set", new Document("sector", targetServerName));
                    mongoDBManager.updateOneByUuidAsync("users", uuid.toString(), update)
                            .exceptionally(exception -> {
                                logger.error("Player {} moved to {}, but saving sector state to MongoDB failed",
                                        player.getUsername(), targetServerName, exception);
                                return null;
                            });
                });
                return true;
            });
    }

    private void finishSectorTransfer(UUID playerId, UUID transferId, boolean abort, String authenticatedSector) {
        String cancellation = saveCancellation(playerId, transferId.toString());
        redisManager.executeAsync(jedis -> jedis.eval(FINISH_SECTOR_TRANSFER_SCRIPT,
                java.util.List.of("player:sector_transfer:" + playerId),
                java.util.List.of(transferId.toString(), abort ? "abort" : "success",
                        RedisChannels.SAVE_PLAYER_DATA, cancellation, authenticatedSector == null ? "redis" : "netty")))
                .thenCompose(result -> sendNettyCancellation(abort ? authenticatedSector : null, cancellation, result))
                .exceptionally(error -> {
                    logger.warn("Could not finish sector transfer {} for {}", transferId, playerId, error);
                    return null;
                });
    }

    private void handleSektorRequest(JsonObject data) {
        String requesterName = data.get("requesterName").getAsString();
        String targetName = data.get("targetName").getAsString();
        String targetSector = onlinePlayersListener.getPlayerSector(targetName);
        if (targetSector != null) {
            sendMessageToPlayer(requesterName, Messages.text("network-listener.gracz-jest-na-sektorze", targetName, targetSector));
        } else {
            sendMessageToPlayer(requesterName, Messages.text("network-listener.gracz-o-nicku-nie-jest-online-w", targetName));
        }
    }

    static boolean isSpawnExitRoute(String route) {
        return SectorTransferRequest.isSpawnExit(route);
    }

    private void requestSaveThenTransfer(Player player, RegisteredServer destination,
                                         String requesterName, String completionMessage,
                                         String cleanupKey, String cleanupValue,
                                         String cleanupTokenKey, String cleanupToken, String requestId) {
        requestSaveThenTransfer(player, destination, requesterName, completionMessage, cleanupKey, cleanupValue,
                 cleanupTokenKey, cleanupToken, requestId, null);
    }

    private void requestSaveThenTransfer(Player player, RegisteredServer destination,
                                         String requesterName, String completionMessage,
                                         String cleanupKey, String cleanupValue,
                                         String cleanupTokenKey, String cleanupToken, String requestId,
                                         String adminPurpose) {
        boolean netty = !sectorStats.readsRedis();
        ServerConnection saveSource = netty ? player.getCurrentServer().orElse(null) : null;
        PendingTransfer pending = new PendingTransfer(player, destination, requesterName, completionMessage,
                cleanupKey, cleanupValue, cleanupTokenKey, cleanupToken, adminPurpose, saveSource);
        if (netty && (saveSource == null || !isCurrent(saveSource, player))) {
            cleanupPendingTarget(pending);
            notifyTransferFailure(pending, Messages.text("network-listener.failed-player-save"));
            return;
        }
        UUID playerUuid = player.getUniqueId();
        CompletableFuture<Long> publication;
        synchronized (pendingTransferByPlayer) {
            pendingTransfers.put(requestId, pending);
            String replacedRequestId = pendingTransferByPlayer.put(playerUuid, requestId);
            if (replacedRequestId != null) {
                PendingTransfer replaced = pendingTransfers.remove(replacedRequestId);
                if (replaced != null) {
                    cleanupPendingTarget(replaced);
                    abortTransferSave(replaced, replacedRequestId);
                    logger.info("Replaced pending transfer {} for {} with newer request {}",
                            replacedRequestId, player.getUsername(), requestId);
                }
            }

            JsonObject request = new JsonObject();
            request.addProperty("requestId", requestId);
            request.addProperty("uuid", playerUuid.toString());
            if (adminPurpose != null) request.addProperty("purpose", adminPurpose);
            String saveRequestKey = "player:transfer_save_request:" + playerUuid;
            publication = transferRequestSequencer.submit(playerUuid, () -> redisManager.executeAsync(jedis ->
                             jedis.eval(PUBLISH_SAVE_REQUEST_SCRIPT,
                                     java.util.List.of(saveRequestKey),
                                     java.util.List.of("30", requestId, RedisChannels.SAVE_PLAYER_DATA,
                                             request.toString(), netty ? "netty" : "redis")))
                     .thenCompose(result -> {
                         if (!netty) return CompletableFuture.completedFuture(((Number) result).longValue());
                         if (!isCurrent(saveSource, player))
                             return CompletableFuture.failedFuture(new IllegalStateException("Player left the save source"));
                         return sectorStats.sendNotice(SectorQuery.Kind.TRANSFER_SAVE, request.toString(),
                                 Set.of(saveSource.getServerInfo().getName())).thenApply(Integer::longValue);
                     }));
        }
        publication
                .whenComplete((subscribers, error) -> {
                    if (!requestId.equals(pendingTransferByPlayer.get(playerUuid))
                             || pendingTransfers.get(requestId) != pending) {
                        // An ACK can arrive before the local PUBLISH future completes.
                        // The ACK handler (or the replacement/timeout path) owns cleanup.
                        return;
                    }
                    if (error != null || subscribers == null || subscribers == 0L) {
                        if (!pendingTransfers.remove(requestId, pending)) return;
                        pendingTransferByPlayer.remove(playerUuid, requestId);
                        abortTransferSave(pending, requestId);
                        cleanupPendingTarget(pending);
                        if (error != null) {
                            logger.error("Could not request a transfer save for {}", player.getUsername(), error);
                        } else {
                            logger.warn("No Paper backend is subscribed to transfer save requests for {}",
                                    player.getUsername());
                        }
                         notifyTransferFailure(pending, Messages.text("network-listener.failed-player-save"));
                        return;
                    }

                    CompletableFuture.delayedExecutor(10, TimeUnit.SECONDS).execute(() -> {
                        PendingTransfer timedOut = pendingTransfers.get(requestId);
                        if (timedOut == null || timedOut != pending
                                || !pendingTransfers.remove(requestId, pending)) return;
                        if (timedOut != null) {
                            pendingTransferByPlayer.remove(playerUuid, requestId);
                            cleanupPendingTarget(timedOut);
                            abortTransferSave(timedOut, requestId);
                            logger.warn("Timed out waiting for transfer save acknowledgement for {}",
                                    player.getUsername());
                            notifyTransferFailure(timedOut,
                                     Messages.text("network-listener.failed-save-ack"));
                        }
                    });
                });
    }

    private CompletableFuture<Object> storePendingTargetAsync(String targetKey, String targetValue,
                                                                String tokenKey, String token) {
        String uuid = targetKey.substring(targetKey.lastIndexOf(':') + 1);
        return redisManager.executeAsync(jedis -> {
            Object result = jedis.eval(STORE_PENDING_TARGET_SCRIPT,
                    java.util.List.of(targetKey, tokenKey, "player:sector_transfer:" + uuid,
                            "player:final_teleport_target:" + uuid, "player:force_sector_spawn:" + uuid),
                    java.util.List.of("60", targetValue, token));
            if (!(result instanceof Number status) || status.longValue() != 1) {
                throw new IllegalStateException("A destination is already reserved for this player");
            }
            return result;
        });
    }

    private void handleSaveAcknowledgement(JsonObject acknowledgement, String sector) {
        if (acknowledgement == null || !acknowledgement.has("requestId")
                || !acknowledgement.get("requestId").isJsonPrimitive()
                || !acknowledgement.getAsJsonPrimitive("requestId").isString()) {
            logger.warn("Ignoring transfer save acknowledgement without requestId");
            return;
        }

        String requestId = acknowledgement.get("requestId").getAsString();
        if (requestId.isBlank() || requestId.length() > 128) {
            logger.warn("Ignoring transfer save acknowledgement with invalid requestId");
            return;
        }
        PendingTransfer pending = pendingTransfers.get(requestId);
        if (pending == null) {
            logger.debug("Ignoring unknown or expired transfer save acknowledgement {}", requestId);
            return;
        }
        if (sector != null && (pending.saveSource() == null || !sector.equals(pending.saveSource().getServerInfo().getName())))
            throw new IllegalStateException("Transfer save acknowledgement came from the wrong sector");
        UUID playerUuid = pending.player().getUniqueId();
        if (!acknowledgementMatchesPlayer(acknowledgement, playerUuid)) {
            logger.warn("Ignoring transfer save acknowledgement {} for mismatched player UUID", requestId);
            return;
        }
        if (!pendingTransfers.remove(requestId, pending)) return;
        if (pending.saveSource() != null && !isCurrent(pending.saveSource(), pending.player())) {
            pendingTransferByPlayer.remove(playerUuid, requestId);
            abortTransferSave(pending, requestId);
            cleanupPendingTarget(pending);
            return;
        }
        if (!requestId.equals(pendingTransferByPlayer.get(playerUuid))) {
            logger.debug("Ignoring stale transfer save acknowledgement {} for {}", requestId,
                    pending.player().getUsername());
            abortTransferSave(pending, requestId);
            cleanupPendingTarget(pending);
            return;
        }

        boolean saved = acknowledgement.has("success") && acknowledgement.get("success").getAsBoolean();
        if (!saved) {
            pendingTransferByPlayer.remove(playerUuid, requestId);
            clearSaveRequestToken(playerUuid, requestId);
            cleanupPendingTarget(pending);
            logger.warn("Source server failed to save transfer data for {}", pending.player().getUsername());
             notifyTransferFailure(pending, Messages.text("network-listener.failed-player-save"));
            return;
        }

        redisManager.executeAsync(jedis -> java.util.Objects.equals(
                        jedis.get(pending.cleanupTokenKey()), pending.cleanupToken())
                        && java.util.Objects.equals(jedis.get(pending.cleanupKey()), pending.cleanupValue()))
                .whenComplete((targetIsCurrent, error) -> {
                    if (error != null) {
                        if (pendingTransferByPlayer.remove(playerUuid, requestId)) {
                            cleanupPendingTarget(pending);
                            abortTransferSave(pending, requestId);
                            logger.error("Could not validate pending transfer target for {}",
                                    pending.player().getUsername(), error);
                             notifyTransferFailure(pending, Messages.text("network-listener.failed-transfer-ack"));
                        }
                        return;
                    }
                    boolean latestRequest = pendingTransferByPlayer.remove(playerUuid, requestId);
                    if (!Boolean.TRUE.equals(targetIsCurrent) || !latestRequest) {
                        logger.debug("Ignoring superseded transfer save acknowledgement {} for {}", requestId,
                                pending.player().getUsername());
                        cleanupPendingTarget(pending);
                        abortTransferSave(pending, requestId);
                        return;
                    }
                    startPendingTransfer(pending, requestId);
                });
    }

    static boolean acknowledgementMatchesPlayer(JsonObject acknowledgement, UUID playerUuid) {
        if (acknowledgement == null || playerUuid == null || !acknowledgement.has("uuid")
                || !acknowledgement.get("uuid").isJsonPrimitive()
                || !acknowledgement.getAsJsonPrimitive("uuid").isString()
                || !acknowledgement.has("success") || !acknowledgement.get("success").isJsonPrimitive()
                || !acknowledgement.getAsJsonPrimitive("success").isBoolean()) {
            return false;
        }
        try {
            return playerUuid.equals(UUID.fromString(acknowledgement.get("uuid").getAsString()));
        } catch (IllegalArgumentException invalidUuid) {
            return false;
        }
    }

    private void startPendingTransfer(PendingTransfer pending, String requestId) {
        Player currentPlayer = proxy.getPlayer(pending.player().getUniqueId()).orElse(null);
        if (currentPlayer == null || currentPlayer != pending.player()
                || (pending.saveSource() != null && !isCurrent(pending.saveSource(), pending.player()))) {
            cleanupPendingTarget(pending);
            if (pending.saveSource() != null) abortTransferSave(pending, requestId);
            logger.debug("Player {} disconnected before transfer could start", pending.player().getUsername());
            return;
        }

        var source = currentPlayer.getCurrentServer().orElse(null);
        SpawnExitGate.Permit permit = pending.adminPurpose() != null && spawnExitGate.onSpawn(currentPlayer)
                ? spawnExitGate.authorize(currentPlayer, pending.destination()) : null;
        currentPlayer.createConnectionRequest(pending.destination()).connect().whenComplete((result, error) -> {
            if (permit != null) spawnExitGate.revoke(permit);
            Player stillCurrent = proxy.getPlayer(currentPlayer.getUniqueId()).orElse(null);
            if (stillCurrent != currentPlayer) {
                cleanupPendingTarget(pending);
                return;
            }
            if (error != null || result == null || !result.isSuccessful()) {
                cleanupPendingTarget(pending);
                if (error == null && result != null && source != null
                        && result.getStatus() != com.velocitypowered.api.proxy.ConnectionRequestBuilder.Status.CONNECTION_IN_PROGRESS
                        && currentPlayer.getCurrentServer().orElse(null) == source) {
                    abortTransferSave(pending, requestId);
                }
                logger.warn("Transfer of {} to {} failed after save confirmation",
                        pending.player().getUsername(), pending.destination().getServerInfo().getName(), error);
                 notifyTransferFailure(pending, Messages.text("network-listener.failed-target-connect"));
                return;
            }
            if (pending.completionMessage() != null) {
                sendMessageToPlayer(pending.requesterName(), pending.completionMessage());
            }
            logger.info("Transfer of {} to {} completed after save confirmation", pending.player().getUsername(),
                    pending.destination().getServerInfo().getName());
        });
    }

    private void abortTransferSave(PendingTransfer pending, String requestId) {
        UUID playerUuid = pending.player().getUniqueId();
        String cancellation = saveCancellation(playerUuid, requestId);
        String sector = pending.saveSource() == null ? null : pending.saveSource().getServerInfo().getName();
        String snapshotKey = "player:data:" + playerUuid;
        transferRequestSequencer.submit(playerUuid, () -> redisManager.executeAsync(jedis -> jedis.eval(
                ABORT_TRANSFER_SAVE_SCRIPT,
                java.util.List.of("player:transfer_save_request:" + playerUuid, snapshotKey + ":request", snapshotKey),
                java.util.List.of(requestId, RedisChannels.SAVE_PLAYER_DATA, cancellation, sector == null ? "redis" : "netty"))))
                .thenCompose(result -> sendNettyCancellation(sector, cancellation, result))
                .exceptionally(error -> {
                    logger.warn("Could not cancel saved transfer {} for {}", requestId, playerUuid, error);
                    return null;
                });
    }

    private static String saveCancellation(UUID player, String requestId) {
        JsonObject cancellation = new JsonObject();
        cancellation.addProperty("requestId", requestId);
        cancellation.addProperty("uuid", player.toString());
        cancellation.addProperty("cancelled", true);
        return cancellation.toString();
    }

    private CompletableFuture<Void> sendNettyCancellation(String sector, String cancellation, Object cleaned) {
        if (sector == null || !(cleaned instanceof Number status) || status.longValue() != 1L)
            return CompletableFuture.completedFuture(null);
        return sectorStats.sendNotice(SectorQuery.Kind.TRANSFER_SAVE, cancellation, Set.of(sector)).thenAccept(sent -> {
            if (sent != 1) throw new IllegalStateException("Cancellation could not reach " + sector);
        });
    }

    private void notifyTransferFailure(PendingTransfer pending, String message) {
        if (pending.requesterName() != null
                && !pending.requesterName().equalsIgnoreCase(pending.player().getUsername())) {
            sendMessageToPlayer(pending.requesterName(), message);
        } else {
            Player current = proxy.getPlayer(pending.player().getUniqueId()).orElse(null);
            if (current == pending.player()) current.sendMessage(lc(message));
        }
    }

    private void cleanupPendingTarget(PendingTransfer pending) {
        if (pending.cleanupKey() == null) {
            return;
        }
        redisManager.executeAsync(jedis -> jedis.eval(DELETE_PENDING_TARGET_SCRIPT,
                        java.util.List.of(pending.cleanupTokenKey(), pending.cleanupKey()),
                        java.util.List.of(pending.cleanupToken(), pending.cleanupValue())))
                .exceptionally(error -> {
                    logger.warn("Could not clear pending transfer key {}", pending.cleanupKey(), error);
                    return null;
                });
    }

    private void clearSaveRequestToken(UUID playerUuid, String requestId) {
        String key = "player:transfer_save_request:" + playerUuid;
        transferRequestSequencer.submit(playerUuid, () -> redisManager.executeAsync(jedis ->
                        jedis.eval(CLEAR_SAVE_REQUEST_SCRIPT,
                                java.util.List.of(key), java.util.List.of(requestId))))
                .exceptionally(error -> {
                    logger.warn("Could not clear transfer save token for {}", playerUuid, error);
                    return null;
                });
    }

    void cancelPendingTransfer(UUID playerUuid) {
        String requestId = pendingTransferByPlayer.remove(playerUuid);
        if (requestId == null) return;
        PendingTransfer pending = pendingTransfers.remove(requestId);
        clearSaveRequestToken(playerUuid, requestId);
        if (pending != null) cleanupPendingTarget(pending);
    }

    private void handleGuiDataRequest(JsonObject data) {
        String uuid = data.has("uuid") && data.get("uuid").isJsonPrimitive()
                ? data.get("uuid").getAsString() : null;
        if (uuid == null || uuid.length() > 36) {
            logger.warn("Ignoring sector GUI request with invalid UUID");
            return;
        }
        try {
            UUID.fromString(uuid);
        } catch (IllegalArgumentException invalidUuid) {
            logger.warn("Ignoring sector GUI request with invalid UUID");
            return;
        }
        String response = sectorGui();
        redisManager.executeAsync(jedis -> jedis.publish(RedisChannels.GUI_DATA_RESPONSE_PREFIX + uuid, response))
                .exceptionally(error -> {
                    logger.error("Could not publish sector GUI data for {}", uuid, error);
                    return null;
                });
    }

    String handleQuery(String sourceSector, SectorQuery query) {
        return switch (query.kind()) {
            case ONLINE_UUID -> proxy.getPlayer(query.argument())
                    .map(player -> player.getUniqueId().toString()).orElse("");
            case PLAYER_SECTOR -> {
                if (sectorStats.readsRedis()) throw new IllegalStateException("Netty player lookup is disabled");
                yield proxy.getPlayer(query.argument()).flatMap(Player::getCurrentServer)
                        .map(connection -> connection.getServerInfo().getName()).orElse("");
            }
            case SECTOR_GUI -> {
                var player = proxy.getPlayer(UUID.fromString(query.argument())).orElseThrow();
                if (!player.getCurrentServer().map(connection -> sourceSector.equals(connection.getServerInfo().getName())).orElse(false)) {
                    throw new IllegalStateException("Player is no longer on the requesting sector");
                }
                yield sectorGui();
            }
            case GUILD_CHANGED -> {
                if (!query.argument().startsWith(sourceSector + ":"))
                    throw new IllegalArgumentException("Invalid sector for guild change");
                yield Integer.toString(sectorStats.relay(query));
            }
            case TPA_REQUEST, TPA_ACCEPT -> {
                if (sectorStats.readsRedis()) throw new IllegalStateException("Netty TPA unavailable");
                var data = gson.fromJson(query.argument(), JsonObject.class);
                if (query.kind() == SectorQuery.Kind.TPA_REQUEST) {
                    validatePlayerName(data, "requester");
                    validatePlayerName(data, "target");
                    handleTpaRequest(data, sourceSector);
                } else {
                    validatePlayerName(data, "accepter");
                    TpaLocation.parse(data.getAsJsonObject("location"));
                    handleTpaAccept(data, sourceSector);
                }
                yield "1";
            }
            case ADMIN_TP_LOCATION -> {
                if (sectorStats.readsRedis()) throw new IllegalStateException("Netty admin teleport unavailable");
                acceptNettyAdminLocation(sourceSector, gson.fromJson(query.argument(), JsonObject.class));
                yield "1";
            }
            case TRANSFER_SAVE_ACK -> {
                if (sectorStats.readsRedis()) throw new IllegalStateException("Netty save acknowledgement unavailable");
                handleSaveAcknowledgement(gson.fromJson(query.argument(), JsonObject.class), sourceSector);
                yield "1";
            }
            case SUMMON_REQUEST, SEND_REQUEST -> {
                if (sectorStats.readsRedis()) throw new IllegalStateException("Netty admin transfer unavailable");
                var data = gson.fromJson(query.argument(), JsonObject.class);
                validatePlayerName(data, "targetName");
                if (query.kind() == SectorQuery.Kind.SUMMON_REQUEST) {
                    if (!sourceSector.equals(data.get("adminServer").getAsString()))
                        throw new IllegalArgumentException("Invalid summon source");
                    handleSummonRequest(data, sourceSector);
                } else {
                    if (!data.get("targetSector").getAsString().matches("[A-Za-z0-9_-]{1,64}"))
                        throw new IllegalArgumentException("Invalid forced sector");
                    if (data.get("requesterName").getAsString().length() > 128)
                        throw new IllegalArgumentException("Invalid forced transfer sender");
                    handleSendRequest(data, sourceSector);
                }
                yield "1";
            }
            case WEATHER, TIME, RELOAD_MESSAGES, DEATH, WAYPOINT, GUILD_DELETED, ALERT, GLOBAL_SPAWN_CHANGED ->
                    Integer.toString(sectorStats.relay(query));
            case SHUTDOWN_ACTION, SHUTDOWN_ACK, MODERATION, MAINTENANCE, SECTOR_TRANSFER, TPA_LOCAL, TPA_WARMUP,
                 ADMIN_TP_REQUEST, ADMIN_TP_LOOKUP, TRANSFER_SAVE, TRANSFER_SESSION, DURABLE_SEAM, DURABLE_RETURN, DURABLE_ADMIN_SAVE ->
                    throw new IllegalArgumentException("Unexpected proxy control request");
        };
    }

    private static void validatePlayerName(JsonObject data, String field) {
        var element = data.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()
                || !element.getAsString().matches("[A-Za-z0-9_]{1,16}"))
            throw new IllegalArgumentException("Invalid TPA player name: " + field);
    }

    private ServerConnection requireCommandSource(Player player, String sector) {
        return player.getCurrentServer().filter(connection -> sector.equals(connection.getServerInfo().getName()))
                .orElseThrow(() -> new IllegalStateException("Player left the command's source sector"));
    }

    private boolean isCurrent(ServerConnection connection, Player player) {
        return proxy.getPlayer(player.getUniqueId()).orElse(null) == player && player.getCurrentServer().orElse(null) == connection;
    }

    private String sectorGui() {
        JsonArray responseArray = new JsonArray();
        int includedServers = 0;
        for (RegisteredServer server : proxy.getAllServers()) {
            if (includedServers++ >= 54) break;
            String serverName = server.getServerInfo().getName();
            JsonObject serverData = new JsonObject();
            serverData.addProperty("name", serverName);
            Set<String> players = onlinePlayersListener.getOnlinePlayersInSector(serverName);
            JsonObject stats = sectorStats.get(serverName);
            if (!players.isEmpty() || stats != null) {
                serverData.addProperty("isOnline", true);
                serverData.addProperty("players", players.size());
                serverData.addProperty("tps", safeTps(stats));
                serverData.addProperty("ram", safeRam(stats));
            } else {
                serverData.addProperty("isOnline", false);
            }
            responseArray.add(serverData);
        }
        return responseArray.toString();
    }

    private static String safeTps(JsonObject stats) {
        if (stats == null || !stats.has("tps") || stats.get("tps").isJsonNull()) return "?.??";
        try {
            String value = stats.get("tps").getAsString();
            return value.length() <= 16 ? value : "?.??";
        } catch (RuntimeException malformed) {
            return "?.??";
        }
    }

    private static int safeRam(JsonObject stats) {
        if (stats == null || !stats.has("ram") || !stats.get("ram").isJsonPrimitive()) return 0;
        try {
            int value = stats.get("ram").getAsInt();
            return Math.max(0, Math.min(value, 1_000_000));
        } catch (RuntimeException malformed) {
            return 0;
        }
    }



    private void sendMessageToPlayer(String playerName, String message) {
        if (!sectorStats.readsRedis()) {
            proxy.getPlayer(playerName).ifPresent(player -> player.sendMessage(lc(message)));
            return;
        }
        SendMessagePacket packet = new SendMessagePacket(playerName, message);
        JsonCodec<SendMessagePacket> codec = new JsonCodec<>(SendMessagePacket.class);
        String payload = codec.encode(packet);
        redisManager.executeAsync(jedis -> {
                    new RedisPacketPublisher().publish(jedis, RedisChannels.PACKET, packet, payload);
                    return null;
                })
                .exceptionally(error -> {
                    logger.warn("Could not send message to {} via Redis", playerName, error);
                    return null;
                });

    }
    private Component g(String s) { // gray
        return Component.text(s, NamedTextColor.GRAY);
    }

    private Component y(String s) { // yellow
        return Component.text(s, NamedTextColor.YELLOW);
    }

    private Component r(String s) { // red
        return Component.text(s, NamedTextColor.RED);
    }

    private Component gr(String s) { // green
        return Component.text(s, NamedTextColor.GREEN);
    }
    private Component prefixTpa() {
        return g("[")
                .append(gr(Messages.text("network-listener.tpa")))
                .append(g("] "));
    }


}
