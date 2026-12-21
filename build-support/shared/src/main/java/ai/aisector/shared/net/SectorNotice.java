package ai.aisector.shared.net;

/** An allowlisted broadcast instructed by Velocity, never a free-form channel. */
public record SectorNotice(SectorQuery.Kind kind, String payload) {
    public SectorNotice {
        if (!kind.isNotice()) throw new IllegalArgumentException("Expected a broadcast message");
        kind.validate(payload);
    }
}
