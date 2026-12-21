package ai.aisector.shared.database;

import com.mongodb.WriteConcern;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import org.bson.Document;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class PrivateMessagePreferences {
    public static final String COLLECTION = "private_message_preferences";
    private final MongoDatabaseManager mongo;

    public PrivateMessagePreferences(MongoDatabaseManager mongo) { this.mongo = mongo; }

    public CompletableFuture<Boolean> toggle(UUID player) {
        var current = new Document("$ifNull", List.of("$disabled", false));
        var toggle = new Document("$set", new Document("disabled", new Document("$not", List.of(current))));
        return mongo.executeAsync(() -> mongo.getCollection(COLLECTION).withWriteConcern(WriteConcern.MAJORITY)
                .findOneAndUpdate(Filters.eq("_id", player.toString()), List.of(toggle),
                        new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER))
                .getBoolean("disabled", false));
    }

    public CompletableFuture<Boolean> blocks(UUID target, UUID sender, boolean permissionBypass) {
        if (permissionBypass) return CompletableFuture.completedFuture(false);
        return mongo.findOneAsync(COLLECTION, Filters.eq("_id", target.toString())).thenCompose(settings -> {
            if (settings == null || !settings.getBoolean("disabled", false)) return CompletableFuture.completedFuture(false);
            return mongo.findOneAsync(COLLECTION, Filters.eq("_id", sender.toString()))
                    .thenApply(profile -> profile == null || !profile.getBoolean("legacyBypass", false));
        });
    }
}
