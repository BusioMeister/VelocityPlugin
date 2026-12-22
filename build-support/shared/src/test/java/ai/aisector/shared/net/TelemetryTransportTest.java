package ai.aisector.shared.net;

import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class TelemetryTransportTest {
    private static final String PASSWORD = "test-only";
    private static final SectorTelemetry SAMPLE = new SectorTelemetry(19.8, 1024);
    @TempDir static Path temporaryDirectory;
    private static Identity proxy;
    private static Identity backend;
    private static Identity unassigned;

    private record Identity(KeyManagerFactory keys, X509Certificate certificate) {}
    private record Received(String sector, SectorTelemetry telemetry) {}

    @BeforeAll
    static void certificates() throws Exception {
        proxy = generate("localhost");
        backend = generate("GameEast");
        unassigned = generate("Unassigned");
    }

    @Test
    void acceptsOnlyAnAssignedCertificateEvenIfAnotherCertificateIsTrusted() throws Exception {
        var readings = new LinkedBlockingQueue<Received>();
        try (var server = server(new InetSocketAddress("127.0.0.1", 0), readings);
             var other = new TelemetryClient(destination(server), clientTls(unassigned), ignored -> {})) {
            assertNull(publishUntilReceived(other, readings, 1_000));
            try (var client = new TelemetryClient(destination(server), clientTls(backend), ignored -> {})) {
                assertEquals(new Received("GameEast", SAMPLE), publishUntilReceived(client, readings, 5_000));
            }
        }
    }

    @Test
    void verifiesProxyHostnameAndReconnectsAfterServerRestart() throws Exception {
        var readings = new LinkedBlockingQueue<Received>();
        try (var initial = server(new InetSocketAddress("127.0.0.1", 0), readings);
             var wrongName = new TelemetryClient(initial.address(), clientTls(backend), ignored -> {});
             var client = new TelemetryClient(destination(initial), clientTls(backend), ignored -> {})) {
            assertNull(publishUntilReceived(wrongName, readings, 1_000));
            assertNotNull(publishUntilReceived(client, readings, 5_000));
            InetSocketAddress endpoint = initial.address();
            initial.close();
            try (var restarted = server(endpoint, readings)) {
                assertEquals(new Received("GameEast", SAMPLE), publishUntilReceived(client, readings, 8_000));
            }
        }
    }

    @Test
    void exchangesPresenceInBothDirections() throws Exception {
        var readings = new LinkedBlockingQueue<Received>();
        var uploaded = new LinkedBlockingQueue<PlayerPresence>();
        var downloaded = new LinkedBlockingQueue<PlayerPresence>();
        try (var server = server(new InetSocketAddress("127.0.0.1", 0), readings, uploaded);
             var client = new TelemetryClient(destination(server), clientTls(backend), downloaded::add)) {
            assertNotNull(publishUntilReceived(client, readings, 5_000));
            var local = new PlayerPresence(Set.of("Busio", "Player2"));
            client.publish(local);
            assertEquals(local, uploaded.poll(5, TimeUnit.SECONDS));
            var global = new PlayerPresence(Set.of("Busio", "Player2", "WestPlayer"));
            server.broadcast(global);
            assertEquals(global, downloaded.poll(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void correlatesConcurrentQueriesAndReportsRefusals() throws Exception {
        var readings = new LinkedBlockingQueue<Received>();
        try (var server = server(new InetSocketAddress("127.0.0.1", 0), readings);
             var client = new TelemetryClient(destination(server), clientTls(backend), ignored -> {})) {
            assertNotNull(publishUntilReceived(client, readings, 5_000));
            var one = client.query(SectorQuery.Kind.ONLINE_UUID, "First");
            var two = client.query(SectorQuery.Kind.PLAYER_SECTOR, "Second");
            assertEquals("GameEast/First", one.get(5, TimeUnit.SECONDS));
            assertEquals("GameEast/Second", two.get(5, TimeUnit.SECONDS));
            var refused = client.query(SectorQuery.Kind.SECTOR_GUI, "00000000-0000-0000-0000-000000000001");
            var error = assertThrows(java.util.concurrent.ExecutionException.class, () -> refused.get(5, TimeUnit.SECONDS));
            assertEquals("Sector query refused", error.getCause().getMessage());
        }
    }

    @Test
    void seamSupportExpiresWithTheAuthenticatedConnection() throws Exception {
        var readings = new LinkedBlockingQueue<Received>();
        try (var server = server(new InetSocketAddress("127.0.0.1", 0), readings)) {
            try (var client = new TelemetryClient(destination(server), clientTls(backend), ignored -> {})) {
                assertNotNull(publishUntilReceived(client, readings, 5_000));
                assertFalse(server.durableSeamsAvailable("GameEast", "GameEast", SectorTelemetry.SEAMS_ONLY).get(5, TimeUnit.SECONDS));
                var seams = new SectorTelemetry(19.8, 1024, SectorTelemetry.SEAMS_ONLY);
                client.publish(seams);
                assertEquals(seams, readings.poll(5, TimeUnit.SECONDS).telemetry());
                assertTrue(server.durableSeamsAvailable("GameEast", "GameEast", SectorTelemetry.SEAMS_ONLY).get(5, TimeUnit.SECONDS));
                assertFalse(server.durableSeamsAvailable("GameEast", "GameEast", SectorTelemetry.ALL_ROUTES).get(5, TimeUnit.SECONDS));
                var allRoutes = new SectorTelemetry(19.8, 1024, SectorTelemetry.ALL_ROUTES);
                client.publish(allRoutes);
                assertEquals(allRoutes, readings.poll(5, TimeUnit.SECONDS).telemetry());
                assertTrue(server.durableSeamsAvailable("GameEast", "GameEast", SectorTelemetry.ALL_ROUTES).get(5, TimeUnit.SECONDS));
                assertFalse(server.durableSeamsAvailable("GameEast", "GameWest", SectorTelemetry.ALL_ROUTES).get(5, TimeUnit.SECONDS));
            }
            try (var replacement = new TelemetryClient(destination(server), clientTls(backend), ignored -> {})) {
                assertNotNull(publishUntilReceived(replacement, readings, 5_000));
                assertFalse(server.durableSeamsAvailable("GameEast", "GameEast", SectorTelemetry.SEAMS_ONLY).get(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void vanishRosterUsesCurrentProxyAssignmentsAndDoesNotSurviveReconnect() throws Exception {
        var readings = new LinkedBlockingQueue<Received>();
        var received = new LinkedBlockingQueue<VanishPresence>();
        UUID current = UUID.randomUUID(), moved = UUID.randomUUID();
        try (var server = server(new InetSocketAddress("127.0.0.1", 0), readings)) {
            try (var client = new TelemetryClient(destination(server), clientTls(backend), ignored -> {}, ignored -> {}, received::add)) {
                assertNotNull(publishUntilReceived(client, readings, 5_000));
                client.publish(new VanishPresence(Map.of(current, "ReportedName", moved, "Other")));
                assertEquals("GameEast/Probe", client.query(SectorQuery.Kind.ONLINE_UUID, "Probe").get(5, TimeUnit.SECONDS));
                server.broadcastVanish((sector, uuid) -> sector.equals("GameEast") && uuid.equals(current) ? "RealName" : null);
                assertEquals(new VanishPresence(Map.of(current, "RealName")), received.poll(5, TimeUnit.SECONDS));
            }
            received.clear();
            try (var client = new TelemetryClient(destination(server), clientTls(backend), ignored -> {}, ignored -> {}, received::add)) {
                assertNotNull(publishUntilReceived(client, readings, 5_000));
                server.broadcastVanish((sector, uuid) -> "RealName");
                assertEquals(new VanishPresence(Map.of()), received.poll(5, TimeUnit.SECONDS));
                client.publish(new VanishPresence(Map.of(current, "RealName")));
                assertEquals("GameEast/Probe", client.query(SectorQuery.Kind.ONLINE_UUID, "Probe").get(5, TimeUnit.SECONDS));
                server.broadcastVanish((sector, uuid) -> "RealName");
                assertEquals(new VanishPresence(Map.of(current, "RealName")), received.poll(5, TimeUnit.SECONDS));
                client.publish(new VanishPresence(Map.of()));
                assertEquals("GameEast/Probe", client.query(SectorQuery.Kind.ONLINE_UUID, "Probe").get(5, TimeUnit.SECONDS));
                server.broadcastVanish((sector, uuid) -> "RealName");
                assertEquals(new VanishPresence(Map.of()), received.poll(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void transferClaimDoesNotBlockOtherRequestsAndRepliesOnlyAfterCompletion() throws Exception {
        var readings = new LinkedBlockingQueue<Received>();
        var accepted = new LinkedBlockingQueue<String>();
        var claim = new CompletableFuture<String>();
        var request = new SectorTransferRequest(UUID.randomUUID(), "GameWest", "-", UUID.randomUUID());
        try (var server = asyncServer(new InetSocketAddress("127.0.0.1", 0), readings, new LinkedBlockingQueue<>(),
                     (sector, query) -> {
                          if (query.kind() == SectorQuery.Kind.DURABLE_SEAM) {
                             accepted.add(sector + "/" + query.argument());
                             return claim;
                         }
                         return CompletableFuture.completedFuture("probe");
                     });
             var client = new TelemetryClient(destination(server), clientTls(backend), ignored -> {})) {
            assertNotNull(publishUntilReceived(client, readings, 5_000));
             var dispatch = client.query(SectorQuery.Kind.DURABLE_SEAM, request.encode());
            assertEquals("GameEast/" + request.encode(), accepted.poll(5, TimeUnit.SECONDS));
            assertFalse(dispatch.isDone());
            assertEquals("probe", client.query(SectorQuery.Kind.PLAYER_SECTOR, "Player").get(5, TimeUnit.SECONDS));
            claim.complete("dispatched");
            assertEquals("dispatched", dispatch.get(5, TimeUnit.SECONDS));
             var invalid = client.query(SectorQuery.Kind.DURABLE_SEAM, request.encode() + ":extra");
            assertThrows(java.util.concurrent.ExecutionException.class, () -> invalid.get(5, TimeUnit.SECONDS));
            assertNull(accepted.poll());
        }
    }

    @Test
    void relaysOnlyAnAllowlistedNoticeAndAcknowledgesTheEnqueuedWrite() throws Exception {
        var readings = new LinkedBlockingQueue<Received>();
        var notices = new LinkedBlockingQueue<SectorNotice>();
        var activeServer = new java.util.concurrent.atomic.AtomicReference<TelemetryServer>();
        try (var server = server(new InetSocketAddress("127.0.0.1", 0), readings, new LinkedBlockingQueue<>(),
                     (sector, query) -> Integer.toString(activeServer.get().relay(new SectorNotice(query.kind(), query.argument()))));
             var client = new TelemetryClient(destination(server), clientTls(backend), ignored -> {}, notices::add)) {
            activeServer.set(server);
            assertNotNull(publishUntilReceived(client, readings, 5_000));
            String waypoint = "HERO|Prośba o pomoc";
            assertEquals("1", client.query(SectorQuery.Kind.WAYPOINT, waypoint).get(5, TimeUnit.SECONDS));
            assertEquals(new SectorNotice(SectorQuery.Kind.WAYPOINT, waypoint), notices.poll(5, TimeUnit.SECONDS));
            assertEquals("1", client.query(SectorQuery.Kind.GLOBAL_SPAWN_CHANGED, "changed").get(5, TimeUnit.SECONDS));
            assertEquals(new SectorNotice(SectorQuery.Kind.GLOBAL_SPAWN_CHANGED, "changed"), notices.poll(5, TimeUnit.SECONDS));
            var denied = client.query(SectorQuery.Kind.ONLINE_UUID, "First");
            assertThrows(java.util.concurrent.ExecutionException.class, () -> denied.get(5, TimeUnit.SECONDS));
            assertNull(notices.poll());
        }
    }

    @Test
    void routesCheckpointToTheAssignedSectorAndReceivesItsAck() throws Exception {
        var readings = new LinkedBlockingQueue<Received>();
        var replies = new LinkedBlockingQueue<String>();
        var attempt = java.util.UUID.randomUUID();
        try (var server = server(new InetSocketAddress("127.0.0.1", 0), readings, new LinkedBlockingQueue<>(),
                     (sector, query) -> {
                          if (query.kind() != SectorQuery.Kind.SHUTDOWN_ACK)
                             throw new IllegalArgumentException();
                         replies.add(sector + "/" + query.argument());
                         return "ok";
                     })) {
            var received = new LinkedBlockingQueue<SectorNotice>();
            try (var client = new TelemetryClient(destination(server), clientTls(backend), ignored -> {}, received::add)) {
                assertNotNull(publishUntilReceived(client, readings, 5_000));
                var freeze = new SectorNotice(SectorQuery.Kind.SHUTDOWN_ACTION, "freeze:" + attempt);
                assertEquals(0, server.send(freeze, Set.of("GameWest")).get(5, TimeUnit.SECONDS));
                assertEquals(1, server.send(freeze, Set.of("GameEast")).get(5, TimeUnit.SECONDS));
                assertEquals(freeze, received.poll(5, TimeUnit.SECONDS));
                String acknowledgement = "freeze:" + attempt + ":ready";
                assertEquals("ok", client.query(SectorQuery.Kind.SHUTDOWN_ACK, acknowledgement).get(5, TimeUnit.SECONDS));
                assertEquals("GameEast/" + acknowledgement, replies.poll(5, TimeUnit.SECONDS));
                var warmup = new SectorNotice(SectorQuery.Kind.TPA_WARMUP, "{\"requesterName\":\"First\"}");
                assertEquals(0, server.send(warmup, Set.of("GameWest")).get(5, TimeUnit.SECONDS));
                assertEquals(1, server.send(warmup, Set.of("GameEast")).get(5, TimeUnit.SECONDS));
                assertEquals(warmup, received.poll(5, TimeUnit.SECONDS));
                 String saveRequest = "{\"requestId\":\"" + attempt + "\",\"cancelled\":true}";
                 var save = new SectorNotice(SectorQuery.Kind.TRANSFER_CANCEL, saveRequest);
                assertEquals(1, server.send(save, Set.of("GameEast")).get(5, TimeUnit.SECONDS));
                assertEquals(save, received.poll(5, TimeUnit.SECONDS));
                assertThrows(IllegalArgumentException.class, () -> ShutdownSignal.parse("save:" + attempt + ":ready", true));
            }
        }
    }

    private static Received publishUntilReceived(TelemetryClient client, LinkedBlockingQueue<Received> readings,
                                                 long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            client.publish(SAMPLE);
            Received reading = readings.poll(50, TimeUnit.MILLISECONDS);
            if (reading != null) return reading;
        }
        return null;
    }

    private static InetSocketAddress destination(TelemetryServer server) {
        return new InetSocketAddress("localhost", server.address().getPort());
    }

    private static TelemetryServer server(InetSocketAddress bind, LinkedBlockingQueue<Received> readings) throws Exception {
        return server(bind, readings, new LinkedBlockingQueue<>());
    }

    private static TelemetryServer server(InetSocketAddress bind, LinkedBlockingQueue<Received> readings,
                                          LinkedBlockingQueue<PlayerPresence> uploaded) throws Exception {
        return server(bind, readings, uploaded, (sector, query) -> {
            if (query.kind() != SectorQuery.Kind.ONLINE_UUID && query.kind() != SectorQuery.Kind.PLAYER_SECTOR)
                throw new IllegalArgumentException("Unexpected query");
            return sector + "/" + query.argument();
        });
    }

    private static TelemetryServer server(InetSocketAddress bind, LinkedBlockingQueue<Received> readings,
                                          LinkedBlockingQueue<PlayerPresence> uploaded,
                                          java.util.function.BiFunction<String, SectorQuery, String> queries) throws Exception {
        return asyncServer(bind, readings, uploaded,
                (sector, query) -> CompletableFuture.completedFuture(queries.apply(sector, query)));
    }

    private static TelemetryServer asyncServer(InetSocketAddress bind, LinkedBlockingQueue<Received> readings,
                                               LinkedBlockingQueue<PlayerPresence> uploaded,
                                               java.util.function.BiFunction<String, SectorQuery,
                                                       CompletableFuture<String>> queries) throws Exception {
        var tls = SslContextBuilder.forServer(proxy.keys).sslProvider(SslProvider.JDK)
                .clientAuth(ClientAuth.REQUIRE).trustManager(trust(backend, unassigned)).build();
        return new TelemetryServer(bind, tls, Map.of(backend.certificate, "GameEast"),
                (sector, telemetry) -> readings.add(new Received(sector, telemetry)),
                (sector, snapshot) -> { if ("GameEast".equals(sector)) uploaded.add(snapshot); }, queries);
    }

    private static SslContext clientTls(Identity identity) throws Exception {
        return SslContextBuilder.forClient().sslProvider(SslProvider.JDK)
                .keyManager(identity.keys).trustManager(trust(proxy)).build();
    }

    private static TrustManagerFactory trust(Identity... identities) throws Exception {
        var store = KeyStore.getInstance("PKCS12");
        store.load(null);
        for (int i = 0; i < identities.length; i++) store.setCertificateEntry("peer-" + i, identities[i].certificate);
        var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        return factory;
    }

    private static Identity generate(String name) throws Exception {
        Path storeFile = temporaryDirectory.resolve(name + ".p12");
        Path log = temporaryDirectory.resolve(name + ".log");
        String binary = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", binary).toString(),
                "-genkeypair", "-alias", "test", "-keyalg", "EC", "-dname", "CN=" + name, "-ext", "SAN=dns:" + name,
                "-validity", "1", "-storetype", "PKCS12", "-keystore", storeFile.toString(), "-storepass", PASSWORD)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Test certificate generation timed out");
        }
        if (process.exitValue() != 0) throw new IOException(Files.readString(log));
        var store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(storeFile)) {
            store.load(input, PASSWORD.toCharArray());
        }
        var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, PASSWORD.toCharArray());
        return new Identity(keys, (X509Certificate) store.getCertificate("test"));
    }
}
