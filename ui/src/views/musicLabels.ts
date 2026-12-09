/**
 * 面向管理台、个人中心与编辑器的中文文案映射，避免把后端枚举或内部字段直接暴露在界面上。
 */

const ACCESS_MODEL_MAP: Record<string, string> = {
  PUBLIC_GUEST_AND_ACCOUNT: '公开试听 · 支持绑定',
  PUBLIC_GUEST_ONLY: '仅公开试听',
  ACCOUNT_ONLY_WITH_SHOWCASE: '个人绑定 · 支持展柜',
  ACCOUNT_ONLY: '仅个人绑定',
}

const AUDIENCE_MODE_MAP: Record<string, string> = {
  ALL: '所有人（含游客）',
  AUTHENTICATED: '仅已登录用户',
  ROLE_ALLOWLIST: '指定角色',
  ADMIN_ONLY: '仅管理员',
  DISABLED: '关闭',
}

const CAPABILITY_MAP: Record<string, string> = {
  AUTH: '账号登录',
  CATALOG: '曲目与歌单',
  EXPLORE: '发现推荐',
  LIBRARY_READ: '读取曲库',
  LIBRARY_WRITE: '编辑曲库',
  LYRICS: '歌词',
  MEDIA_PROXY: '媒体代理',
  PLAYBACK: '音频播放',
  SEARCH: '搜索',
  SHOWCASE: '只读展柜',
  PREFLIGHT: '游客预检',
}

const BINDING_STATUS_MAP: Record<string, string> = {
  ACTIVE: '正常',
  PENDING_RECOVERY: '恢复中',
  REBIND_REQUIRED: '需重绑',
  EXPIRED: '已过期',
  REVOKED: '已撤销',
  DISABLED: '已停用',
  PENDING: '待确认',
}

const JOB_STATE_MAP: Record<string, string> = {
  PENDING: '排队中',
  RUNNING: '预检中',
  COMPLETED: '已完成',
  CANCELED: '已取消',
  FAILED: '失败',
}

const ISSUE_STATUS_MAP: Record<string, string> = {
  TRIAL: '仅试听',
  UNAVAILABLE: '不可播',
  PENDING: '待查',
  FULL: '完整',
}

const POLL_STATE_MAP: Record<string, string> = {
  WAITING: '等待扫码',
  SCANNED: '已扫码，请在手机确认',
  CONFIRMED: '已确认',
  AUTHORIZED: '已授权',
  EXPIRED: '二维码已过期',
  REJECTED: '已拒绝登录',
  TRANSIENT_ERROR: '网络波动，重试中',
  CHANNEL_UNAVAILABLE: '当前通道暂不可用',
  FAILED: '登录失败',
  CANCELED: '已取消',
}

const FIELD_LABEL_MAP: Record<string, string> = {
  phone: '手机号',
  cellphone: '手机号',
  countrycode: '国家区号',
  password: '密码',
  captcha: '短信验证码',
  code: '验证码',
  username: '用户名',
  apikey: 'API Key',
  token: '访问令牌',
  cookie: 'Cookie',
  email: '邮箱',
}

const KIND_LABEL_MAP: Record<string, string> = {
  TRACK: '单曲',
  PLAYLIST: '歌单',
  ALBUM: '专辑',
  ARTIST: '歌手',
  SONG: '单曲',
}

export function formatAccessModel(model?: string): string {
  if (!model) return ''
  return ACCESS_MODEL_MAP[model] ?? model
}

export function formatAudienceMode(mode?: string): string {
  if (!mode) return ''
  return AUDIENCE_MODE_MAP[mode] ?? mode
}

export function formatCapability(cap: string): string {
  return CAPABILITY_MAP[cap] ?? cap
}

export function formatBindingStatus(status?: string): string {
  if (!status) return '未知'
  return BINDING_STATUS_MAP[status] ?? status
}

export function formatJobState(state?: string): string {
  if (!state) return ''
  return JOB_STATE_MAP[state] ?? state
}

export function formatIssueStatus(status?: string): string {
  if (!status) return ''
  return ISSUE_STATUS_MAP[status.toUpperCase()] ?? status
}

export function formatPollState(state?: string): string {
  if (!state) return '等待扫码'
  return POLL_STATE_MAP[state] ?? state
}

export function formatFieldLabel(field: string): string {
  return FIELD_LABEL_MAP[field.toLowerCase()] ?? field
}

export function formatResourceKind(kind?: string): string {
  if (!kind) return '单曲'
  return KIND_LABEL_MAP[kind.toUpperCase()] ?? kind
}

export function isSensitiveField(field: string): boolean {
  const k = field.toLowerCase()
  return (
    k.includes('password') ||
    k.includes('secret') ||
    k.includes('token') ||
    k.includes('cookie') ||
    k.includes('apikey')
  )
}

export function formatDateTime(value?: string | null): string {
  if (!value) return '—'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value
  return d.toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  })
}
