package cn.sky.ncm.gateway;

import cn.sky.ncm.account.AccountService.Credentials;
import java.util.Map;

/**
 * 本次请求用谁的网易云身份。
 *
 * @param kind anonymous（游客）/ user（当前 Halo 用户本人绑定的账号）
 */
public record Identity(String kind, Map<String, String> cookie, String username, String revision) {

    public Identity(String kind, Map<String, String> cookie) {
        this(kind, cookie, null, null);
    }

    public static Identity anonymous() {
        return new Identity("anonymous", Map.of());
    }

    static Identity bound(String username, Credentials credentials) {
        return new Identity("user", credentials.cookie(), username, credentials.revision());
    }

    @Override
    public String toString() {
        return "Identity[" + kind + "]";
    }
}
