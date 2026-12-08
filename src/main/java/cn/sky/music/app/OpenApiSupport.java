package cn.sky.music.app;

import static org.springdoc.core.fn.builders.apiresponse.Builder.responseBuilder;
import static org.springdoc.core.fn.builders.content.Builder.contentBuilder;
import static org.springdoc.core.fn.builders.parameter.Builder.parameterBuilder;
import static org.springdoc.core.fn.builders.requestbody.Builder.requestBodyBuilder;
import static org.springdoc.core.fn.builders.schema.Builder.schemaBuilder;

import io.swagger.v3.oas.annotations.enums.ParameterIn;
import org.springdoc.core.fn.builders.operation.Builder;
import org.springframework.http.MediaType;

/**
 * Springdoc Functional Router OpenAPI 声明辅助方法（确保 {@code generateApiClient} 生成完整强类型参数、请求头与 DTO）。
 */
final class OpenApiSupport {

    private OpenApiSupport() {
    }

    static Builder pathParam(Builder b, String name, String description) {
        return b.parameter(parameterBuilder()
            .in(ParameterIn.PATH)
            .name(name)
            .required(true)
            .description(description)
            .schema(schemaBuilder().type("string")));
    }

    static Builder queryParam(Builder b, String name, boolean required, String description) {
        return b.parameter(parameterBuilder()
            .in(ParameterIn.QUERY)
            .name(name)
            .required(required)
            .description(description)
            .schema(schemaBuilder().type("string")));
    }

    static Builder queryIntParam(Builder b, String name, boolean required, String description) {
        return b.parameter(parameterBuilder()
            .in(ParameterIn.QUERY)
            .name(name)
            .required(required)
            .description(description)
            .schema(schemaBuilder().type("integer").format("int32")));
    }

    static Builder writeHeader(Builder b) {
        return b.parameter(parameterBuilder()
            .in(ParameterIn.HEADER)
            .name(RequestGuard.WRITE_HEADER)
            .required(false)
            .description("同源写操作防 CSRF 标记（浏览器 Cookie 会话必填 \"1\"，PAT Bearer 可省略）")
            .schema(schemaBuilder().type("string")));
    }

    static Builder jsonBody(Builder b, Class<?> bodyType, boolean required) {
        return b.requestBody(requestBodyBuilder()
            .required(required)
            .content(contentBuilder()
                .mediaType(MediaType.APPLICATION_JSON_VALUE)
                .schema(schemaBuilder().implementation(bodyType))));
    }

    static Builder okJson(Builder b, Class<?> responseType) {
        return b.response(responseBuilder()
            .responseCode("200")
            .description("OK")
            .content(contentBuilder()
                .mediaType(MediaType.APPLICATION_JSON_VALUE)
                .schema(schemaBuilder().implementation(responseType))));
    }
}
