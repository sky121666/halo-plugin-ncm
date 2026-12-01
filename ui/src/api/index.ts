import { axiosInstance } from '@halo-dev/api-client'
import {
  ApiNcm5eeNetV1alpha1ClientConfigApi,
  ConsoleApiNcm5eeNetV1alpha1DeviceApi,
  ConsoleApiNcm5eeNetV1alpha1FeaturedPlaylistApi,
  ConsoleApiNcm5eeNetV1alpha1FrontstageSettingsApi,
  ConsoleApiNcm5eeNetV1alpha1GuestStatusApi,
  ConsoleApiNcm5eeNetV1alpha1ToolSettingsApi,
  UcApiNcm5eeNetV1alpha1BindingApi,
  type NcmAccountView,
  type NcmCaptchaRequest,
  type NcmCellphoneLoginRequest,
  type NcmLoginResult,
  type NcmQrKey,
} from './generated'

/*
 * ./generated 由 `./gradlew generateApiClient` 根据后端的 OpenAPI 描述生成，请勿手动修改。
 * 这里只创建复用 Halo axiosInstance（自带登录状态和统一错误处理）的客户端实例，并做少量适配。
 */

export const ncmApiClient = {
  clientConfig: new ApiNcm5eeNetV1alpha1ClientConfigApi(undefined, '', axiosInstance),
}

export const ncmConsoleApiClient = {
  guestStatus: new ConsoleApiNcm5eeNetV1alpha1GuestStatusApi(undefined, '', axiosInstance),
  device: new ConsoleApiNcm5eeNetV1alpha1DeviceApi(undefined, '', axiosInstance),
  featuredPlaylist: new ConsoleApiNcm5eeNetV1alpha1FeaturedPlaylistApi(
    undefined,
    '',
    axiosInstance,
  ),
  frontstageSettings: new ConsoleApiNcm5eeNetV1alpha1FrontstageSettingsApi(
    undefined,
    '',
    axiosInstance,
  ),
  toolSettings: new ConsoleApiNcm5eeNetV1alpha1ToolSettingsApi(undefined, '', axiosInstance),
}

export const ncmUcApiClient = {
  binding: new UcApiNcm5eeNetV1alpha1BindingApi(undefined, '', axiosInstance),
}

/** 个人中心的网易云账号绑定接口。 */
export interface BindingApi {
  status: () => Promise<NcmAccountView>
  qrKey: () => Promise<NcmQrKey>
  qrCheck: (key: string) => Promise<NcmLoginResult>
  qrConfirm: (key: string) => Promise<NcmLoginResult>
  captcha: (body: NcmCaptchaRequest) => Promise<NcmLoginResult>
  cellphone: (body: NcmCellphoneLoginRequest) => Promise<NcmLoginResult>
  unbind: () => Promise<unknown>
}

export const NCM_REQUEST_HEADER = 'X-NCM-Request'
export const ncmWrite = { xNCMRequest: '1' }

const mine = ncmUcApiClient.binding
export const myBindingApi: BindingApi = {
  status: () => mine.getMyNcmBinding().then((r) => r.data),
  qrKey: () => mine.createMyNcmBindingQrKey(ncmWrite).then((r) => r.data),
  qrCheck: (key) => mine.checkMyNcmBindingQr({ key }).then((r) => r.data),
  qrConfirm: (key) =>
    mine.confirmMyNcmBindingQr({ ...ncmWrite, ncmQrConfirmRequest: { key } }).then((r) => r.data),
  captcha: (body) =>
    mine
      .sendMyNcmBindingCaptcha({ ...ncmWrite, ncmCaptchaRequest: body })
      .then((r) => r.data),
  cellphone: (body) =>
    mine
      .bindMyNcmAccountByCellphone({ ...ncmWrite, ncmCellphoneLoginRequest: body })
      .then((r) => r.data),
  unbind: () => mine.deleteMyNcmBinding(ncmWrite),
}
