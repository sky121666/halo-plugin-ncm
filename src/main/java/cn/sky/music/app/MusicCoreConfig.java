package cn.sky.music.app;

import cn.sky.music.core.featured.PreflightJobService;
import cn.sky.music.core.http.SafeHttpClientImpl;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SafeNetworkGuard;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.MusicProvider;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import run.halo.app.extension.ReactiveExtensionClient;

@Configuration
public class MusicCoreConfig {

    @Bean
    public MusicProvider.MusicClock musicClock() {
        return Instant::now;
    }

    @Bean
    public PoolAdmission poolAdmission() {
        return PoolAdmission.defaults();
    }

    @Bean
    public String musicNodeId() {
        String env = System.getenv("HOSTNAME");
        String prefix = (env != null && !env.isBlank()) ? env.trim() : "node";
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Bean
    public AccountPoolService accountPoolService(
        ReactiveExtensionClient client,
        V1SecretStore secretStore,
        MusicProvider.MusicClock clock,
        PoolAdmission admission,
        @Qualifier("musicNodeId") String musicNodeId
    ) {
        return new AccountPoolService(client, secretStore, clock, admission, musicNodeId);
    }

    @Bean
    public SafeHttpClientImpl safeHttpClient(ReactiveExtensionClient client, MusicSettings settings) {
        return new SafeHttpClientImpl(
            serverId -> client.fetch(ServerDefinition.class, ServerDefinition.extensionName(serverId))
                .filter(def -> def.getSpec() != null && !def.getSpec().isRetired())
                .map(def -> {
                    var s = def.getSpec();
                    List<SafeNetworkGuard.Cidr> cidrs = s.getAllowedLanCidrs() == null
                        ? List.of()
                        : s.getAllowedLanCidrs().stream().map(SafeNetworkGuard.Cidr::parse).toList();
                    return new SafeNetworkGuard.ServerTrustPolicy(
                        URI.create(s.getBaseUrl()), s.isAllowLan(), cidrs, s.getSpkiSha256Pins());
                }),
            () -> settings.network().map(MusicSettings.Network::outboundProxy));
    }

    @Bean
    public PreflightJobService preflightJobService(MusicProvider.MusicClock clock) {
        return new PreflightJobService(clock);
    }

    @Bean
    public RateLimiter musicRateLimiter(MusicProvider.MusicClock clock) {
        return new RateLimiter(8192, clock);
    }

    @Bean
    public MediaTicketService mediaTicketService(SecretBox secretBox, MusicProvider.MusicClock clock) {
        byte[] derived = secretBox.deriveSubKeyOrNull("media-ticket-hmac-v1");
        return new MediaTicketService(derived != null ? derived : MediaTicketService.randomKey(), clock);
    }

    @Bean
    public byte[] riskTokenHmacKey(SecretBox secretBox) {
        byte[] derived = secretBox.deriveSubKeyOrNull("risk-token-hmac-v1");
        return derived != null ? derived : MediaTicketService.randomKey();
    }
}
