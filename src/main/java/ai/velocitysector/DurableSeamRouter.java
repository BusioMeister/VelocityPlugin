package ai.velocitysector;

import ai.aisector.shared.database.SectorTransfers;
import ai.aisector.shared.net.SectorQuery;
import ai.aisector.shared.net.SectorTelemetry;
import ai.aisector.shared.net.SectorTransferRequest;
import com.google.gson.JsonObject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import org.slf4j.Logger;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Coordinates opted-in boundary crossings and respawns in the locked Spawn layout. */
final class DurableSeamRouter {
    private static final Set<String> GAME = Set.of("GameWest", "GameEast");
    private record Source(Player player, ServerConnection connection, UUID generation) {}
    private record AdminSave(CompletableFuture<Void> result, BooleanSupplier commandCurrent) {
        boolean active() { return !result.isDone() && commandCurrent.getAsBoolean(); }
    }

    private final ProxyServer proxy;
    private final SectorTransfers transfers;
    private final SectorStatistics transport;
    private final PlayerSectorPersistence persistence;
    private final SpawnExitGate spawnExitGate;
    private final Logger logger;
    private final ConcurrentHashMap<UUID, Source> sources = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, AdminSave> administrative = new ConcurrentHashMap<>();

    DurableSeamRouter(ProxyServer proxy, SectorTransfers transfers, SectorStatistics transport,
                      PlayerSectorPersistence persistence, SpawnExitGate spawnExitGate, Logger logger) {
        this.proxy = proxy;
        this.transfers = transfers;
        this.transport = transport;
        this.persistence = persistence;
        this.spawnExitGate = spawnExitGate;
        this.logger = logger;
    }

    String sourceSession(String sector, UUID uuid) {
        if (!GAME.contains(sector) && !"Spawn".equals(sector)) throw new IllegalArgumentException("Invalid transfer source");
        var player = proxy.getPlayer(uuid).orElseThrow();
        var connection = player.getCurrentServer().filter(current -> sector.equals(current.getServerInfo().getName())).orElseThrow();
        return sources.compute(uuid, (ignored, previous) ->
                previous != null && previous.connection == connection ? previous : new Source(player, connection, UUID.randomUUID()))
                .generation.toString();
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        var player = event.getPlayer();
        sources.computeIfPresent(player.getUniqueId(), (uuid, source) -> source.player == player ? null : source);
    }

    CompletableFuture<String> initialRoute(UUID uuid, String name) {
        return transfers.read(uuid).thenCompose(transfer -> {
            String recorded = reconnectSector(transfer, spawnExitGate.requiresDurableTransfers());
            if (recorded != null) return CompletableFuture.completedFuture(recorded);
            return persistence.loadAndUpdate(uuid, name);
        });
    }

    static String reconnectSector(SectorTransfers.Transfer transfer, boolean durableOnly) {
        if (transfer == null) return null;
        var route = transfer.route();
        if (!allowed(route.source(), route.destination(), route.exit())) return null;
        return switch (transfer.phase()) {
            case ROUTING, CLAIMED -> route.destination();
            case COMPLETED -> durableOnly ? route.destination() : null;
            case PREPARED, CANCELLED -> durableOnly ? route.source() : null;
        };
    }

    CompletableFuture<Void> requestAdminSave(Player player, RegisteredServer destination, String kind, String target,
                                             BooleanSupplier commandCurrent) {
        UUID uuid = player.getUniqueId();
        var connection = player.getCurrentServer().orElse(null);
        if (connection == null) return CompletableFuture.failedFuture(new IllegalStateException("Player has no save source"));
        String source = connection.getServerInfo().getName();
        String targetSector = destination.getServerInfo().getName();
        if (!SectorTransferRequest.isAdminRoute(source, targetSector, kind))
            return CompletableFuture.failedFuture(new IllegalStateException("Administrative route is unavailable"));
        UUID operation = UUID.randomUUID();
        final UUID sourceGeneration;
        try {
            sourceGeneration = UUID.fromString(sourceSession(source, uuid));
        } catch (java.util.NoSuchElementException disconnected) {
            return CompletableFuture.failedFuture(disconnected);
        }
        var route = new SectorTransfers.Route(uuid, operation, sourceGeneration, source, targetSector, kind);
        var owner = sources.get(uuid);
        if (owner == null || owner.player != player || owner.connection != connection || !owner.generation.equals(route.sourceSession()))
            return CompletableFuture.failedFuture(new IllegalStateException("Player changed sessions before transfer"));
        var request = new SectorTransferRequest(uuid, targetSector, kind, operation);
        var payload = new SectorTransfers.Payload(null, target, null);
        var result = new CompletableFuture<Void>();
        var admin = new AdminSave(result, commandCurrent);
        administrative.put(operation, admin);
        result.orTimeout(15, TimeUnit.SECONDS).whenComplete((ignored, error) -> {
            administrative.remove(operation, admin);
            if (error == null) return;
            transfers.cancelPrepared(route).thenCompose(cancelled -> cancelled
                    ? notifyCancellation(route) : CompletableFuture.completedFuture(0)).exceptionally(cancelError -> {
                logger.warn("Administrative transfer {} could not be cancelled", operation, cancelError);
                return 0;
            });
        });
        transport.durableSeamsAvailable(source, targetSector, SectorTelemetry.ALL_ROUTES)
                .thenCompose(ready -> ready && admin.active() && current(owner)
                        ? reserveAdminSave(route, payload) : CompletableFuture.completedFuture(false))
                .thenCompose(prepared -> {
                    if (!prepared) throw new IllegalStateException("Another transfer is in progress or the destination is unavailable");
                    if (!admin.active()) {
                        return transfers.cancelPrepared(route).thenApply(ignored -> 0);
                    }
                    return transport.sendNotice(SectorQuery.Kind.DURABLE_ADMIN_SAVE, request.encode(), Set.of(source));
                }).whenComplete((sent, error) -> {
                    if (error != null) result.completeExceptionally(error);
                    else if (sent != 1) result.completeExceptionally(new IllegalStateException("Source is unavailable for transfer save"));
                });
        return result;
    }

    private CompletableFuture<Boolean> reserveAdminSave(SectorTransfers.Route route, SectorTransfers.Payload payload) {
        return transfers.read(route.player()).thenCompose(previous -> {
            if (previous == null || !previous.active())
                return transfers.prepare(route, previous == null ? null : previous.route().operation(), payload);
            if (previous.phase() == SectorTransfers.Phase.PREPARED
                    && !previous.route().sourceSession().equals(route.sourceSession()))
                return transfers.cancelPrepared(previous.route()).thenCompose(cancelled -> cancelled
                        ? transfers.prepare(route, previous.route().operation(), payload) : CompletableFuture.completedFuture(false));
            return CompletableFuture.completedFuture(false);
        });
    }

    CompletableFuture<String> dispatch(String sector, SectorTransferRequest request) {
        var source = sources.get(request.player());
        var destination = proxy.getServer(request.destination()).orElse(null);
        if (!allowed(sector, request.destination(), request.exit()) || SectorTransferRequest.RETURN_TO_SPAWN.equals(request.exit())
                || source == null || destination == null
                || !sector.equals(source.connection.getServerInfo().getName()) || !current(source)) {
            return CompletableFuture.completedFuture("rejected");
        }
        var route = new SectorTransfers.Route(request.player(), request.operation(), source.generation,
                sector, request.destination(), request.exit());
        int version = SectorTransferRequest.isGameSeam(sector, request.destination(), request.exit())
                ? SectorTelemetry.SEAMS_ONLY : SectorTelemetry.ALL_ROUTES;
        return transport.durableSeamsAvailable(sector, request.destination(), version)
                .thenCompose(ready -> ready && current(source) && adminCommandCurrent(route)
                        ? transfers.startRouting(route) : CompletableFuture.completedFuture(false))
                .thenCompose(started -> started
                         ? transport.durableSeamsAvailable(sector, request.destination(), version)
                                .thenCompose(ready -> connect(route, source, destination, ready))
                        : CompletableFuture.completedFuture("rejected"));
    }

    private CompletableFuture<String> connect(SectorTransfers.Route route, Source source,
                                              RegisteredServer destination, boolean ready) {
        if (!ready || !current(source) || !adminCommandCurrent(route))
            return transfers.cancelFailedRoute(route).thenApply(ignored -> "rejected");
        var permit = spawnExitGate.requiresPermit(route.source(), route.destination())
                ? spawnExitGate.authorize(source.player, destination) : null;
        try {
            source.player.createConnectionRequest(destination).connect().whenComplete((result, error) -> {
                if (permit != null) spawnExitGate.revoke(permit);
                if (error == null && result != null && result.isSuccessful()) {
                    persistence.saveLastSector(route.player(), source.player.getUsername(), route.destination())
                            .exceptionally(saveError -> {
                                logger.warn("Could not save sector for seam {}", route.operation(), saveError);
                                return null;
                            });
                    var admin = administrative.get(route.operation());
                    if (admin != null) admin.result().complete(null);
                    return;
                }
                boolean definitelyFailed = error == null && result != null && current(source)
                        && result.getStatus() != com.velocitypowered.api.proxy.ConnectionRequestBuilder.Status.CONNECTION_IN_PROGRESS;
                if (definitelyFailed && SectorTransferRequest.RETURN_TO_SPAWN.equals(route.exit())) {
                    // This sector never applied the inventory; reconnect will resume at Spawn.
                    source.player.disconnect(net.kyori.adventure.text.Component.text(Messages.text("network-listener.failed-target-connect")));
                } else if (definitelyFailed) {
                    cancelAtSource(route, source);
                } else {
                    logger.warn("Transfer {} has an uncertain connection result", route.operation(), error);
                }
                var admin = administrative.get(route.operation());
                if (admin != null) admin.result().completeExceptionally(
                        new IllegalStateException("Destination refused or did not confirm the transfer", error));
            });
        } catch (RuntimeException error) {
            if (permit != null) spawnExitGate.revoke(permit);
            return CompletableFuture.failedFuture(error);
        }
        return CompletableFuture.completedFuture("dispatched");
    }

    private boolean adminCommandCurrent(SectorTransfers.Route route) {
        if (!SectorTransferRequest.isAdminKind(route.exit())) return true;
        var request = administrative.get(route.operation());
        return request != null && request.active();
    }

    CompletableFuture<String> returnToSpawn(String sector, SectorTransferRequest request) {
        var player = proxy.getPlayer(request.player()).orElse(null);
        var source = player == null ? null : player.getCurrentServer().orElse(null);
        var spawn = proxy.getServer("Spawn").orElse(null);
        if (!SectorTransferRequest.isReturnToSpawn(sector, request.destination(), request.exit())
                || source == null || !sector.equals(source.getServerInfo().getName()) || spawn == null)
            return CompletableFuture.completedFuture("rejected");
        return transfers.read(request.player()).thenCompose(transfer -> {
            if (transfer == null || transfer.phase() != SectorTransfers.Phase.ROUTING
                    || !request.operation().equals(transfer.route().operation()) || !sector.equals(transfer.route().source())
                    || !request.exit().equals(transfer.route().exit()) || !request.destination().equals(transfer.route().destination()))
                return CompletableFuture.completedFuture("rejected");
            return transport.durableSeamsAvailable(sector, "Spawn", SectorTelemetry.ALL_ROUTES).thenCompose(ready ->
                    connect(transfer.route(), new Source(player, source, transfer.route().sourceSession()), spawn, ready));
        });
    }

    private void cancelAtSource(SectorTransfers.Route route, Source source) {
        transfers.cancelFailedRoute(route).thenCompose(cancelled -> {
            if (!cancelled || !current(source)) return CompletableFuture.completedFuture(0);
            return notifyCancellation(route);
        }).exceptionally(error -> {
            logger.warn("Could not confirm cancellation of seam {}", route.operation(), error);
            return 0;
        });
    }

    private CompletableFuture<Integer> notifyCancellation(SectorTransfers.Route route) {
        var notice = new JsonObject();
        notice.addProperty("uuid", route.player().toString());
        notice.addProperty("requestId", route.operation().toString());
        notice.addProperty("cancelled", true);
        return transport.sendNotice(SectorQuery.Kind.TRANSFER_SAVE, notice.toString(), Set.of(route.source()));
    }

    private boolean current(Source source) {
        return source != null && proxy.getPlayer(source.player.getUniqueId()).orElse(null) == source.player
                && source.player.getCurrentServer().orElse(null) == source.connection;
    }

    static boolean allowed(String source, String destination, String exit) {
        return SectorTransferRequest.isDurableRoute(source, destination, exit);
    }
}
