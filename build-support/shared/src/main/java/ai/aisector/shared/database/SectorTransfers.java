package ai.aisector.shared.database;

import ai.aisector.shared.net.SectorTransferRequest;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Durable handoff slot. An unresolved handoff is never overwritten or expired by a timer. */
public final class SectorTransfers {
    private static final String COLLECTION = "sector_transfers";
    private static final int MAX_PAYLOAD_CHARS = 2_097_152;
    private final MongoDatabaseManager mongo;

    public enum Phase { PREPARED, ROUTING, CLAIMED, COMPLETED, CANCELLED }

    public record Route(UUID player, UUID operation, UUID sourceSession, String source, String destination, String exit) {
        public Route {
            Objects.requireNonNull(player);
            Objects.requireNonNull(operation);
            Objects.requireNonNull(sourceSession);
            if (!validSector(source) || !validSector(destination) || source.equalsIgnoreCase(destination)) {
                throw new IllegalArgumentException("Invalid sector route");
            }
            if (!"-".equals(exit) && !SectorTransferRequest.isSpawnExit(exit)
                    && !SectorTransferRequest.isRespawnRoute(source, destination, exit)
                    && !SectorTransferRequest.isReturnToSpawn(source, destination, exit)
                    && !SectorTransferRequest.isDurableWarmup(source, destination, exit)
                    && !SectorTransferRequest.isAdminRoute(source, destination, exit)) {
                throw new IllegalArgumentException("Invalid Spawn exit");
            }
        }
    }

    public record Payload(String snapshot, String target, String respawnMarker) {
        public Payload {
            if ((long) length(snapshot) + length(target) + length(respawnMarker) > MAX_PAYLOAD_CHARS) {
                throw new IllegalArgumentException("Transfer payload exceeds limit");
            }
        }

        private static int length(String value) { return value == null ? 0 : value.length(); }
    }

    public record Transfer(Route route, Phase phase, UUID destinationSession, Payload payload) {
        public boolean active() { return phase != Phase.COMPLETED && phase != Phase.CANCELLED; }
    }

    public SectorTransfers(MongoDatabaseManager mongo) { this.mongo = Objects.requireNonNull(mongo); }

    public CompletableFuture<Transfer> read(UUID player) {
        var filter = Filters.eq("_id", player.toString());
        return mongo.executeAsync(() -> decode(collection().find(filter).first()));
    }

    /** A null predecessor is valid only for the first operation. Terminal slots retain the predecessor fence. */
    public CompletableFuture<Boolean> prepare(Route route, UUID predecessor, Payload payload) {
        if (route.operation().equals(predecessor)) throw new IllegalArgumentException("Operation reused as predecessor");
        Objects.requireNonNull(payload);
        if (payload.snapshot() == null && !SectorTransferRequest.isAdminRoute(route.source(), route.destination(), route.exit()))
            throw new IllegalArgumentException("Only a proxy save request may reserve a transfer without a snapshot");
        var row = new Document("_id", route.player().toString()).append("operation", route.operation().toString())
                .append("sourceSession", route.sourceSession().toString()).append("source", route.source())
                .append("destination", route.destination()).append("exit", route.exit())
                .append("phase", Phase.PREPARED.name()).append("payload", new Document("snapshot", payload.snapshot())
                        .append("target", payload.target()).append("respawnMarker", payload.respawnMarker()));
        return mongo.executeAsync(() -> {
            if (predecessor != null) {
                return collection().replaceOne(Filters.and(Filters.eq("_id", route.player().toString()),
                        Filters.eq("operation", predecessor.toString()),
                        Filters.in("phase", Phase.COMPLETED.name(), Phase.CANCELLED.name())), row).getMatchedCount() == 1;
            }
            try {
                collection().insertOne(row);
                return true;
            } catch (MongoWriteException conflict) {
                if (conflict.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) throw conflict;
                return false;
            }
        });
    }

    public CompletableFuture<Boolean> startRouting(Route route) {
        return update(Filters.and(match(route, Phase.PREPARED), Filters.ne("payload.snapshot", null)),
                Updates.set("phase", Phase.ROUTING.name()));
    }

    public CompletableFuture<Boolean> attachAdminSnapshot(Route route, String snapshot, String target) {
        if (!SectorTransferRequest.isAdminRoute(route.source(), route.destination(), route.exit())
                || snapshot == null || snapshot.isBlank())
            throw new IllegalArgumentException("Invalid snapshot for administrative transfer");
        new Payload(snapshot, target, null); // enforce the complete BSON payload budget
        return update(Filters.and(match(route, Phase.PREPARED), Filters.eq("payload.snapshot", null),
                        Filters.eq("payload.target", target)),
                Updates.set("payload.snapshot", snapshot));
    }

    public CompletableFuture<Boolean> cancelPrepared(Route route) {
        return transition(route, Phase.PREPARED, terminal(Phase.CANCELLED));
    }

    /** Only after Velocity establishes that the switch failed and that the source session still owns the player. */
    public CompletableFuture<Boolean> cancelFailedRoute(Route route) {
        if (SectorTransferRequest.isReturnToSpawn(route.source(), route.destination(), route.exit()))
            return CompletableFuture.completedFuture(false);
        return transition(route, Phase.ROUTING, terminal(Phase.CANCELLED));
    }

    /** A random landing failed before the destination claimed or applied the snapshot. */
    public CompletableFuture<Boolean> redirectFailedLanding(Route route) {
        if (!SectorTransferRequest.resolvesGameLanding(route.source(), route.destination(), route.exit()))
            return CompletableFuture.completedFuture(false);
        return transition(route, Phase.ROUTING, Updates.combine(Updates.set("source", route.destination()),
                Updates.set("destination", "Spawn"), Updates.set("exit", SectorTransferRequest.RETURN_TO_SPAWN),
                Updates.unset("payload.target")));
    }

    public CompletableFuture<Boolean> claim(Route route, String sector, UUID destinationSession) {
        if (!route.destination().equals(sector)) return CompletableFuture.completedFuture(false);
        return transition(route, Phase.ROUTING, Updates.combine(Updates.set("phase", Phase.CLAIMED.name()),
                Updates.set("destinationSession", destinationSession.toString())));
    }

    /** Only once the destination has durably saved the applied state, while gameplay is still frozen. */
    public CompletableFuture<Boolean> complete(Route route, UUID destinationSession) {
        var match = Filters.and(match(route, Phase.CLAIMED), Filters.eq("destinationSession", destinationSession.toString()));
        return update(match, terminal(Phase.COMPLETED));
    }

    /** Only the destination that has not touched player state may let a new arrival claim the payload. */
    public CompletableFuture<Boolean> releaseUnapplied(Route route, UUID destinationSession) {
        var match = Filters.and(match(route, Phase.CLAIMED), Filters.eq("destinationSession", destinationSession.toString()));
        return update(match, Updates.combine(Updates.set("phase", Phase.ROUTING.name()), Updates.unset("destinationSession")));
    }

    private CompletableFuture<Boolean> transition(Route route, Phase phase, Bson updates) {
        return update(match(route, phase), updates);
    }

    private CompletableFuture<Boolean> update(Bson match, Bson updates) {
        return mongo.executeAsync(() -> collection().updateOne(match, updates).getMatchedCount() == 1);
    }

    private static Bson match(Route route, Phase phase) {
        return Filters.and(Filters.eq("_id", route.player().toString()), Filters.eq("operation", route.operation().toString()),
                Filters.eq("sourceSession", route.sourceSession().toString()), Filters.eq("source", route.source()),
                Filters.eq("destination", route.destination()), Filters.eq("exit", route.exit()),
                Filters.eq("phase", phase.name()));
    }

    private static Bson terminal(Phase phase) {
        return Updates.combine(Updates.set("phase", phase.name()), Updates.unset("payload"));
    }

    private static boolean validSector(String sector) { return sector != null && sector.matches("[A-Za-z0-9_-]{1,64}"); }

    private MongoCollection<Document> collection() {
        return mongo.getCollection(COLLECTION).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY);
    }

    private static Transfer decode(Document row) {
        if (row == null) return null;
        var route = new Route(UUID.fromString(row.getString("_id")), UUID.fromString(row.getString("operation")),
                UUID.fromString(row.getString("sourceSession")), row.getString("source"),
                row.getString("destination"), row.getString("exit"));
        var payload = row.get("payload", Document.class);
        var session = row.getString("destinationSession");
        return new Transfer(route, Phase.valueOf(row.getString("phase")), session == null ? null : UUID.fromString(session),
                payload == null ? null : new Payload(payload.getString("snapshot"), payload.getString("target"),
                        payload.getString("respawnMarker")));
    }
}
