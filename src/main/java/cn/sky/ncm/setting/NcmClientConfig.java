package cn.sky.ncm.setting;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "ncm.5ee.net", version = "v1alpha1", kind = "NcmClientConfig",
    plural = "ncmclientconfigs", singular = "ncmclientconfig")
@Schema(description = "网抑云前端偏好。个人配置和站点默认由配置同步接口分别读写。")
public class NcmClientConfig extends AbstractExtension {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec;

    @Schema(requiredProperties = {"clientId", "schemaVersion", "config"})
    public record Spec(
        @Schema(description = "客户端标识", example = "folia") String clientId,
        @Schema(description = "个人配置的内部归属标识。站点默认无归属者") String ownerKey,
        @Schema(description = "客户端配置规范的版本", example = "1") int schemaVersion,
        @Schema(description = "通过该客户端字段白名单的偏好配置") Map<String, Object> config,
        @Schema(description = "站点默认的上一份配置快照，用于恢复") Map<String, Object> previousConfig) {
    }
}
