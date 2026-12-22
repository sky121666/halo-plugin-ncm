// AGPL-3.0 · Kept with the lazy login pane, outside the upstream locale bundles.
import type { AppLanguagePreference } from '../i18n/config';
import { HaloApiError } from './haloApi';

const zh = {
    hint: '仅在可信站点粘贴本人的单行 Cookie，切勿分享。',
    consent: '同意站点加密保存登录信息',
    submit: '验证并导入',
    busy: '验证中…',
    invalid: 'Cookie 格式有误，请检查必填字段和是否重复。',
    expired: 'Cookie 无效或已失效，请重新导入。',
    limited: '请求过于频繁，请稍后再试。',
    qrLimited: '扫码请求过于频繁，请稍后重试或切换到 Cookie。',
    reimportNotice: '当前登录状态已失效，请重新导入新的 Cookie 或换其他方式登录。',
    unavailable: '暂时无法验证 Cookie，请稍后重试。',
};

const messages: Record<Exclude<AppLanguagePreference, 'system'>, typeof zh> = {
    'zh-CN': zh,
    'zh-TW': {
        hint: '僅在可信任的網站貼上自己的單行 Cookie，請勿分享。',
        consent: '同意網站加密儲存登入資訊',
        submit: '驗證並匯入',
        busy: '驗證中…',
        invalid: 'Cookie 格式有誤，請檢查必填欄位及是否重複。',
        expired: 'Cookie 無效或已過期，請重新匯入。',
        limited: '請求過於頻繁，請稍後再試。',
        qrLimited: '掃碼請求過於頻繁，請稍後再試或切換到 Cookie。',
        reimportNotice: '目前登入狀態已失效，請重新匯入新的 Cookie 或改用其他方式登入。',
        unavailable: '暫時無法驗證 Cookie，請稍後再試。',
    },
    en: {
        hint: 'Paste your own single-line cookie only on a trusted site. Never share it.',
        consent: 'Allow this site to store my sign-in details encrypted',
        submit: 'Verify and import',
        busy: 'Verifying…',
        invalid: 'Check the cookie for missing or duplicate fields.',
        expired: 'Invalid or expired cookie. Import a fresh one.',
        limited: 'Too many requests. Try again later.',
        qrLimited: 'Too many QR requests. Try again later or switch to Cookie.',
        reimportNotice: 'Your sign-in session has expired. Import a new cookie or sign in another way.',
        unavailable: 'Unable to verify the cookie. Try again later.',
    },
    in: {
        hint: 'Tempel cookie pribadi satu baris hanya di situs tepercaya. Jangan bagikan.',
        consent: 'Izinkan situs menyimpan info masuk saya secara terenkripsi',
        submit: 'Verifikasi dan impor',
        busy: 'Memverifikasi…',
        invalid: 'Periksa apakah ada kolom cookie yang hilang atau ganda.',
        expired: 'Cookie tidak valid atau kedaluwarsa. Impor kembali.',
        limited: 'Terlalu banyak permintaan. Coba lagi nanti.',
        qrLimited: 'Terlalu banyak permintaan QR. Coba lagi nanti atau pilih Cookie.',
        reimportNotice: 'Sesi masuk Anda kedaluwarsa. Impor cookie baru atau masuk dengan cara lain.',
        unavailable: 'Cookie belum dapat diverifikasi. Coba lagi nanti.',
    },
    vi: {
        hint: 'Chỉ dán cookie một dòng của bạn trên trang đáng tin cậy. Đừng chia sẻ cookie.',
        consent: 'Cho phép trang lưu thông tin đăng nhập đã mã hóa',
        submit: 'Xác minh và nhập',
        busy: 'Đang xác minh…',
        invalid: 'Kiểm tra xem cookie có thiếu hoặc trùng trường nào không.',
        expired: 'Cookie không hợp lệ hoặc đã hết hạn. Vui lòng nhập lại.',
        limited: 'Quá nhiều yêu cầu. Vui lòng thử lại sau.',
        qrLimited: 'Quá nhiều yêu cầu QR. Hãy thử lại sau hoặc chuyển sang Cookie.',
        reimportNotice: 'Phiên đăng nhập đã hết hạn. Vui lòng nhập cookie mới hoặc đăng nhập cách khác.',
        unavailable: 'Chưa thể xác minh cookie. Vui lòng thử lại sau.',
    },
};

export function cookieLoginCopy(language?: string): typeof zh {
    return messages[language as keyof typeof messages] ?? zh;
}

// Never echo raw upstream text, even if a proxy includes the request in its error.
export function cookieLoginError(error: unknown, copy: typeof zh): string {
    if (error instanceof HaloApiError) {
        if (error.status === 429) return copy.limited;
        if (error.status === 403 && error.code === 'rebind_required') return copy.expired;
        if (error.status === 400 && error.code === 'invalid_argument') return copy.invalid;
    }
    return copy.unavailable;
}
