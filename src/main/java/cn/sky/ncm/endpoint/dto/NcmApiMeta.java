package cn.sky.ncm.endpoint.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import lombok.Data;

/** 一个网易云接口的用途、参数说明和访问条件 */
@Data
@Schema(description = "一个网易云接口的用途、参数说明和访问条件")
public class NcmApiMeta {

    @Schema(description = "接口名（上游 module 文件名）", requiredMode = Schema.RequiredMode.REQUIRED)
    private String name;

    @Schema(description = "能力分类：公开只读、本人只读、本人写入、登录流程、内部管理",
        requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"public", "personal", "write", "auth", "admin"})
    private String tier;

    @Schema(description = "移植状态", requiredMode = Schema.RequiredMode.REQUIRED,
        allowableValues = {"ready", "custom", "unsupported", "manual", "disabled"})
    private String status;

    @Schema(description = "通用调用路径（相对 /apis/api.ncm.5ee.net/v1alpha1），内部和未实现接口为空",
        requiredMode = Schema.RequiredMode.REQUIRED)
    private String path;

    @Schema(description = "接口已实现且具有通用调用入口，实际请求仍需满足权限与绑定要求",
        requiredMode = Schema.RequiredMode.REQUIRED)
    private Boolean open;

    @Schema(description = "旧接口调试入口已停用，固定为 false", deprecated = true,
        requiredMode = Schema.RequiredMode.REQUIRED)
    private Boolean debuggable;

    @Schema(description = "是否只能由 Halo 超级管理员通过通用接口入口调用",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED)
    private Boolean adminOnly;

    @Schema(description = "通用调用入口支持的方法及各自的访问条件。无通用入口时为空数组",
        requiredMode = Schema.RequiredMode.REQUIRED)
    private List<Access> access;

    @Schema(description = "接口用途，中文说明", requiredMode = Schema.RequiredMode.REQUIRED)
    private String description;

    @Schema(description = "已核实的请求参数说明，键为请求参数名，空对象表示暂无参数说明",
        requiredMode = Schema.RequiredMode.REQUIRED)
    private Map<String, String> parameters;

    @Schema(name = "NcmApiAccess", description = "单个 HTTP 方法的调用身份与写入校验")
    public record Access(
        @Schema(allowableValues = {"GET", "POST"}) String method,
        @Schema(description = "Halo 身份要求", allowableValues = {"anonymous", "authenticated", "super-admin"})
        String haloAccess,
        @Schema(description = "网易云调用身份", allowableValues = {"guest", "own-binding"}) String neteaseIdentity,
        @Schema(description = "是否须提供 X-NCM-Request: 1 并通过同源写入检查") boolean requiresWriteCheck) {
    }
}
