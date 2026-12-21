package ai.aisector.shared.database;

import com.mongodb.WriteConcern;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOptions;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class NetworkBans {
    public static final String COLLECTION = "network_bans";
    private final MongoDatabaseManager mongo;

    public record Ban(String type, String subject, String name, String reason, String by,
                      long created, long expires, String generation) {
        public Ban {
            if (!"user".equals(type) && !"ip".equals(type)) throw new IllegalArgumentException("Invalid ban type");
            Objects.requireNonNull(subject);
            Objects.requireNonNull(name);
            Objects.requireNonNull(reason);
            Objects.requireNonNull(by);
            Objects.requireNonNull(generation);
        }

        private Document document() {
            return new Document("_id", key(type, subject)).append("type", type).append("subject", subject)
                    .append("name", name).append("reason", reason).append("bannedBy", by)
                    .append("createdAt", created).append("expiresAt", expires).append("generation", generation);
        }

        private static Ban read(Document row) {
            Number expiry = row.get("expiresAt", Number.class);
            return new Ban(row.getString("type"), row.getString("subject"), row.getString("name"),
                    row.getString("reason"), row.getString("bannedBy"), row.get("createdAt", Number.class).longValue(),
                    expiry == null ? -1 : expiry.longValue(), row.getString("generation"));
        }
    }

    public NetworkBans(MongoDatabaseManager mongo) { this.mongo = mongo; }

    public CompletableFuture<Void> put(Ban ban) {
        var doc = ban.document();
        return mongo.executeAsync(() -> mongo.getCollection(COLLECTION).withWriteConcern(WriteConcern.MAJORITY)
                .replaceOne(Filters.eq("_id", doc.getString("_id")), doc, new ReplaceOptions().upsert(true)))
                .thenApply(ignored -> null);
    }

    public CompletableFuture<Long> remove(String type, String subject) {
        return mongo.executeAsync(() -> mongo.getCollection(COLLECTION).withWriteConcern(WriteConcern.MAJORITY)
                .deleteOne(Filters.eq("_id", key(type, subject))).getDeletedCount());
    }

    public CompletableFuture<Ban> active(UUID player, String ip) {
        var userKey = key("user", player.toString());
        var ids = ip == null ? List.of(userKey) : List.of(userKey, key("ip", ip));
        return mongo.findManyAsync(COLLECTION, Filters.and(Filters.in("_id", ids), current()))
                .thenApply(rows -> rows.stream().sorted(java.util.Comparator.comparing(row -> !userKey.equals(row.getString("_id"))))
                        .findFirst().map(Ban::read).orElse(null));
    }

    public CompletableFuture<List<Ban>> list(String type, int max) {
        return mongo.executeAsync(() -> mongo.getCollection(COLLECTION)
                .find(Filters.and(Filters.eq("type", type), current())).limit(max).into(new ArrayList<>()))
                .thenApply(rows -> rows.stream().map(Ban::read).toList());
    }

    public CompletableFuture<String> index() {
        return mongo.executeAsync(() -> mongo.getCollection(COLLECTION)
                .createIndex(new Document("type", 1).append("expiresAt", 1)));
    }

    private static Bson current() {
        return Filters.or(Filters.eq("expiresAt", -1L), Filters.gt("expiresAt", System.currentTimeMillis()),
                Filters.exists("expiresAt", false));
    }

    private static String key(String type, String subject) { return type + ":" + subject; }
}
