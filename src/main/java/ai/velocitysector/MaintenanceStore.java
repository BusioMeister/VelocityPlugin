package ai.velocitysector;

import ai.aisector.shared.database.MaintenanceAccess;
import ai.aisector.shared.database.MaintenanceAccess.Snapshot;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class MaintenanceStore {
    private final MaintenanceAccess mongo;

    MaintenanceStore(MaintenanceAccess mongo) {
        this.mongo = mongo;
    }

    CompletableFuture<Snapshot> read() {
        return mongo.read();
    }

    CompletableFuture<Snapshot> enabled(boolean enabled) {
        return mongo.enabled(enabled);
    }

    CompletableFuture<Void> change(UUID member, boolean add) {
        return mongo.change(member, add);
    }

    CompletableFuture<Boolean> denies(String uuid) {
        return mongo.read().thenApply(access -> access.enabled() && !access.entries().contains(uuid));
    }
}
