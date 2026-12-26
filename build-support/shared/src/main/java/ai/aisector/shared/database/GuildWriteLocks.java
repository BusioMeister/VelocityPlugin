package ai.aisector.shared.database;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import org.bson.Document;

import java.util.Date;
import java.util.Objects;

/** Persistent exclusion: a slow or interrupted process cannot lose its lock to a timer. */
public final class GuildWriteLocks {
    public static final String COLLECTION = "guild_write_locks";
    private final MongoDatabaseManager mongo;
    private final String owner;

    public GuildWriteLocks(MongoDatabaseManager mongo, String owner) {
        this.mongo = Objects.requireNonNull(mongo);
        this.owner = Objects.requireNonNull(owner);
    }

    public boolean tryAcquire(String key, String token) {
        try {
            collection().insertOne(new Document("_id", key).append("token", token).append("owner", owner)
                    .append("acquiredAt", new Date()));
            return true;
        } catch (MongoWriteException conflict) {
            if (conflict.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) throw conflict;
            return false;
        }
    }

    public boolean release(String key, String token) {
        return collection().deleteOne(Filters.and(Filters.eq("_id", key), Filters.eq("token", token),
                Filters.eq("owner", owner))).getDeletedCount() == 1;
    }

    private MongoCollection<Document> collection() {
        return mongo.getCollection(COLLECTION).withWriteConcern(WriteConcern.MAJORITY);
    }
}
