package cn.sky.ncm.client;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.List;

/**
 * 对应上游 request 返回的 { status, body, cookie }。
 *
 * @param redirect 非空时网关返回 302 跳转到这个地址（上游 redirectUrl）
 * @param transportStatus 转换业务码前的 HTTP 状态，本地生成的响应沿用 status
 */
public record NcmResponse(int status, JsonNode body, List<String> cookies, String redirect, int transportStatus) {

    public NcmResponse {
        cookies = cookies == null ? List.of() : cookies;
    }

    public NcmResponse(int status, JsonNode body, List<String> cookies) {
        this(status, body, cookies, null);
    }

    public NcmResponse(int status, JsonNode body, List<String> cookies, String redirect) {
        this(status, body, cookies, redirect, status);
    }

    public static NcmResponse error(int status, String msg) {
        var body = JsonNodeFactory.instance.objectNode();
        body.put("code", status);
        body.put("msg", msg);
        return new NcmResponse(status, body, List.of());
    }

    /** 上游 Promise.reject({ status, body: { code, message } }) 的写法。 */
    public static NcmResponse message(int status, String message) {
        var body = JsonNodeFactory.instance.objectNode();
        body.put("code", status);
        body.put("message", message);
        return new NcmResponse(status, body, List.of());
    }

    public static NcmResponse ok(JsonNode body, List<String> cookies) {
        return new NcmResponse(200, body, cookies);
    }

    public static NcmResponse redirect(String url, List<String> cookies) {
        return new NcmResponse(302, JsonNodeFactory.instance.textNode(""), cookies, url);
    }

    public NcmResponse withBody(JsonNode newBody) {
        return new NcmResponse(status, newBody, cookies, redirect, transportStatus);
    }

    public boolean ok() {
        return status == 200;
    }

    public int businessCode() {
        return body != null && body.has("code") ? body.path("code").asInt(0) : status;
    }

    public boolean successful() {
        return ok() && transportStatus >= 200 && transportStatus < 300
            && body != null && !body.isNull() && !body.isMissingNode() && businessCode() == 200;
    }

    /** 估算已解码响应的内存占用，超过预算就停止遍历，避免再复制一份 JSON。 */
    public long estimatedBytes(long budget) {
        long bytes = 128L + (redirect == null ? 0 : 2L * redirect.length());
        for (String cookie : cookies) {
            bytes += 48L + 2L * cookie.length();
        }
        if (body == null || bytes > budget) {
            return bytes;
        }
        try (var parser = body.traverse()) {
            JsonToken token;
            while (bytes <= budget && (token = parser.nextToken()) != null) {
                bytes += 80L; // 节点、容器槽位及引用的保守估值。
                if (token == JsonToken.FIELD_NAME || token.isScalarValue()) {
                    bytes += 2L * parser.getTextLength();
                }
            }
            return bytes;
        } catch (IOException ignored) {
            return budget + 1;
        }
    }

    /** 只使用网易云明确返回的登录失效业务码。 */
    public boolean sessionExpired() {
        if (transportStatus == 429 || transportStatus >= 500 || (status != 200 && status != 301)) {
            return false;
        }
        ObjectNode json = bodyObject();
        return json.path("code").asInt(json.path("body").path("code").asInt(-1)) == 301;
    }

    /** body 不是对象时返回空对象，方便 path() 取值。 */
    public ObjectNode bodyObject() {
        return body instanceof ObjectNode on ? on : JsonNodeFactory.instance.objectNode();
    }
}
