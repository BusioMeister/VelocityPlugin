package ai.velocitysector;

import ai.aisector.shared.net.SectorTelemetry;
import ai.aisector.shared.net.PlayerPresence;
import ai.aisector.shared.net.SectorQuery;
import ai.aisector.shared.net.SectorNotice;
import ai.aisector.shared.net.TelemetryServer;
import ai.aisector.shared.net.TelemetrySettings;
import com.google.gson.JsonObject;
import com.velocitypowered.api.proxy.ProxyServer;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;

final class SectorStatistics implements AutoCloseable {
    private record Sample(JsonObject data, long received) {}
    private final Map<String, Sample> netty = new ConcurrentHashMap<>();
    private final Logger logger;
    private final ProxyServer proxy;
    private final TelemetryServer server;
    private volatile java.util.function.BiFunction<String, SectorQuery, CompletableFuture<String>> queries = (sector, query) -> {
        throw new IllegalStateException("Sector queries not ready");
    };

    SectorStatistics(Path directory, ProxyServer proxy, OnlinePlayersListener presence, Logger logger)
            throws IOException, CertificateException {
        this.logger = logger;
        this.proxy = proxy;
        var settings = new TelemetrySettings(directory);
        var endpoint = settings.endpoint();
        var address = endpoint.getAddress();
        if (address == null || !(address.isLoopbackAddress() || address.isSiteLocalAddress())) {
            throw new IllegalArgumentException("Sector Netty requires a private bind address");
        }
        Map<X509Certificate, String> identities = new HashMap<>();
        for (var registered : proxy.getAllServers()) {
            String name = registered.getServerInfo().getName();
            if (identities.putIfAbsent(settings.sectorCertificate(name), name) != null) {
                throw new IllegalArgumentException("Each sector needs a different certificate: " + name);
            }
        }
        if (identities.isEmpty()) throw new IllegalArgumentException("No sectors registered for Netty");
        server = new TelemetryServer(endpoint, settings.tls(true), identities, this::fromNetty,
                presence::acceptNetty,
                (sector, query) -> queries.apply(sector, query));
        logger.info("Sector telemetry on {}", server.address());
    }

    CompletableFuture<Boolean> durableSeamsAvailable(String source, String destination, int version) {
        return server.durableSeamsAvailable(source, destination, version);
    }

    void routeQueries(java.util.function.BiFunction<String, SectorQuery, CompletableFuture<String>> handler) { queries = handler; }

    int relay(SectorQuery notice) {
        return server.relay(new SectorNotice(notice.kind(), notice.argument()));
    }

    CompletableFuture<Integer> sendNotice(SectorQuery.Kind kind, String payload, java.util.Set<String> sectors) {
        return server.send(new SectorNotice(kind, payload), sectors);
    }

    void publishPresence(java.util.Set<String> players) {
        if (players.size() <= PlayerPresence.MAX_GLOBAL) server.broadcast(new PlayerPresence(players));
        server.broadcastVanish((sector, uuid) -> proxy.getPlayer(uuid)
                .filter(player -> player.getCurrentServer().map(connection -> connection.getServerInfo().getName())
                        .filter(sector::equals).isPresent())
                .map(com.velocitypowered.api.proxy.Player::getUsername).orElse(null));
    }

    private void fromNetty(String sector, SectorTelemetry telemetry) {
        JsonObject data = new JsonObject();
        data.addProperty("tps", String.format(Locale.ROOT, "%.2f", telemetry.tps()));
        data.addProperty("ram", telemetry.heapUsedMiB());
        if (netty.put(sector, new Sample(data, System.nanoTime())) == null)
            logger.info("Netty telemetry received from sector {}", sector);
    }

    JsonObject get(String sector) {
        Sample sample = netty.get(sector);
        if (sample == null || System.nanoTime() - sample.received >= TelemetryServer.SAMPLE_TTL_NANOS)
            return null;
        return sample.data;
    }

    @Override public void close() {
        server.close();
    }
}
