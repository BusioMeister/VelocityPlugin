package ai.velocitysector;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.command.CommandExecuteEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Blocks proxy-side routes (including /server) which bypass the Paper spawn button. */
final class SpawnExitGate {
    record Permit(Player player, String target, long expiresAt) { }
    private final String spawn;
    private final boolean requireDurableTransfers;
    private final Map<UUID, Permit> permits = new ConcurrentHashMap<>();

    SpawnExitGate(String spawn, boolean requireDurableTransfers) {
        this.spawn = spawn;
        this.requireDurableTransfers = requireDurableTransfers;
    }

    boolean requiresDurableTransfers() { return requireDurableTransfers; }

    boolean onSpawn(Player player) {
        return player.getCurrentServer().map(server -> isSpawn(server.getServerInfo().getName())).orElse(false);
    }

    boolean isSpawn(String server) { return !spawn.isEmpty() && spawn.equalsIgnoreCase(server); }

    Permit authorize(Player player, RegisteredServer target) {
        var permit = new Permit(player, target.getServerInfo().getName(), System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
        permits.put(player.getUniqueId(), permit);
        return permit;
    }

    void revoke(Permit permit) { permits.remove(permit.player().getUniqueId(), permit); }

    @Subscribe(priority = Short.MIN_VALUE)
    public void onCommand(CommandExecuteEvent event) {
        if (!requireDurableTransfers || !(event.getCommandSource() instanceof Player)) return;
        String command = event.getCommand().stripLeading();
        int end = 0;
        while (end < command.length() && !Character.isWhitespace(command.charAt(end))) end++;
        String label = command.substring(0, end);
        if (label.equalsIgnoreCase("server") || label.equalsIgnoreCase("velocity:server"))
            event.setResult(CommandExecuteEvent.CommandResult.denied());
    }

    @Subscribe(priority = Short.MIN_VALUE)
    public void onConnect(ServerPreConnectEvent event) {
        Player player = event.getPlayer();
        var previous = event.getPreviousServer();
        if (previous == null) previous = player.getCurrentServer().map(connection -> connection.getServer()).orElse(null);
        if (previous == null) return;
        String source = previous.getServerInfo().getName();
        var target = event.getResult().getServer().orElse(null);
        if (target == null) return;
        String destination = target.getServerInfo().getName();
        if (!requiresPermit(source, destination)
                && (requireDurableTransfers || !onSpawn(player) || isSpawn(destination))) return;
        Permit permit = permits.get(player.getUniqueId());
        if (permit != null && permit.player() == player && permit.expiresAt() - System.nanoTime() > 0
                && permit.target().equalsIgnoreCase(destination)
                && permits.remove(player.getUniqueId(), permit)) return;
        event.setResult(ServerPreConnectEvent.ServerResult.denied());
    }

    boolean requiresPermit(String source, String destination) {
        return !source.equalsIgnoreCase(destination)
                && (requireDurableTransfers || (isSpawn(source) && !isSpawn(destination)));
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        Player player = event.getPlayer();
        permits.computeIfPresent(player.getUniqueId(), (id, permit) -> permit.player() == player ? null : permit);
    }
}
