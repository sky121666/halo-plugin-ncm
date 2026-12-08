package cn.sky.music.app;

import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.MusicProvider;
import java.time.Instant;
import java.util.UUID;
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
        String musicNodeId
    ) {
        return new AccountPoolService(client, secretStore, clock, admission, musicNodeId);
    }

    @Bean
    public RateLimiter musicRateLimiter(MusicProvider.MusicClock clock) {
        return new RateLimiter(8192, clock);
    }

    @Bean
    public MediaTicketService mediaTicketService(MusicProvider.MusicClock clock) {
        return new MediaTicketService(MediaTicketService.randomKey(), clock);
    }
}
