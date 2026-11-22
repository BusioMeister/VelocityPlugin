package ai.velocitysector;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.command.CommandExecuteEvent;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

final class CombatGate {
    static final MinecraftChannelIdentifier CHANNEL = MinecraftChannelIdentifier.from("aisector:combat");
    private record Tag(long expiry, List<String> blockedCommands) {}
    private final Map<Player, Tag> tags = new ConcurrentHashMap<>();

    @Subscribe
    public void onCombatMessage(PluginMessageEvent event) {
        if (!CHANNEL.equals(event.getIdentifier())) return;
        event.setResult(PluginMessageEvent.ForwardResult.handled());
        if (!(event.getSource() instanceof ServerConnection source)) return;
        Player player = source.getPlayer();
        if (player.getCurrentServer().orElse(null) != source || event.getData().length > 26_000) return;
        try (var in = new DataInputStream(new ByteArrayInputStream(event.getData()))) {
            int millis = in.readInt();
            int count = in.readUnsignedShort();
            if (millis < 0 || millis > 20_000 || count > 128) return;
            if (millis == 0 && count == 0 && in.available() == 0) {
                tags.remove(player);
                return;
            }
            if (millis == 0 || count == 0) return;
            var rules = new ArrayList<String>(count);
            for (int i = 0; i < count; i++) {
                String rule = in.readUTF();
                if (rule.isEmpty() || rule.length() > 64) return;
                rules.add(rule);
            }
            if (in.available() != 0) return;
            tags.put(player, new Tag(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis), List.copyOf(rules)));
        } catch (IOException ignored) {
            // Ignore malformed backend messages.
        }
    }

    private Tag active(Player player) {
        Tag tag = tags.get(player);
        if (tag != null && tag.expiry() - System.nanoTime() <= 0) {
            tags.remove(player, tag);
            return null;
        }
        return tag;
    }

    @Subscribe(priority = Short.MIN_VALUE)
    public void onCommand(CommandExecuteEvent event) {
        if (!(event.getCommandSource() instanceof Player player)) return;
        Tag tag = active(player);
        if (tag == null) return;
        String command = event.getCommand().strip().replaceFirst("^/+", "").toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        int namespace = command.indexOf(':');
        int space = command.indexOf(' ');
        if (namespace >= 0 && (space < 0 || namespace < space)) command = command.substring(namespace + 1);
        String normalized = command;
        // The backend still checks aisector.astats; this only lets its management command through.
        String[] words = normalized.split(" ", 3);
        if (words.length >= 2 && words[0].equals("astats") && words[1].equals("bypasscommand")) return;
        if (tag.blockedCommands().stream().noneMatch(rule ->
                rule.equals("*") || normalized.equals(rule) || normalized.startsWith(rule + " "))) return;
        event.setResult(CommandExecuteEvent.CommandResult.denied());
        player.sendMessage(Component.text(Messages.text("combat.command-blocked"), NamedTextColor.RED));
    }

    @Subscribe(priority = Short.MIN_VALUE)
    public void onTransfer(ServerPreConnectEvent event) {
        if (active(event.getPlayer()) == null) return;
        event.setResult(ServerPreConnectEvent.ServerResult.denied());
    }

    @Subscribe
    public void onQuit(DisconnectEvent event) { tags.remove(event.getPlayer()); }
}
