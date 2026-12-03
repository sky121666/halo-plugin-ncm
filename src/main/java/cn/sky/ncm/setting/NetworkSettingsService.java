package cn.sky.ncm.setting;

import cn.sky.ncm.client.NcmHttp;
import java.net.URI;
import java.util.Objects;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.ConfigMap;

@Component
public class NetworkSettingsService {
    private final ProxySettings proxies;
    private final NcmHttp http;

    public NetworkSettingsService(ProxySettings proxies, NcmHttp http) {
        this.proxies = proxies;
        this.http = http;
    }

    public Mono<NcmNetworkConfig> read() {
        return proxies.config().map(NetworkSettingsService::snapshot);
    }

    public Mono<NcmNetworkConfig> save(NcmNetworkUpdate request) {
        return Mono.defer(() -> {
            request.validate();
            return proxies.config().flatMap(config -> {
                if (!Objects.equals(request.revision(), SettingsRevision.current(config))) return Mono.error(conflict());
                var group = ProxySettings.advanced(config);
                var previous = group.path("proxy").asText("").strip();
                var reference = ProxySettings.reference(group);
                var draft = request.settings();
                var spec = NcmHttp.parse(draft.proxy());
                draft.applyTo(group);
                return switch (draft.proxyAuth()) {
                    case NONE -> validateChangedProxy(spec, previous)
                        .then(Mono.defer(() -> proxies.publish(config, group, "", null)));
                    case REPLACE -> http.validateProxy(spec, true)
                        .then(Mono.defer(() -> proxies.publish(config, group, "", request.credentials())));
                    case KEEP -> {
                        if (!sameEndpoint(spec, previous)) {
                            throw new ServerWebInputException("更改代理目标时请重新填写凭据或选择无认证");
                        }
                        if (!reference.isEmpty()) {
                            yield proxies.credentials(reference).then(Mono.defer(() -> proxies.publish(config, group, reference, null)));
                        }
                        var oldUri = URI.create(previous);
                        if (oldUri.getRawUserInfo() == null) throw new ServerWebInputException("没有可保留的代理凭据");
                        var inline = ProxySettings.inlineCredentials(oldUri);
                        yield http.validateProxy(spec, true).then(Mono.defer(() -> proxies.publish(config, group, "", inline)));
                    }
                };
            });
        })
            // 协调器可能恰好在读取与更新之间改写元数据。重读后仍须通过原修订号检查。
            .retryWhen(Retry.max(2).filter(OptimisticLockingFailureException.class::isInstance)
                .onRetryExhaustedThrow((retry, signal) -> signal.failure()))
            .map(NetworkSettingsService::snapshot)
            .onErrorMap(OptimisticLockingFailureException.class, error -> conflict());
    }

    private Mono<Void> validateChangedProxy(NcmHttp.ProxySpec spec, String previous) {
        return spec == null || sameEndpoint(spec, previous) ? Mono.empty() : http.validateProxy(spec, false);
    }

    private static boolean sameEndpoint(NcmHttp.ProxySpec candidate, String previous) {
        var old = NcmHttp.parse(ProxySettings.displayAddress(previous));
        return old != null && candidate != null && old.type() == candidate.type() && old.port() == candidate.port()
            && old.host().equalsIgnoreCase(candidate.host());
    }

    private static NcmNetworkConfig snapshot(ConfigMap config) {
        return new NcmNetworkConfig(SettingsRevision.current(config), NcmNetworkSettings.from(ProxySettings.advanced(config)));
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "网络设置已更新，请重新加载后保存");
    }
}
