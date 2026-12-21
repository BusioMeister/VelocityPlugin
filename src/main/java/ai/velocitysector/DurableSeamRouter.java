package ai.velocitysector;

import ai.aisector.shared.database.SectorTransfers;
import ai.aisector.shared.net.SectorQuery;
import ai.aisector.shared.net.SectorTransferRequest;
import com.google.gson.JsonObject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import org.slf4j.Logger;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Coordinates only the opt-in GameWest/GameEast inventory-preserving seam. */
final class DurableSeamRouter {
    private static final Set<String> GAME = Set.of("GameWest", "GameEast");
    private record Source(Player player, ServerConnection connection, UUID generation) {}

    private final ProxyServer proxy;
    private final SectorTransfers transfers;
    private final SectorStatistics transport;
    private final PlayerSectorPersistence persistence;
    private final Logger logger;
    private final ConcurrentHashMap<UUID, Source> sources = new ConcurrentHashMap<>();

    DurableSeamRouter(ProxyServer proxy, SectorTransfers transfers, SectorStatistics transport,
                      PlayerSectorPersistence persistence, Logger logger) {
        this.proxy = proxy;
        this.transfers = transfers;
        this.transport = transport;
        this.persistence = persistence;
        this.logger = logger;
    }

    String sourceSession(String sector, UUID uuid) {
        if (!GAME.contains(sector)) throw new IllegalArgumentException("Invalid seam source");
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
            if (transfer != null && (transfer.phase() == SectorTransfers.Phase.ROUTING
                    || transfer.phase() == SectorTransfers.Phase.CLAIMED)
                    && allowed(transfer.route().source(), transfer.route().destination(), transfer.route().exit())) {
                return CompletableFuture.completedFuture(transfer.route().destination());
            }
            return persistence.loadAndUpdate(uuid, name);
        });
    }

    CompletableFuture<String> dispatch(String sector, SectorTransferRequest request) {
        var source = sources.get(request.player());
        var destination = proxy.getServer(request.destination()).orElse(null);
        if (!allowed(sector, request.destination(), request.exit()) || source == null || destination == null
                || !sector.equals(source.connection.getServerInfo().getName()) || !current(source)) {
            return CompletableFuture.completedFuture("rejected");
        }
        var route = new SectorTransfers.Route(request.player(), request.operation(), source.generation,
                sector, request.destination(), request.exit());
        return transport.durableSeamsAvailable(sector, request.destination())
                .thenCompose(ready -> ready && current(source) ? transfers.startRouting(route) : CompletableFuture.completedFuture(false))
                .thenCompose(started -> started
                        ? transport.durableSeamsAvailable(sector, request.destination())
                                .thenCompose(ready -> connect(route, source, destination, ready))
                        : CompletableFuture.completedFuture("rejected"));
    }

    private CompletableFuture<String> connect(SectorTransfers.Route route, Source source,
                                              com.velocitypowered.api.proxy.server.RegisteredServer destination, boolean ready) {
            if (!ready || !current(source)) return transfers.cancelFailedRoute(route).thenApply(ignored -> "rejected");
            source.player.createConnectionRequest(destination).connect().whenComplete((result, error) -> {
                if (error == null && result != null && result.isSuccessful()) {
                    persistence.saveLastSector(route.player(), source.player.getUsername(), route.destination())
                            .exceptionally(saveError -> {
                                logger.warn("Could not save sector for seam {}", route.operation(), saveError);
                                return null;
                            });
                    return;
                }
                if (error == null && result != null && current(source)
                        && result.getStatus() != com.velocitypowered.api.proxy.ConnectionRequestBuilder.Status.CONNECTION_IN_PROGRESS)
                    cancelAtSource(route, source);
                else logger.warn("Seam {} has an uncertain connection result", route.operation(), error);
            });
            return CompletableFuture.completedFuture("dispatched");
    }

    private void cancelAtSource(SectorTransfers.Route route, Source source) {
        transfers.cancelFailedRoute(route).thenCompose(cancelled -> {
            if (!cancelled || !current(source)) return CompletableFuture.completedFuture(0);
            var notice = new JsonObject();
            notice.addProperty("uuid", route.player().toString());
            notice.addProperty("requestId", route.operation().toString());
            notice.addProperty("cancelled", true);
            return transport.sendNotice(SectorQuery.Kind.TRANSFER_SAVE, notice.toString(), Set.of(route.source()));
        }).exceptionally(error -> {
            logger.warn("Could not confirm cancellation of seam {}", route.operation(), error);
            return 0;
        });
    }

    private boolean current(Source source) {
        return proxy.getPlayer(source.player.getUniqueId()).orElse(null) == source.player
                && source.player.getCurrentServer().orElse(null) == source.connection;
    }

    static boolean allowed(String source, String destination, String exit) {
        return SectorTransferRequest.isGameSeam(source, destination, exit);
    }
}
