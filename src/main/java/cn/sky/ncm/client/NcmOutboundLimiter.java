package cn.sky.ncm.client;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import reactor.core.publisher.Mono;

/** 同一实例的出站并发上限，以及网易云限流后的按主机退避。 */
final class NcmOutboundLimiter {

    private static final int DEFAULT_RETRY_SECONDS = 15;
    private static final int MAX_RETRY_SECONDS = 120;

    private final Semaphore slots;
    private final Clock clock;
    private final ConcurrentHashMap<String, Instant> cooldowns = new ConcurrentHashMap<>();

    NcmOutboundLimiter(int maxConcurrent, Clock clock) {
        this.slots = new Semaphore(maxConcurrent);
        this.clock = clock;
    }

    Mono<ClientResponse> exchange(ClientRequest request, ExchangeFunction transport) {
        return Mono.defer(() -> {
            String host = host(request.url());
            Instant now = clock.instant();
            Instant until = cooldowns.get(host);
            if (until != null && until.isAfter(now)) {
                long seconds = until.getEpochSecond() - now.getEpochSecond();
                return tooManyRequests(Math.max(1, seconds));
            }
            if (!slots.tryAcquire()) {
                return tooManyRequests(1);
            }
            var released = new AtomicBoolean();
            Runnable release = () -> {
                if (released.compareAndSet(false, true)) {
                    slots.release();
                }
            };
            return Mono.defer(() -> transport.exchange(request))
                .map(response -> {
                    if (response.statusCode().value() == 429) {
                        backoff(request.url(), response.headers().asHttpHeaders().getFirst(HttpHeaders.RETRY_AFTER));
                    }
                    // Headers can arrive well before the full body. Keep the slot until the body ends.
                    return response.mutate()
                        .body(body -> body.doOnTerminate(release).doOnCancel(release))
                        .build();
                })
                .doOnError(error -> release.run())
                .doOnCancel(release);
        });
    }

    void backoff(URI url, String retryAfter) {
        Instant now = clock.instant();
        cooldowns.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
        Instant until = now.plusSeconds(retrySeconds(retryAfter, now));
        cooldowns.merge(host(url), until, (current, next) -> current.isAfter(next) ? current : next);
    }

    private static long retrySeconds(String header, Instant now) {
        if (header == null) {
            return DEFAULT_RETRY_SECONDS;
        }
        String value = header.trim();
        try {
            return clamp(Long.parseLong(value));
        } catch (NumberFormatException ignored) {
            try {
                var date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
                return clamp(date.toEpochSecond() - now.getEpochSecond());
            } catch (DateTimeParseException invalid) {
                return DEFAULT_RETRY_SECONDS;
            }
        }
    }

    private static long clamp(long seconds) {
        return Math.max(1, Math.min(MAX_RETRY_SECONDS, seconds));
    }

    private static String host(URI url) {
        String host = url.getHost();
        if (host == null) {
            throw new IllegalArgumentException("网易云出站地址无效");
        }
        return host.toLowerCase(Locale.ROOT);
    }

    private static Mono<ClientResponse> tooManyRequests(long seconds) {
        return Mono.just(ClientResponse.create(HttpStatus.TOO_MANY_REQUESTS)
            .header(HttpHeaders.RETRY_AFTER, Long.toString(seconds))
            .build());
    }
}
