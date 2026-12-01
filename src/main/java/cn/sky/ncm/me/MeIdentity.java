package cn.sky.ncm.me;

import cn.sky.ncm.account.AccountService.Credentials;
import java.util.Map;

/**
 * 个人音乐空间一次请求所用的网易云身份。
 *
 * @param username       Halo 用户名
 * @param credentials   本人绑定账号的网易云 Cookie 和版本（仅供服务端使用）
 * @param uid            网易云 UID；绑定时没记下来的旧数据为 null，用到时再通过 user_account 查询
 */
public record MeIdentity(String username, Credentials credentials, String uid) {

    public MeIdentity(String username, Map<String, String> cookie, String uid) {
        this(username, new Credentials(cookie, null), uid);
    }

    public Map<String, String> cookie() {
        return credentials.cookie();
    }

    public MeIdentity withUid(String newUid) {
        return new MeIdentity(username, credentials, newUid);
    }

    @Override
    public String toString() {
        // 不把 Cookie 打进日志
        return "MeIdentity[username=" + username + ", uid=" + uid + "]";
    }
}
