package ai.velocitysector;

import ai.aisector.shared.net.SectorQuery;
import ai.aisector.shared.net.SectorTransferRequest;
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
import org.slf4j.Logger;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

final class NetworkListener {

    private final ProxyServer proxy;
    private final OnlinePlayersListener onlinePlayersListener;
    private final Map<UUID, PendingTpaRequest> tpaRequests;
    private final Logger logger;
    private final SpawnExitGate spawnExitGate;

    private final Gson gson = new Gson();
    private final SectorStatistics sectorStats;
    private final DurableSeamRouter durableTransfers;
    private final Map<UUID, AdminLookup> adminLookups = new ConcurrentHashMap<>();
    private record AdminLookup(UUID id, Player admin, ServerConnection source, Player target, ServerConnection destination) {
        boolean current() {
            return admin.getCurrentServer().orElse(null) == source && target.getCurrentServer().orElse(null) == destination;
        }
    }


    NetworkListener(ProxyServer proxy,
                           Map<UUID, PendingTpaRequest> tpaRequests,
                           OnlinePlayersListener onlinePlayersListener, Logger logger, SpawnExitGate spawnExitGate,
                           SectorStatistics sectorStats, DurableSeamRouter durableTransfers) {
        this.proxy = proxy;
        this.onlinePlayersListener = onlinePlayersListener;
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

        Player admin = adminOpt.get();
        RegisteredServer targetServer = targetServerOpt.get();
        UUID targetId = UUID.fromString(data.get("targetUUID").getAsString());
        if (proxy.getPlayer(targetId).flatMap(Player::getCurrentServer)
                .filter(connection -> connection.getServer().equals(targetServer)).isEmpty()) {
            admin.sendMessage(lc(Messages.text("network-listener.gracz-zmienil-sektor-sprobuj-ponownie")));
            return;
        }
        requestAdminTransfer(admin, targetServer, SectorTransferRequest.ADMIN_TP,
                locationJson.toString(), admin.getUsername(), null, lookup::current);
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
        if (!isCurrent(source, player))
            return CompletableFuture.failedFuture(new IllegalStateException("TPA requester changed sector"));
        return sectorStats.sendNotice(kind, payload, Set.of(sector)).thenAccept(sent -> {
            if (sent != 1) throw new IllegalStateException("Netty sector unavailable: " + sector);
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

        requestAdminTransfer(target, adminServer, SectorTransferRequest.ADMIN_SUMMON,
                adminLocation.toString(), administrator.getUsername(), null,
                () -> isCurrent(verifiedSource, administrator));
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

        String confirmation = Messages.text("network-listener.sent-player", targetName, targetSectorName);
        requestAdminTransfer(targetPlayer, serverOpt.get(), SectorTransferRequest.ADMIN_SEND, null, requesterName,
                confirmation, () -> verifiedSource == null || isCurrent(verifiedSource, requester));
    }

    private void requestAdminTransfer(Player player, RegisteredServer destination, String kind, String location,
                                      String requester, String confirmation, java.util.function.BooleanSupplier commandCurrent) {
        String source = player.getCurrentServer().map(connection -> connection.getServerInfo().getName()).orElse("");
        if (!SectorTransferRequest.isAdminRoute(source, destination.getServerInfo().getName(), kind)) {
            if (source.equals(destination.getServerInfo().getName()) && confirmation != null)
                sendMessageToPlayer(requester, confirmation);
            else sendMessageToPlayer(requester, Messages.text("network-listener.failed-target-connect"));
            return;
        }
        durableTransfers.requestAdminSave(player, destination, kind, location, commandCurrent).whenComplete((ignored, error) -> {
            if (error == null) {
                if (confirmation != null) sendMessageToPlayer(requester, confirmation);
            } else {
                logger.warn("Administrative transfer of {} could not be confirmed", player.getUsername(), error);
                sendMessageToPlayer(requester, Messages.text("network-listener.failed-player-save"));
            }
        });
    }

    String handleQuery(String sourceSector, SectorQuery query) {
        return switch (query.kind()) {
            case ONLINE_UUID -> proxy.getPlayer(query.argument())
                    .map(player -> player.getUniqueId().toString()).orElse("");
            case PLAYER_SECTOR -> {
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
                acceptNettyAdminLocation(sourceSector, gson.fromJson(query.argument(), JsonObject.class));
                yield "1";
            }
            case SUMMON_REQUEST, SEND_REQUEST -> {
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
            case SHUTDOWN_ACTION, SHUTDOWN_ACK, MODERATION, MAINTENANCE, TPA_LOCAL, TPA_WARMUP,
                  ADMIN_TP_REQUEST, ADMIN_TP_LOOKUP, TRANSFER_CANCEL, TRANSFER_SESSION, DURABLE_SEAM, DURABLE_RETURN, DURABLE_ADMIN_SAVE ->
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
        proxy.getPlayer(playerName).ifPresent(player -> player.sendMessage(lc(message)));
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
