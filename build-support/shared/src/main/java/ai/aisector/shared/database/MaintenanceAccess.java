package ai.aisector.shared.database;

import com.mongodb.WriteConcern;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class MaintenanceAccess {
    private static final String COLLECTION = "network_settings";
    private static final org.bson.conversions.Bson KEY = Filters.eq("_id", "maintenance-access");
    private final MongoDatabaseManager mongo;

    public record Snapshot(boolean enabled, Set<String> entries) {}

    public MaintenanceAccess(MongoDatabaseManager mongo) { this.mongo = mongo; }

    public CompletableFuture<Snapshot> read() {
        return mongo.findOneAsync(COLLECTION, KEY).thenApply(MaintenanceAccess::snapshot);
    }

    public CompletableFuture<Snapshot> enabled(boolean value) {
        return mongo.executeAsync(() -> mongo.getCollection(COLLECTION).withWriteConcern(WriteConcern.MAJORITY)
                .findOneAndUpdate(KEY, Updates.set("enabled", value),
                        new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER)))
                .thenApply(MaintenanceAccess::snapshot);
    }

    public CompletableFuture<Void> change(UUID member, boolean add) {
        var update = add ? Updates.addToSet("entries", member.toString()) : Updates.pull("entries", member.toString());
        return mongo.executeAsync(() -> mongo.getCollection(COLLECTION).withWriteConcern(WriteConcern.MAJORITY)
                .updateOne(KEY, update, new UpdateOptions().upsert(add))).thenApply(ignored -> null);
    }

    private static Snapshot snapshot(Document data) {
        if (data == null) return new Snapshot(false, Set.of());
        return new Snapshot(data.getBoolean("enabled", false), Set.copyOf(data.getList("entries", String.class, List.of())));
    }
}
