package ai.velocitysector;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.GameProfileRequestEvent;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.util.GameProfile;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

final class LocalOfflineSkins {
    private record Cache(Optional<GameProfile.Property> skin, long until) {}
    private final ProxyServer proxy;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ConcurrentHashMap<String, Cache> cache = new ConcurrentHashMap<>();

    LocalOfflineSkins(ProxyServer proxy) { this.proxy = proxy; }

    @Subscribe
    public EventTask onProfile(GameProfileRequestEvent event) {
        var bind = proxy.getBoundAddress();
        String name = event.getUsername();
        if (event.isOnlineMode() || !bind.getAddress().isLoopbackAddress()
                || !event.getConnection().getRemoteAddress().getAddress().isLoopbackAddress()
                || !name.matches("[A-Za-z0-9_]{1,16}")) return null;
        String key = name.toLowerCase(Locale.ROOT);
        Cache cached = cache.get(key);
        if (cached != null && cached.until() - System.nanoTime() > 0) {
            cached.skin().ifPresent(value -> apply(event, value));
            return null;
        }
        return EventTask.withContinuation(continuation -> profile(
                "https://api.mojang.com/users/profiles/minecraft/" + name)
                .thenCompose(account -> {
                    if (account == null || !account.has("id")) return CompletableFuture.completedFuture(null);
                    String id = account.get("id").getAsString();
                    if (!id.matches("[0-9a-fA-F]{32}")) return CompletableFuture.completedFuture(null);
                    return profile("https://sessionserver.mojang.com/session/minecraft/profile/" + id + "?unsigned=false");
                }).thenApply(LocalOfflineSkins::textures).orTimeout(3500, TimeUnit.MILLISECONDS)
                .whenComplete((skin, error) -> {
                    try {
                        if (cache.size() >= 256) cache.clear();
                        boolean found = error == null && skin != null;
                        cache.put(key, new Cache(found ? Optional.of(skin) : Optional.empty(),
                                System.nanoTime() + TimeUnit.MINUTES.toNanos(found ? 30 : 1)));
                        if (found) apply(event, skin);
                    } finally {
                        continuation.resume();
                    }
                }));
    }

    private void apply(GameProfileRequestEvent event, GameProfile.Property skin) {
        var profile = event.getGameProfile();
        var properties = new java.util.ArrayList<>(profile.getProperties());
        properties.removeIf(property -> property.getName().equals("textures"));
        properties.add(skin);
        event.setGameProfile(profile.withProperties(properties));
    }

    private CompletableFuture<JsonObject> profile(String endpoint) {
        var request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(2)).GET().build();
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(result ->
                result.statusCode() == 200 && result.body().length() <= 32_768
                        ? JsonParser.parseString(result.body()).getAsJsonObject() : null);
    }

    private static GameProfile.Property textures(JsonObject profile) {
        if (profile == null || !profile.has("properties")) return null;
        for (var item : profile.getAsJsonArray("properties")) {
            var property = item.getAsJsonObject();
            if (property.has("name") && "textures".equals(property.get("name").getAsString())
                    && property.has("value") && property.has("signature")) {
                String texture = property.get("value").getAsString(), signature = property.get("signature").getAsString();
                if (texture.length() <= 16_384 && signature.length() <= 2048)
                    return new GameProfile.Property("textures", texture, signature);
            }
        }
        return null;
    }
}
