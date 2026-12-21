package ai.velocitysector;

import ai.aisector.shared.net.ShutdownSignal;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.command.CommandExecuteEvent;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import net.kyori.adventure.title.TitlePart;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;

final class PlannedShutdown implements SimpleCommand {
    private static final String CHANNEL = "aisector:shutdown:checkpoint";
    private static final Set<String> SECTORS = Set.of("Spawn", "GameWest", "GameEast");
    private static final TextColor ALERT_RED = TextColor.color(0xff3030);
    private static final TextColor COUNTER_RED = TextColor.color(0xff8080);
    private final VelocityPlugin plugin;
    private final ProxyServer proxy;
    private final RedisManager redis;
    private final Logger log;
    private final SectorStatistics transport;
    private final Map<String, String> nettyStates = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile UUID attempt;
    private volatile boolean draining;

    PlannedShutdown(VelocityPlugin plugin, ProxyServer proxy, RedisManager redis, Logger log, SectorStatistics transport) {
        this.plugin = plugin; this.proxy = proxy; this.redis = redis; this.log = log;
        this.transport = transport;
    }

    @Override public boolean hasPermission(Invocation invocation) { return invocation.source() instanceof ConsoleCommandSource; }

    @Override public synchronized void execute(Invocation invocation) {
        if (!hasPermission(invocation) || attempt != null) return;
        int seconds = 15;
        try {
            if (invocation.arguments().length > 0) seconds = Math.clamp(Integer.parseInt(invocation.arguments()[0]), 5, 60);
        } catch (NumberFormatException invalid) { return; }
        UUID id = UUID.randomUUID();
        nettyStates.clear();
        attempt = id;
        int duration = seconds;
        publish("freeze:" + id)
                .orTimeout(4, TimeUnit.SECONDS).whenComplete((subscribers, error) -> {
                    if (error != null || subscribers == null || subscribers < 3) {
                        abort(id);
                        return;
                    }
                    awaitFreeze(id, duration, System.nanoTime() + TimeUnit.SECONDS.toNanos(3));
                });
    }

    private void awaitFreeze(UUID id, int seconds, long deadline) {
        if (!id.equals(attempt)) return;
        states(id).orTimeout(1, TimeUnit.SECONDS)
                .whenComplete((states, error) -> {
                    if (!id.equals(attempt)) return;
                    if (error != null || System.nanoTime() >= deadline
                            || SECTORS.stream().anyMatch(s -> "failed".equals(states.get("freeze:" + s)))) {
                        abort(id);
                    } else if (SECTORS.stream().allMatch(s -> "ready".equals(states.get("freeze:" + s)))) {
                        beginCountdown(id, seconds);
                    } else {
                        proxy.getScheduler().buildTask(plugin, () -> awaitFreeze(id, seconds, deadline))
                                .delay(100L, TimeUnit.MILLISECONDS).schedule();
                    }
                });
    }

    private void beginCountdown(UUID id, int seconds) {
        if (!id.equals(attempt)) return;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        announce("planned-shutdown.countdown", seconds);
        if (seconds > 5) schedule(seconds - 5, () -> { if (id.equals(attempt)) announce("planned-shutdown.countdown", 5); });
        showCountdown(id, deadline, new HashSet<>(), 0);
    }

    private void showCountdown(UUID id, long deadline, Set<UUID> seen, int frame) {
        if (!id.equals(attempt) || draining) return;
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0L) {
            prepare(id);
            return;
        }
        long millis = (remaining + 999_999) / 1_000_000;
        String time = String.format(Locale.ROOT, "%d.%03d", millis / 1000, millis % 1000);
        var subtitle = Component.text(Messages.text("planned-shutdown.alert-countdown", time), COUNTER_RED);
        var players = proxy.getAllPlayers();
        seen.retainAll(players.stream().map(player -> player.getUniqueId()).toList());
        for (var player : players) {
            if (seen.add(player.getUniqueId()) || frame % 20 == 0) {
                player.showTitle(Title.title(alertTitle(), subtitle,
                        Title.Times.times(Duration.ZERO, Duration.ofSeconds(2), Duration.ZERO)));
            } else {
                player.sendTitlePart(TitlePart.SUBTITLE, subtitle);
            }
        }
        proxy.getScheduler().buildTask(plugin, () -> showCountdown(id, deadline, seen, frame + 1))
                .delay(50L, TimeUnit.MILLISECONDS).schedule();
    }

    private static Component alertTitle() {
        return Component.text(Messages.text("planned-shutdown.alert-title"), ALERT_RED, TextDecoration.BOLD);
    }

    private void prepare(UUID id) {
        if (!id.equals(attempt)) return;
        draining = true;
        announce("planned-shutdown.saving");
        proxy.getAllPlayers().forEach(player -> player.showTitle(Title.title(alertTitle(),
                Component.text(Messages.text("planned-shutdown.alert-saving"), COUNTER_RED),
                Title.Times.times(Duration.ZERO, Duration.ofSeconds(45), Duration.ZERO))));
        publish("save:" + id)
                .orTimeout(4, TimeUnit.SECONDS).whenComplete((subscribers, error) -> {
                    if (error != null || subscribers == null || subscribers < 3) { abort(id); return; }
                    check(id, System.nanoTime() + TimeUnit.SECONDS.toNanos(35));
                });
    }

    private void check(UUID id, long deadline) {
        if (!id.equals(attempt)) return;
        states(id).orTimeout(4, TimeUnit.SECONDS)
                .whenComplete((states, error) -> {
                    if (!id.equals(attempt)) return;
                    if (error != null || System.nanoTime() > deadline || SECTORS.stream().anyMatch(s -> "failed".equals(states.get(s)))) {
                        if (error != null) log.warn("Checkpoint lookup failed", error);
                        else log.warn("Checkpoint incomplete: {}", states);
                        abort(id);
                        return;
                    }
                    if (!SECTORS.stream().allMatch(s -> "saved".equals(states.get(s)))) {
                        schedule(1, () -> check(id, deadline));
                        return;
                    }
                    var reason = Component.text(Messages.text("planned-shutdown.stopped"), NamedTextColor.GOLD)
                            .append(Component.newline()).append(Component.text(Messages.text("planned-shutdown.saved"), NamedTextColor.GREEN));
                    proxy.getAllPlayers().forEach(player -> player.disconnect(reason));
                    log.info("SAFE_SHUTDOWN_READY {}", id);
                });
    }

    private synchronized void abort(UUID id) {
        if (!id.equals(attempt)) return;
        publish("cancel:" + id).orTimeout(4, TimeUnit.SECONDS)
                .whenComplete((ignored, error) -> {
                    synchronized (this) {
                        if (!id.equals(attempt)) return;
                        attempt = null;
                        draining = false;
                        nettyStates.clear();
                        proxy.getAllPlayers().forEach(player -> player.clearTitle());
                        announce("planned-shutdown.aborted");
                        log.warn("SAFE_SHUTDOWN_ABORTED {}", id);
                    }
                });
    }

    synchronized String acceptCheckpointAck(String sector, String payload) {
        ShutdownSignal signal = ShutdownSignal.parse(payload, true);
        if (transport.readsRedis() || !SECTORS.contains(sector) || !signal.attempt().equals(attempt)
                || (signal.phase() == ShutdownSignal.Phase.SAVE && !draining)) {
            throw new IllegalStateException("Checkpoint ACK does not match the active phase");
        }
        nettyStates.putIfAbsent(signal.field(sector), signal.result());
        return "ok";
    }

    private CompletableFuture<Long> publish(String payload) {
        return transport.readsRedis() ? redis.executeAsync(jedis -> jedis.publish(CHANNEL, payload))
                : transport.sendNotice(ai.aisector.shared.net.SectorQuery.Kind.SHUTDOWN_ACTION, payload, SECTORS)
                        .thenApply(Integer::longValue);
    }

    private CompletableFuture<Map<String, String>> states(UUID id) {
        return transport.readsRedis() ? redis.executeAsync(jedis -> jedis.hgetAll(CHANNEL + ":" + id))
                : CompletableFuture.completedFuture(Map.copyOf(nettyStates));
    }

    @Subscribe public void login(LoginEvent event) {
        if (attempt != null) event.setResult(LoginEvent.ComponentResult.denied(Component.text(Messages.text("planned-shutdown.alert-title"))));
    }

    @Subscribe(priority = Short.MIN_VALUE)
    public void connect(ServerPreConnectEvent event) {
        if (attempt != null) event.setResult(ServerPreConnectEvent.ServerResult.denied());
    }

    @Subscribe(priority = Short.MIN_VALUE)
    public void command(CommandExecuteEvent event) {
        if (attempt != null && event.getCommandSource() instanceof Player) {
            event.setResult(CommandExecuteEvent.CommandResult.denied());
        }
    }

    private void announce(String key, Object... values) {
        var text = Component.text(Messages.text(key, values), NamedTextColor.GOLD);
        proxy.getAllPlayers().forEach(player -> player.sendMessage(text));
    }

    private void schedule(int seconds, Runnable task) {
        proxy.getScheduler().buildTask(plugin, task).delay(seconds, TimeUnit.SECONDS).schedule();
    }
}
