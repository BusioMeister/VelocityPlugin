package ai.velocitysector;

import ai.aisector.shared.net.SectorTelemetry;
import ai.aisector.shared.net.PlayerPresence;
import ai.aisector.shared.net.SectorQuery;
import ai.aisector.shared.net.SectorNotice;
import ai.aisector.shared.net.TelemetryServer;
import ai.aisector.shared.net.TelemetrySettings;
import ai.aisector.shared.net.TelemetrySettings.Mode;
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
import java.util.concurrent.TimeUnit;

final class SectorStatistics implements AutoCloseable {
    private record Sample(JsonObject data, long received) {}
    private final Map<String, Sample> redis = new ConcurrentHashMap<>();
    private final Map<String, Sample> netty = new ConcurrentHashMap<>();
    private final Mode mode;
    private final Logger logger;
    private final ProxyServer proxy;
    private final TelemetryServer server;
    private final OnlinePlayersListener presence;
    private final OnlinePlayersListener shadowPresence = new OnlinePlayersListener();
    private volatile java.util.function.BiFunction<String, SectorQuery, CompletableFuture<String>> queries = (sector, query) -> {
        throw new IllegalStateException("Sector queries not ready");
    };

    SectorStatistics(Path directory, ProxyServer proxy, OnlinePlayersListener presence, Logger logger)
            throws IOException, CertificateException {
        this.logger = logger;
        this.proxy = proxy;
        this.presence = presence;
        var settings = new TelemetrySettings(directory);
        mode = settings.mode();
        if (mode == Mode.REDIS) {
            server = null;
            return;
        }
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
                (sector, snapshot) -> (readsRedis() ? shadowPresence : presence).acceptNetty(sector, snapshot),
                (sector, query) -> queries.apply(sector, query));
        logger.info("Sector telemetry on {} ({})", server.address(), mode);
    }

    boolean readsRedis() { return mode != Mode.NETTY; }

    CompletableFuture<Boolean> durableSeamsAvailable(String source, String destination, int version) {
        return readsRedis() ? CompletableFuture.completedFuture(false) : server.durableSeamsAvailable(source, destination, version);
    }

    void routeQueries(java.util.function.BiFunction<String, SectorQuery, CompletableFuture<String>> handler) { queries = handler; }

    int relay(SectorQuery notice) {
        if (readsRedis()) throw new IllegalStateException("Netty broadcasts require netty mode");
        return server.relay(new SectorNotice(notice.kind(), notice.argument()));
    }

    CompletableFuture<Integer> sendNotice(SectorQuery.Kind kind, String payload, java.util.Set<String> sectors) {
        return server.send(new SectorNotice(kind, payload), sectors);
    }

    void publishPresence(java.util.Set<String> livePlayers) {
        if (server == null) return;
        var players = readsRedis() ? shadowPresence.getAllOnlinePlayers() : livePlayers;
        if (mode == Mode.SHADOW) {
            logger.debug("Global presence comparison: Redis={}, Netty={}, matching={}",
                    livePlayers.size(), players.size(), livePlayers.equals(players));
        }
        if (players.size() <= PlayerPresence.MAX_GLOBAL) server.broadcast(new PlayerPresence(players));
        if (!readsRedis()) server.broadcastVanish((sector, uuid) -> proxy.getPlayer(uuid)
                .filter(player -> player.getCurrentServer().map(connection -> connection.getServerInfo().getName())
                        .filter(sector::equals).isPresent())
                .map(com.velocitypowered.api.proxy.Player::getUsername).orElse(null));
    }

    void fromRedis(String sector, JsonObject data) {
        if (readsRedis()) store(redis, netty, sector, data);
    }

    private void fromNetty(String sector, SectorTelemetry telemetry) {
        JsonObject data = new JsonObject();
        data.addProperty("tps", String.format(Locale.ROOT, "%.2f", telemetry.tps()));
        data.addProperty("ram", telemetry.heapUsedMiB());
        store(netty, redis, sector, data);
    }

    private void store(Map<String, Sample> target, Map<String, Sample> other, String sector, JsonObject data) {
        long now = System.nanoTime();
        Sample previous = target.put(sector, new Sample(data, now));
        if (target == netty && previous == null) logger.info("Netty telemetry received from sector {}", sector);
        if (mode == Mode.SHADOW) {
            Sample counterpart = other.get(sector);
            if (counterpart != null && Math.abs(now - counterpart.received) <= TimeUnit.SECONDS.toNanos(2)) {
                boolean same = java.util.Objects.equals(data.get("tps"), counterpart.data.get("tps"))
                        && java.util.Objects.equals(data.get("ram"), counterpart.data.get("ram"));
                logger.debug("Sector telemetry comparison for {}: matching={}", sector, same);
            }
        }
    }

    JsonObject get(String sector) {
        Sample sample = (readsRedis() ? redis : netty).get(sector);
        if (sample == null || (!readsRedis() && System.nanoTime() - sample.received >= TelemetryServer.SAMPLE_TTL_NANOS))
            return null;
        return sample.data;
    }

    @Override public void close() {
        if (server != null) server.close();
    }
}
