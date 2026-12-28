package cn.sky.music.app;

import static org.springdoc.core.fn.builders.apiresponse.Builder.responseBuilder;
import static org.springdoc.core.fn.builders.arrayschema.Builder.arraySchemaBuilder;
import static org.springdoc.core.fn.builders.content.Builder.contentBuilder;
import static org.springdoc.core.fn.builders.parameter.Builder.parameterBuilder;
import static org.springdoc.core.fn.builders.requestbody.Builder.requestBodyBuilder;
import static org.springdoc.core.fn.builders.schema.Builder.schemaBuilder;

import io.swagger.v3.oas.annotations.enums.Explode;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.enums.ParameterStyle;
import org.springdoc.core.fn.builders.operation.Builder;
import org.springframework.http.MediaType;

/**
 * Springdoc Functional Router OpenAPI 声明辅助方法（确保 {@code generateOpenApiDocs} 导出完整强类型参数、请求头与 DTO）。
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

    static Builder queryBooleanParam(Builder b, String name, String description) {
        return b.parameter(parameterBuilder()
            .in(ParameterIn.QUERY)
            .name(name)
            .required(false)
            .description(description)
            .schema(schemaBuilder().type("boolean")));
    }

    static Builder queryIds(Builder b, boolean required, int maxItems, String description) {
        return b.parameter(parameterBuilder()
            .in(ParameterIn.QUERY)
            .name("id")
            .required(required)
            .description(description)
            .style(ParameterStyle.FORM)
            .explode(Explode.TRUE)
            .array(arraySchemaBuilder().schema(schemaBuilder().type("string")).minItems(1).maxItems(maxItems)));
    }

    static Builder headerParam(Builder b, String name, String description) {
        return b.parameter(parameterBuilder()
            .in(ParameterIn.HEADER)
            .name(name)
            .required(false)
            .description(description)
            .schema(schemaBuilder().type("string")));
    }

    static Builder libraryDeleteHeaders(Builder b) {
        return revisionHeaders(b, "清空时传所见清单修订，删除单项时传该文档修订");
    }

    static Builder revisionHeaders(Builder b, String description) {
        return writeHeader(b).parameter(parameterBuilder()
            .in(ParameterIn.HEADER)
            .name("X-Music-Expected-Revision")
            .required(true)
            .description(description)
            .schema(schemaBuilder().type("string")));
    }

    static Builder expectedOwnerHeader(Builder b) {
        return headerParam(b, RequestGuard.EXPECTED_OWNER_HEADER, "校验前端记录的 Halo 会话 ownerKey");
    }

    static Builder writeHeader(Builder b) {
        return headerParam(b, RequestGuard.WRITE_HEADER,
            "同源写操作防 CSRF 标记（浏览器 Cookie 会话必填 \"1\"，PAT Bearer 可省略）");
    }

    static Builder jsonBody(Builder b, Class<?> bodyType, boolean required) {
        return jsonBody(b, jsonContent(schemaBuilder().implementation(bodyType)), required);
    }

    static Builder jsonObjectBody(Builder b, boolean required) {
        return jsonBody(b, jsonContent(schemaBuilder().type("object")), required);
    }

    private static Builder jsonBody(Builder b, org.springdoc.core.fn.builders.content.Builder content, boolean required) {
        return b.requestBody(requestBodyBuilder().required(required).content(content));
    }

    static Builder okJson(Builder b, Class<?> responseType) {
        return okJson(b, jsonContent(schemaBuilder().implementation(responseType)));
    }

    static Builder okJsonObject(Builder b) {
        return okJson(b, jsonContent(schemaBuilder().type("object")));
    }

    private static Builder okJson(Builder b, org.springdoc.core.fn.builders.content.Builder content) {
        return b.response(responseBuilder().responseCode("200").description("OK").content(content));
    }

    private static org.springdoc.core.fn.builders.content.Builder jsonContent(
        org.springdoc.core.fn.builders.schema.Builder schema
    ) {
        return contentBuilder().mediaType(MediaType.APPLICATION_JSON_VALUE).schema(schema);
    }
}
