package ai.aisector.shared.net;

import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Locale;
import java.util.Properties;

public final class TelemetrySettings {
    public enum Mode { REDIS, SHADOW, NETTY }

    private final Path directory;
    private final Properties config = new Properties();
    private final Mode mode;

    public TelemetrySettings(Path directory) throws IOException {
        this.directory = directory;
        Path file = directory.resolve("sector-netty.properties");
        if (Files.notExists(file)) {
            mode = Mode.REDIS;
        } else {
            try (var reader = Files.newBufferedReader(file)) {
                config.load(reader);
            }
            mode = Mode.valueOf(config.getProperty("mode", "redis").strip().toUpperCase(Locale.ROOT));
        }
    }

    public Mode mode() { return mode; }

    public InetSocketAddress endpoint() {
        int port = Integer.parseInt(required("port"));
        if (port < 1 || port > 65_535) throw new IllegalArgumentException("Invalid sector Netty port");
        return new InetSocketAddress(required("host"), port);
    }

    public SslContext tls(boolean server) throws IOException {
        var cert = path(required("certificate")).toFile();
        var key = path(required("private-key")).toFile();
        var ca = path(required("trusted-ca")).toFile();
        var builder = server ? SslContextBuilder.forServer(cert, key).clientAuth(ClientAuth.REQUIRE)
                : SslContextBuilder.forClient().keyManager(cert, key);
        return builder.sslProvider(SslProvider.JDK).trustManager(ca).protocols("TLSv1.3", "TLSv1.2").build();
    }

    public X509Certificate sectorCertificate(String sector) throws IOException, CertificateException {
        try (var input = Files.newInputStream(path(required("sector." + sector)))) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input);
        }
    }

    private String required(String key) {
        String value = config.getProperty(key, "").strip();
        if (value.isEmpty()) throw new IllegalArgumentException("Missing sector Netty setting: " + key);
        return value;
    }

    private Path path(String value) { return directory.resolve(value); }
}
