package ai.velocitysector;

import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.proxy.Player;
import ai.aisector.shared.NetworkAddressUtil;
import ai.aisector.shared.database.NetworkBans;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;

import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class BanLoginListener {
    private final Logger logger;
    private final NetworkBans mongoBans;

    public BanLoginListener(Logger logger, NetworkBans mongoBans) {
        this.logger = logger;
        this.mongoBans = mongoBans;
    }

    @Subscribe
    public EventTask onLogin(LoginEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        String name = player.getUsername();
        String ip = Optional.ofNullable(player.getRemoteAddress())
                .filter(InetSocketAddress.class::isInstance)
                .map(InetSocketAddress.class::cast)
                .map(InetSocketAddress::getAddress)
                .map(address -> NetworkAddressUtil.normalizeIpLiteral(address.getHostAddress()).orElse(null))
                .orElse(null);

        return EventTask.withContinuation(continuation -> checkLogin(uuid, name, ip)
                .orTimeout(4, TimeUnit.SECONDS).whenComplete((message, error) -> {
            if (error != null) {
                logger.error("Could not check bans for {} during login", name, error);
                event.setResult(LoginEvent.ComponentResult.denied(Component.text(
                        Messages.text("ban-login-listener.nie-mozna-teraz-zweryfikowac-bana-sprobuj-polaczyc"))));
            } else if (message != null) {
                event.setResult(LoginEvent.ComponentResult.denied(Component.text(message)));
            }
            continuation.resume();
        }));
    }

    private java.util.concurrent.CompletableFuture<String> checkLogin(UUID uuid, String name, String ip) {
        return mongoBans.active(uuid, ip).thenApply(ban -> ban == null ? null : formatBan(
                ban.type().equals("ip") ? Messages.text("moderation.login-ban-ip")
                        : Messages.text("moderation.login-ban", name),
                ban.reason(), ban.by(), ban.expires()));
    }

    private static String formatBan(String prefix, String reason, String by, long expiresAt) {
        String time = expiresAt == -1 ? Messages.text("moderation.permanent")
                : Messages.text("moderation.until", Instant.ofEpochMilli(expiresAt));
        return Messages.text("moderation.login-details", prefix, reason.isEmpty() ? Messages.text("moderation.no-reason") : reason,
                by.isEmpty() ? Messages.text("moderation.system") : by, time);
    }
}
