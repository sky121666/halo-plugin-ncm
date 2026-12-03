package cn.sky.ncm.setting;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;
import org.springframework.web.server.ServerWebInputException;

@Schema(requiredProperties = {"revision", "settings"})
public record NcmNetworkUpdate(Long revision, NcmNetworkSettings settings,
                               @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String username,
                               @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password) {
    void validate() {
        if (revision == null || revision < 0 || settings == null) {
            throw new ServerWebInputException("网络设置或修订号无效");
        }
        settings.validate();
        if (settings.proxyAuth() == NcmNetworkSettings.ProxyAuth.REPLACE) {
            if (username == null || username.isBlank() || password == null || password.isEmpty()
                || username.length() > 255 || password.length() > 1024
                || username.chars().anyMatch(Character::isISOControl) || password.chars().anyMatch(Character::isISOControl)) {
                throw new ServerWebInputException("请填写有效的代理账号和密码");
            }
        } else if (username != null || password != null) {
            throw new ServerWebInputException("仅更换代理凭据时可以提交账号和密码");
        }
    }

    Map<String, String> credentials() {
        return Map.of("username", username, "password", password);
    }

    @Override
    public String toString() {
        return "NcmNetworkUpdate[revision=" + revision + "]";
    }
}
