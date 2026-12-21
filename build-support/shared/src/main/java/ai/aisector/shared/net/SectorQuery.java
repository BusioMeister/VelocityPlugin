package ai.aisector.shared.net;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

public record SectorQuery(UUID id, Kind kind, String argument) {
    public enum Kind {
        SECTOR_GUI(1), ONLINE_UUID(2), WEATHER(3), TIME(4), RELOAD_MESSAGES(5), DEATH(6), WAYPOINT(7),
        SHUTDOWN_ACTION(8), SHUTDOWN_ACK(9), MODERATION(10), MAINTENANCE(11),
        GUILD_CHANGED(12), GUILD_DELETED(13), PLAYER_SECTOR(14), SECTOR_TRANSFER(15), ALERT(16),
        TPA_REQUEST(17), TPA_ACCEPT(18), TPA_LOCAL(19), TPA_WARMUP(20),
        ADMIN_TP_REQUEST(21), ADMIN_TP_LOOKUP(22), ADMIN_TP_LOCATION(23), SUMMON_REQUEST(24), SEND_REQUEST(25),
        TRANSFER_SAVE(26), TRANSFER_SAVE_ACK(27), TRANSFER_SESSION(28), DURABLE_SEAM(29), GLOBAL_SPAWN_CHANGED(30),
        DURABLE_RETURN(31), DURABLE_ADMIN_SAVE(32);

        static final int MAX_ARGUMENT_BYTES = 2_048;
        private final int id;
        Kind(int id) { this.id = id; }
        int id() { return id; }
        static Kind byId(int id) {
            return switch (id) {
                case 1 -> SECTOR_GUI;
                case 2 -> ONLINE_UUID;
                case 3 -> WEATHER;
                case 4 -> TIME;
                case 5 -> RELOAD_MESSAGES;
                case 6 -> DEATH;
                case 7 -> WAYPOINT;
                case 8 -> SHUTDOWN_ACTION;
                case 9 -> SHUTDOWN_ACK;
                case 10 -> MODERATION;
                case 11 -> MAINTENANCE;
                case 12 -> GUILD_CHANGED;
                case 13 -> GUILD_DELETED;
                case 14 -> PLAYER_SECTOR;
                case 15 -> SECTOR_TRANSFER;
                case 16 -> ALERT;
                case 17 -> TPA_REQUEST;
                case 18 -> TPA_ACCEPT;
                case 19 -> TPA_LOCAL;
                case 20 -> TPA_WARMUP;
                case 21 -> ADMIN_TP_REQUEST;
                case 22 -> ADMIN_TP_LOOKUP;
                case 23 -> ADMIN_TP_LOCATION;
                case 24 -> SUMMON_REQUEST;
                case 25 -> SEND_REQUEST;
                case 26 -> TRANSFER_SAVE;
                case 27 -> TRANSFER_SAVE_ACK;
                case 28 -> TRANSFER_SESSION;
                case 29 -> DURABLE_SEAM;
                case 30 -> GLOBAL_SPAWN_CHANGED;
                case 31 -> DURABLE_RETURN;
                case 32 -> DURABLE_ADMIN_SAVE;
                default -> throw new IllegalArgumentException("Unknown sector query");
            };
        }

        public boolean isNotice() {
            return switch (this) {
                case WEATHER, TIME, RELOAD_MESSAGES, DEATH, WAYPOINT, SHUTDOWN_ACTION, GUILD_CHANGED, GUILD_DELETED, ALERT,
                     TPA_LOCAL, TPA_WARMUP, ADMIN_TP_LOOKUP, TRANSFER_SAVE, GLOBAL_SPAWN_CHANGED, DURABLE_ADMIN_SAVE -> true;
                default -> false;
            };
        }

        void validate(String argument) {
            Objects.requireNonNull(argument);
            boolean valid = switch (this) {
                case SECTOR_GUI, RELOAD_MESSAGES, TRANSFER_SESSION ->
                        argument.length() == 36 && UUID.fromString(argument).toString().equals(argument);
                case ONLINE_UUID, PLAYER_SECTOR -> argument.matches("[A-Za-z0-9_]{1,16}");
                case WEATHER, TIME, MAINTENANCE -> argument.length() <= 512 && !argument.isBlank();
                case DEATH -> argument.length() <= 224 && !argument.isBlank();
                case WAYPOINT -> argument.length() <= 1024 && !argument.isBlank();
                case SHUTDOWN_ACTION, SHUTDOWN_ACK -> ShutdownSignal.parse(argument, this == SHUTDOWN_ACK) != null;
                case MODERATION -> argument.length() <= 2_048 && !argument.isBlank();
                case GUILD_CHANGED -> argument.matches("[A-Za-z0-9_-]{1,64}:[A-Z0-9]{2,5}");
                case GUILD_DELETED, ALERT -> argument.length() <= 1024 && !argument.isBlank();
                case SECTOR_TRANSFER, DURABLE_SEAM, DURABLE_RETURN, DURABLE_ADMIN_SAVE -> SectorTransferRequest.parse(argument) != null;
                case TPA_REQUEST, ADMIN_TP_REQUEST, ADMIN_TP_LOOKUP -> argument.length() <= 256 && !argument.isBlank();
                case SEND_REQUEST, TRANSFER_SAVE, TRANSFER_SAVE_ACK -> argument.length() <= 512 && !argument.isBlank();
                case TPA_ACCEPT, TPA_LOCAL, TPA_WARMUP, ADMIN_TP_LOCATION, SUMMON_REQUEST ->
                        argument.length() <= 1024 && !argument.isBlank();
                case GLOBAL_SPAWN_CHANGED -> "changed".equals(argument);
            };
            if (!valid || argument.getBytes(StandardCharsets.UTF_8).length > MAX_ARGUMENT_BYTES) {
                throw new IllegalArgumentException("Invalid sector query argument");
            }
        }
    }

    public SectorQuery {
        Objects.requireNonNull(id);
        Objects.requireNonNull(kind);
        kind.validate(argument);
    }

    record Reply(UUID id, boolean success, String value) {
        static final int MAX_BYTES = 32_768;

        Reply {
            Objects.requireNonNull(id);
            Objects.requireNonNull(value);
            if (value.length() > MAX_BYTES || value.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES
                    || (!success && !value.isEmpty())) {
                throw new IllegalArgumentException("Invalid sector reply");
            }
        }
    }
}
