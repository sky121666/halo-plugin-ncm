/**
 * 面向管理台、个人中心与编辑器的精简中文文案映射（低文字噪点）。
 */

const ACCESS_MODEL_MAP: Record<string, string> = {
  PUBLIC_GUEST_AND_ACCOUNT: '公开 · 绑定',
  PUBLIC_GUEST_ONLY: '仅公开',
  ACCOUNT_ONLY_WITH_SHOWCASE: '绑定 · 展柜',
  ACCOUNT_ONLY: '仅绑定',
}

const AUDIENCE_MODE_MAP: Record<string, string> = {
  ALL: '所有访客',
  AUTHENTICATED: '已登录',
  ROLE_ALLOWLIST: '指定角色',
  ADMIN_ONLY: '仅管理员',
  DISABLED: '关闭',
}

const WRITE_MODE_MAP: Record<string, string> = {
  INHERIT_BIND: '跟随绑定',
  ADMIN_ONLY: '仅管理员',
  DISABLED: '只读',
}

const CAPABILITY_MAP: Record<string, string> = {
  AUTH: '登录',
  CATALOG: '曲目',
  EXPLORE: '推荐',
  LIBRARY_READ: '读曲库',
  LIBRARY_WRITE: '写曲库',
  LYRICS: '歌词',
  MEDIA_PROXY: '代理',
  PLAYBACK: '播放',
  SEARCH: '搜索',
  SHOWCASE: '展柜',
  PREFLIGHT: '预检',
}

const BINDING_STATUS_MAP: Record<string, string> = {
  ACTIVE: '有效',
  PENDING_RECOVERY: '恢复中',
  REBIND_REQUIRED: '已失效',
  EXPIRED: '已过期',
  REVOKED: '已撤销',
  DISABLED: '已停用',
  PENDING: '待确认',
}

const JOB_STATE_MAP: Record<string, string> = {
  PENDING: '排队中',
  RUNNING: '预检中',
  COMPLETED: '已完成',
  CANCELED: '已暂停',
  FAILED: '失败',
}

const ISSUE_STATUS_MAP: Record<string, string> = {
  TRIAL: '试听',
  UNAVAILABLE: '不可播',
  PENDING: '待查',
  FULL: '完整',
}

const POLL_STATE_MAP: Record<string, string> = {
  WAITING: '等待扫码',
  SCANNED: '请在手机确认',
  CONFIRMED: '已确认',
  EXPIRED: '二维码已过期',
  REJECTED: '已拒绝',
  TRANSIENT_ERROR: '重试中',
  CHANNEL_UNAVAILABLE: '通道暂不可用',
}

const FIELD_LABEL_MAP: Record<string, string> = {
  phone: '手机号',
  cellphone: '手机号',
  countrycode: '区号',
  password: '密码',
  captcha: '验证码',
  code: '验证码',
  username: '用户名',
  apikey: 'API Key',
  token: '令牌',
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
  return model ? (ACCESS_MODEL_MAP[model] ?? model) : ''
}

export function formatAudienceMode(mode?: string): string {
  return mode ? (AUDIENCE_MODE_MAP[mode] ?? mode) : ''
}

export function formatWriteMode(mode?: string): string {
  return mode ? (WRITE_MODE_MAP[mode] ?? mode) : ''
}

export function formatCapability(cap: string): string {
  return CAPABILITY_MAP[cap] ?? cap
}

export function formatBindingStatus(status?: string): string {
  return status ? (BINDING_STATUS_MAP[status] ?? status) : '未知'
}

export function formatJobState(state?: string): string {
  return state ? (JOB_STATE_MAP[state] ?? state) : ''
}

export function formatIssueStatus(status?: string): string {
  return status ? (ISSUE_STATUS_MAP[status.toUpperCase()] ?? status) : ''
}

export function formatPollState(state?: string): string {
  return state ? (POLL_STATE_MAP[state] ?? state) : '等待扫码'
}

export function formatFieldLabel(field: string): string {
  return FIELD_LABEL_MAP[field.toLowerCase()] ?? field
}

export function formatAuthFlowLabel(flowId?: string | null): string {
  if (!flowId) return ''
  switch (flowId.trim().toLowerCase()) {
    case 'cookie':
      return 'Cookie'
    case 'qr':
      return '扫码'
    case 'qqmusic':
      return 'QQ 音乐扫码'
    case 'qq':
      return '手机 QQ 扫码'
    case 'wechat':
      return '微信扫码'
    case 'ptlogin':
      return 'QQ 网页扫码'
    case 'sms':
      return '验证码'
    case 'password':
      return '密码'
    case 'apikey':
      return 'API Key'
    default:
      return flowId.trim()
  }
}

export function formatResourceKind(kind?: string): string {
  return kind ? (KIND_LABEL_MAP[kind.toUpperCase()] ?? kind) : '单曲'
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

export function formatHostHint(url?: string | null): string {
  if (!url) return ''
  try {
    const u = new URL(url)
    return u.port ? `${u.hostname}:${u.port}` : u.hostname
  } catch {
    return url
  }
}

export function extractPrivateLanHostCidr(url?: string | null): string | null {
  const raw = url?.trim()
  if (!raw) return null
  let host = ''
  try {
    const u = new URL(raw)
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return null
    host = u.hostname
  } catch {
    return null
  }
  if (!host || host.includes('%')) return null
  const bare = host.startsWith('[') && host.endsWith(']') ? host.slice(1, -1) : host
  const ipv4 = bare.match(/^(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})$/)
  if (ipv4) {
    const o1 = Number(ipv4[1])
    const o2 = Number(ipv4[2])
    const o3 = Number(ipv4[3])
    const o4 = Number(ipv4[4])
    if (o1 > 255 || o2 > 255 || o3 > 255 || o4 > 255) return null
    const isRfc1918 = o1 === 10 || (o1 === 172 && o2 >= 16 && o2 <= 31) || (o1 === 192 && o2 === 168)
    return isRfc1918 ? `${bare}/32` : null
  }
  const lower = bare.toLowerCase()
  if (lower.includes(':') && /^[0-9a-f:]+$/.test(lower) && !lower.startsWith('fd00:ec2:') && !lower.startsWith('fd00:0ec2:') && lower !== 'fd00:ec2::') {
    if (/^f[cd][0-9a-f]{2}(:|$)/.test(lower)) {
      return `${lower}/128`
    }
  }
  return null
}

export function isLanAccessIncomplete(server: {
  baseUrl?: string | null
  allowLan?: boolean
  allowedLanCidrs?: string[]
  retired?: boolean
}): boolean {
  if (server.retired) return false
  if (!extractPrivateLanHostCidr(server.baseUrl)) return false
  return !server.allowLan || !server.allowedLanCidrs || server.allowedLanCidrs.length === 0
}
