package ai.velocitysector;

import ai.aisector.shared.database.MaintenanceAccess;
import ai.aisector.shared.database.MaintenanceAccess.Snapshot;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class MaintenanceStore {
    private final RedisManager redis;
    private final MaintenanceAccess mongo;

    MaintenanceStore(RedisManager redis, MaintenanceAccess mongo) {
        this.redis = redis;
        this.mongo = mongo;
    }

    CompletableFuture<Snapshot> read() {
        if (mongo != null) return mongo.read();
        return redis.executeAsync(jedis -> new Snapshot(jedis.exists("maintenance:enabled"), jedis.smembers("whitelist:players")));
    }

    CompletableFuture<Snapshot> enabled(boolean enabled) {
        if (mongo != null) return mongo.enabled(enabled);
        return redis.executeAsync(jedis -> {
            var entries = enabled ? jedis.smembers("whitelist:players") : java.util.Set.<String>of();
            if (enabled) jedis.set("maintenance:enabled", "1");
            else jedis.del("maintenance:enabled");
            return new Snapshot(enabled, entries);
        });
    }

    CompletableFuture<Void> change(UUID member, boolean add) {
        if (mongo != null) return mongo.change(member, add);
        return redis.executeAsync(jedis -> {
            if (add) jedis.sadd("whitelist:players", member.toString());
            else jedis.srem("whitelist:players", member.toString());
            return null;
        });
    }

    CompletableFuture<Boolean> denies(String uuid) {
        if (mongo != null) return mongo.read().thenApply(access -> access.enabled() && !access.entries().contains(uuid));
        return redis.executeAsync(jedis -> jedis.exists("maintenance:enabled") && !jedis.sismember("whitelist:players", uuid));
    }
}
