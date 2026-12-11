package cn.sky.music.provider.qq;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;

/** Serializes QQ read/write/readback sequences for the same upstream account in this JVM. */
final class QqAccountWrites {

    private final Map<String, CompletableFuture<Void>> tails = new HashMap<>();

    <T> Mono<T> run(String accountId, Supplier<Mono<T>> mutation) {
        return Mono.defer(() -> {
            var completed = new CompletableFuture<Void>();
            CompletableFuture<Void> before;
            synchronized (tails) {
                before = tails.put(accountId, completed);
            }
            if (before == null) before = CompletableFuture.completedFuture(null);
            var result = before.thenCompose(ignored -> Mono.defer(mutation).toFuture());
            result.whenComplete((value, error) -> {
                completed.complete(null);
                synchronized (tails) {
                    tails.remove(accountId, completed);
                }
            });
            // Keep verification in sequence even if the caller disconnects.
            return Mono.fromFuture(result, true);
        });
    }
}
