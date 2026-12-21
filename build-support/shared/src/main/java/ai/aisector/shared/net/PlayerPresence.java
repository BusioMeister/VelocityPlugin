package ai.aisector.shared.net;

import java.util.Set;
import java.util.regex.Pattern;

public record PlayerPresence(Set<String> names) {
    public static final int MAX_SECTOR = 1_000;
    public static final int MAX_GLOBAL = 65_536;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");

    public PlayerPresence {
        if (names.size() > MAX_GLOBAL || names.stream().anyMatch(name -> name == null || !NAME.matcher(name).matches())) {
            throw new IllegalArgumentException("Invalid player presence");
        }
        names = Set.copyOf(names);
    }
}
