package ai.aisector.shared.net;

import java.util.UUID;

public record ShutdownSignal(Phase phase, UUID attempt, State state) {
    public enum Phase {
        FREEZE("freeze"), SAVE("save"), CANCEL("cancel");
        private final String wire;
        Phase(String wire) { this.wire = wire; }
        static Phase parse(String value) {
            return switch (value) {
                case "freeze" -> FREEZE;
                case "save" -> SAVE;
                case "cancel" -> CANCEL;
                default -> throw new IllegalArgumentException("Invalid shutdown phase");
            };
        }
    }

    public enum State {
        READY("ready"), SAVED("saved"), FAILED("failed");
        private final String wire;
        State(String wire) { this.wire = wire; }
        static State parse(String value) {
            return switch (value) {
                case "ready" -> READY;
                case "saved" -> SAVED;
                case "failed" -> FAILED;
                default -> throw new IllegalArgumentException("Invalid shutdown response");
            };
        }
    }

    public static ShutdownSignal parse(String payload, boolean ack) {
        String[] parts = payload.split(":", -1);
        if (parts.length != (ack ? 3 : 2) || parts[1].length() != 36) {
            throw new IllegalArgumentException("Invalid checkpoint signal");
        }
        Phase phase = Phase.parse(parts[0]);
        State state = ack ? State.parse(parts[2]) : null;
        if (ack && (phase == Phase.CANCEL || (state != State.FAILED
                && ((phase == Phase.FREEZE) != (state == State.READY))))) {
            throw new IllegalArgumentException("Checkpoint response is for the wrong phase");
        }
        return new ShutdownSignal(phase, UUID.fromString(parts[1]), state);
    }

    public String payload() { return phase.wire + ":" + attempt + (state == null ? "" : ":" + state.wire); }

    public String field(String sector) { return phase == Phase.FREEZE ? "freeze:" + sector : sector; }
    public String result() { return state.wire; }
}
