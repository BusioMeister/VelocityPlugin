package ai.aisector.shared.net;

/** Sector identity belongs to the connection, including capability claims. */
public record SectorTelemetry(double tps, long heapUsedMiB, boolean durableSeams) {
    public SectorTelemetry(double tps, long heapUsedMiB) { this(tps, heapUsedMiB, false); }

    public SectorTelemetry {
        if (!Double.isFinite(tps) || tps < 0 || heapUsedMiB < 0) {
            throw new IllegalArgumentException("Invalid sector telemetry");
        }
    }
}
