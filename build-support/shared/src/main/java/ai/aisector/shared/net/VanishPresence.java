package ai.aisector.shared.net;

import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Complete roster of active vanished players; persisted vanish flags live in player profiles. */
public record VanishPresence(Map<UUID, String> players) {
    public static final int MAX_SECTOR = PlayerPresence.MAX_SECTOR;
    public static final int MAX_GLOBAL = 4_096;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");

    public VanishPresence {
        players = Map.copyOf(players);
        if (players.size() > MAX_GLOBAL || players.values().stream().anyMatch(name -> !NAME.matcher(name).matches()))
            throw new IllegalArgumentException("Invalid vanish presence");
    }
}
