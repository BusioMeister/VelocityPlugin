package ai.velocitysector;

import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.LoginEvent;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;
import java.util.concurrent.TimeUnit;

public final class MaintenanceLoginListener {
    private final MaintenanceStore access;
    private final Logger logger;

    public MaintenanceLoginListener(MaintenanceStore access, Logger logger) {
        this.access = access;
        this.logger = logger;
    }

    @Subscribe
    public EventTask onLogin(LoginEvent event) {
        if (event.getPlayer().hasPermission("aisector.maintenance.bypass")) {
            return EventTask.async(() -> { });
        }

        String uuid = event.getPlayer().getUniqueId().toString();
        return EventTask.withContinuation(continuation -> access.denies(uuid).orTimeout(4, TimeUnit.SECONDS).whenComplete((deny, error) -> {
            if (error != null) {
                logger.warn("Could not verify maintenance whitelist during login; allowing connection: {}",
                        error.getMessage());
            } else if (Boolean.TRUE.equals(deny)) {
                event.setResult(LoginEvent.ComponentResult.denied(
                        Component.text(Messages.text("maintenance-login-listener.przerwa-techniczna-whitelista-jest-wlaczona"))));
            }
            continuation.resume();
        }));
    }
}
