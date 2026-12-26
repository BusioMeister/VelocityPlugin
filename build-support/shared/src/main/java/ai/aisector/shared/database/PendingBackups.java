package ai.aisector.shared.database;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

import java.time.Duration;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** A queued restore lives on the original death backup so marking and queueing are one write. */
public final class PendingBackups {
    private static final String COLLECTION = "death_backups";
    private static final String RECIPIENT = "restore_recipient";
    private static final String EXPIRES = "restore_queue_until";
    private static final String CONSUMER = "restore_consumer";
    private static final String RESTORE = "restore_claim";
    private final MongoDatabaseManager mongo;
    private final CompletableFuture<String> index;

    public enum Schedule { QUEUED, ALREADY_USED, RECIPIENT_BUSY }
    public record Pickup(ObjectId backup, UUID recipient, UUID consumer, String inventory) {}

    public PendingBackups(MongoDatabaseManager mongo) {
        this.mongo = mongo;
        index = mongo.executeAsync(() -> collection().createIndex(Indexes.ascending(RECIPIENT),
                new IndexOptions().unique(true).name("unique_pending_death_restore")
                        .partialFilterExpression(Filters.exists(RECIPIENT))));
    }

    public CompletableFuture<Schedule> queue(ObjectId backup, UUID recipient, String admin, String restoreToken) {
        Bson unused = Filters.or(Filters.eq("restored_by", "Nikt"), Filters.eq("restored_by", null));
        Bson mark = Updates.combine(Updates.set("restored_by", admin), Updates.currentDate("restored_at"),
                Updates.set(RESTORE, restoreToken));
        return queue(backup, recipient, unused, mark);
    }

    public CompletableFuture<Schedule> queueMarked(ObjectId backup, UUID recipient, String admin, String restoreToken) {
        Bson marked = Filters.and(Filters.eq("restored_by", admin), Filters.eq(RESTORE, restoreToken));
        return queue(backup, recipient, marked, null);
    }

    private CompletableFuture<Schedule> queue(ObjectId backup, UUID recipient, Bson allowed, Bson mark) {
        return index.thenCompose(ignored -> mongo.executeAsync(() -> {
            Date now = new Date();
            var recipientFilter = recipient(recipient);
            collection().updateOne(Filters.and(recipientFilter, Filters.lte(EXPIRES, now), Filters.exists(CONSUMER, false)),
                    Updates.combine(Updates.unset(RECIPIENT), Updates.unset(EXPIRES)));
            Bson queue = Updates.combine(Updates.set(RECIPIENT, recipient.toString()),
                    Updates.set(EXPIRES, Date.from(now.toInstant().plus(Duration.ofHours(24)))),
                    Updates.currentDate("restore_queued_at"));
            Bson match = Filters.and(Filters.eq("_id", backup), Filters.eq("victim_uuid", recipient.toString()),
                    Filters.exists(RECIPIENT, false), Filters.exists("restore_queued_at", false), allowed);
            try {
                return collection().updateOne(match, mark == null ? queue : Updates.combine(queue, mark)).getMatchedCount() == 1
                        ? Schedule.QUEUED : Schedule.ALREADY_USED;
            } catch (MongoWriteException conflict) {
                if (conflict.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) throw conflict;
                return Schedule.RECIPIENT_BUSY;
            }
        }));
    }

    public CompletableFuture<Pickup> claim(UUID recipient, UUID consumer) {
        return index.thenCompose(ignored -> mongo.executeAsync(() -> {
            var row = collection().findOneAndUpdate(Filters.and(recipient(recipient), Filters.gt(EXPIRES, new Date()),
                            Filters.exists(CONSUMER, false)), Updates.set(CONSUMER, consumer.toString()),
                    new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
                            .projection(Projections.include("inventory_data")));
            return row == null ? null : new Pickup(row.getObjectId("_id"), recipient, consumer, row.getString("inventory_data"));
        }));
    }

    /** Finds the identity of an interrupted application, without returning inventory to apply again. */
    public CompletableFuture<Pickup> findClaimed(UUID recipient) {
        return index.thenCompose(ignored -> mongo.executeAsync(() -> {
            var row = collection().find(Filters.and(recipient(recipient), Filters.exists(CONSUMER)))
                    .projection(Projections.include(CONSUMER)).first();
            return row == null ? null : new Pickup(row.getObjectId("_id"), recipient,
                    UUID.fromString(row.getString(CONSUMER)), null);
        }));
    }

    /** A release is valid only when the consumer has not started applying the inventory. */
    public CompletableFuture<Boolean> releaseUnapplied(Pickup pickup) {
        return updatePickup(pickup, Updates.unset(CONSUMER));
    }

    public CompletableFuture<Boolean> complete(Pickup pickup) {
        return updatePickup(pickup, Updates.combine(Updates.unset(RECIPIENT), Updates.unset(EXPIRES),
                Updates.unset(CONSUMER), Updates.currentDate("restore_completed_at")));
    }

    private CompletableFuture<Boolean> updatePickup(Pickup pickup, Bson update) {
        Bson match = Filters.and(Filters.eq("_id", pickup.backup()), recipient(pickup.recipient()),
                Filters.eq(CONSUMER, pickup.consumer().toString()));
        return mongo.executeAsync(() -> collection().updateOne(match, update).getMatchedCount() == 1);
    }

    private static Bson recipient(UUID recipient) { return Filters.eq(RECIPIENT, recipient.toString()); }

    private MongoCollection<Document> collection() {
        return mongo.getCollection(COLLECTION).withWriteConcern(WriteConcern.MAJORITY);
    }
}
