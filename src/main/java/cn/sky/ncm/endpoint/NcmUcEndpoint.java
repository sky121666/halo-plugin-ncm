package cn.sky.ncm.endpoint;

import cn.sky.ncm.security.NcmRequestSecurity;
import static cn.sky.ncm.endpoint.EndpointSupport.captchaBody;
import static cn.sky.ncm.endpoint.EndpointSupport.cellphoneBody;
import static cn.sky.ncm.endpoint.EndpointSupport.jsonBody;
import static cn.sky.ncm.endpoint.EndpointSupport.noContent;
import static cn.sky.ncm.endpoint.EndpointSupport.op;
import static cn.sky.ncm.endpoint.EndpointSupport.privateOk;
import static cn.sky.ncm.endpoint.EndpointSupport.qrConfirmKey;
import static cn.sky.ncm.endpoint.EndpointSupport.qrKey;
import static cn.sky.ncm.endpoint.EndpointSupport.qrKeyParam;
import static cn.sky.ncm.endpoint.EndpointSupport.returns;
import static cn.sky.ncm.endpoint.EndpointSupport.returnsNothing;
import static cn.sky.ncm.endpoint.EndpointSupport.username;
import static cn.sky.ncm.endpoint.EndpointSupport.writeHeader;
import static cn.sky.ncm.endpoint.EndpointSupport.writeUsername;

import cn.sky.ncm.account.AccountService;
import cn.sky.ncm.account.PhoneLoginService;
import cn.sky.ncm.account.QrLoginService;
import cn.sky.ncm.endpoint.dto.NcmAccountView;
import cn.sky.ncm.endpoint.dto.NcmCaptchaRequest;
import cn.sky.ncm.endpoint.dto.NcmCellphoneLoginRequest;
import cn.sky.ncm.endpoint.dto.NcmLoginResult;
import cn.sky.ncm.endpoint.dto.NcmQrConfirmRequest;
import cn.sky.ncm.endpoint.dto.NcmQrKey;
import cn.sky.ncm.security.SecretBox;
import java.util.HexFormat;
import java.util.UUID;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.WebSession;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/**
 * 个人中心：Halo 注册用户绑定自己的网易云账号。
 * <pre>
 * GET    /apis/uc.api.ncm.5ee.net/v1alpha1/binding                 绑定状态（不含 Cookie）
 * POST   /apis/uc.api.ncm.5ee.net/v1alpha1/binding/qr-key          获取二维码
 * GET    /apis/uc.api.ncm.5ee.net/v1alpha1/binding/qr-check?key=   轮询扫码状态
 * POST   /apis/uc.api.ncm.5ee.net/v1alpha1/binding/-/qr-confirm  确认并保存绑定
 * POST   /apis/uc.api.ncm.5ee.net/v1alpha1/binding/captcha         发短信验证码
 * POST   /apis/uc.api.ncm.5ee.net/v1alpha1/binding/cellphone       手机号登录并绑定
 * DELETE /apis/uc.api.ncm.5ee.net/v1alpha1/binding                 解绑
 * </pre>
 */
@Component
public class NcmUcEndpoint implements CustomEndpoint {

    static final String TAG = "uc.api.ncm.5ee.net/v1alpha1/Binding";
    private static final String FORM_ATTRIBUTE = NcmUcEndpoint.class.getName() + ".phoneForm";

    private final AccountService accounts;
    private final QrLoginService qrLogin;
    private final PhoneLoginService phoneLogin;

    public NcmUcEndpoint(AccountService accounts, QrLoginService qrLogin, PhoneLoginService phoneLogin) {
        this.accounts = accounts;
        this.qrLogin = qrLogin;
        this.phoneLogin = phoneLogin;
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            .GET("binding", this::status, b -> returns(
                op(b, "GetMyNcmBinding", TAG, "获取当前 Halo 用户的个人网易云绑定"),
                NcmAccountView.class))
            .POST("binding/qr-key", r -> privateOk(writeUsername(r)
                    .flatMap(u -> qrLogin.createQr(AccountService.userAccountName(u), u)), NcmQrKey.class), b -> returns(
                writeHeader(op(b, "CreateMyNcmBindingQrKey", TAG, "获取扫码登录二维码")), NcmQrKey.class))
            .GET("binding/qr-check", this::check, b -> returns(qrKeyParam(
                op(b, "CheckMyNcmBindingQr", TAG, "查询扫码状态，803 表示等待确认绑定")), NcmLoginResult.class))
            .POST("binding/-/qr-confirm", this::confirm, b -> returns(writeHeader(jsonBody(
                op(b, "ConfirmMyNcmBindingQr", TAG, "确认并保存当前用户的扫码绑定"), NcmQrConfirmRequest.class)),
                NcmLoginResult.class))
            .POST("binding/captcha", this::captcha, b -> returns(jsonBody(
                writeHeader(op(b, "SendMyNcmBindingCaptcha", TAG, "发送短信验证码")), NcmCaptchaRequest.class),
                NcmLoginResult.class))
            .POST("binding/cellphone", this::cellphone, b -> returns(writeHeader(jsonBody(
                op(b, "BindMyNcmAccountByCellphone", TAG, "用手机号（验证码或密码）登录网易云，并绑定为当前用户的账号"),
                NcmCellphoneLoginRequest.class)), NcmLoginResult.class))
            .DELETE("binding", r -> noContent(writeUsername(r).flatMap(u -> accounts.revoke(AccountService.userAccountName(u), u))),
                b -> returnsNothing(writeHeader(op(b, "DeleteMyNcmBinding", TAG, "解绑当前用户保存的网易云账号"))))
            .build()
            .filter(NcmRequestSecurity::privateEndpoint);
    }

    Mono<ServerResponse> status(ServerRequest r) {
        return privateOk(username().flatMap(accounts::requireOwner).zipWith(r.session()).flatMap(pair -> {
            var owner = pair.getT1();
            String context = openForm(owner, pair.getT2());
            return accounts.binding(owner.username()).map(AccountService::bindingView)
                .defaultIfEmpty(AccountService.view(null)).map(view -> view.put("bindingContext", context));
        }), NcmAccountView.class);
    }

    // 会话属性只保存归属摘要与随机值，浏览器只拿到随机值。
    private static String scopePrefix(AccountService.Owner owner, WebSession session) {
        String identity = session.getId() + "\n" + owner.createdAt() + "\n" + owner.username();
        return HexFormat.of().formatHex(SecretBox.sha256(identity)) + ":";
    }

    private static String openForm(AccountService.Owner owner, WebSession session) {
        String scope = scopePrefix(owner, session);
        String entry = (String) session.getAttributes().compute(FORM_ATTRIBUTE, (key, previous) ->
            previous instanceof String saved && saved.startsWith(scope) ? saved : scope + UUID.randomUUID());
        return entry.substring(scope.length());
    }

    private Mono<AccountService.Owner> formOwner(String username, ServerRequest request, String context) {
        return accounts.requireOwner(username).zipWith(request.session(), (owner, session) -> {
            String scope = scopePrefix(owner, session);
            Object entry = session.getAttributes().computeIfPresent(FORM_ATTRIBUTE, (key, previous) ->
                previous instanceof String saved && saved.startsWith(scope) ? saved : null);
            if (context == null || context.length() != 36 || !(scope + context).equals(entry)) {
                throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "登录状态已变化，请重新打开绑定");
            }
            return owner;
        });
    }

    Mono<ServerResponse> check(ServerRequest r) {
        String key = qrKey(r);
        return privateOk(username().flatMap(u -> qrLogin.check(key, AccountService.userAccountName(u), u)),
            NcmLoginResult.class);
    }

    Mono<ServerResponse> confirm(ServerRequest r) {
        return privateOk(writeUsername(r).flatMap(u -> qrConfirmKey(r)
            .flatMap(key -> qrLogin.confirm(key, AccountService.userAccountName(u), u))), NcmLoginResult.class);
    }

    private Mono<ServerResponse> captcha(ServerRequest r) {
        return privateOk(writeUsername(r).flatMap(u -> captchaBody(r).flatMap(form ->
            formOwner(u, r, form.bindingContext()).flatMap(owner -> phoneLogin.sendCaptcha(form.params(), owner, r)))),
            NcmLoginResult.class);
    }

    Mono<ServerResponse> cellphone(ServerRequest r) {
        return privateOk(writeUsername(r).flatMap(u -> cellphoneBody(r)
            .flatMap(form -> formOwner(u, r, form.bindingContext())
                .flatMap(owner -> phoneLogin.login(form.params(), owner, r)))), NcmLoginResult.class);
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("uc.api.ncm.5ee.net/v1alpha1");
    }
}
