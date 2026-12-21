package ai.aisector.shared.net;

/** Sector identity belongs to the connection, including capability claims. */
public record SectorTelemetry(double tps, long heapUsedMiB, int transferVersion) {
    public static final int NO_TRANSFERS = 0;
    public static final int SEAMS_ONLY = 1;
    public static final int ALL_ROUTES = 2;

    public SectorTelemetry(double tps, long heapUsedMiB) { this(tps, heapUsedMiB, NO_TRANSFERS); }

    public SectorTelemetry {
        if (!Double.isFinite(tps) || tps < 0 || heapUsedMiB < 0
                || transferVersion < NO_TRANSFERS || transferVersion > ALL_ROUTES) {
            throw new IllegalArgumentException("Invalid sector telemetry");
        }
    }
}
