<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import {
  formatBytes,
  musicApi,
  splitCommaList,
  type AccountBindingAudit,
  type AudienceMode,
  type DenylistEntry,
  type LibraryWriteMode,
  type NasServer,
  type ProviderDescriptor,
  type ProviderPolicy,
  type ProviderQuota,
  type ReservationAudit,
  type ShowcaseItem,
} from '@/api/musicClient'

const AUDIENCE_OPTIONS: Array<{ value: AudienceMode; label: string }> = [
  { value: 'ALL', label: '所有人（含游客）' },
  { value: 'AUTHENTICATED', label: '仅已登录用户' },
  { value: 'ROLE_ALLOWLIST', label: '指定角色' },
  { value: 'ADMIN_ONLY', label: '仅管理员' },
  { value: 'DISABLED', label: '关闭' },
]

const WRITE_OPTIONS: Array<{ value: LibraryWriteMode; label: string }> = [
  { value: 'INHERIT_BIND', label: '跟随绑定资格' },
  { value: 'ADMIN_ONLY', label: '仅管理员可写' },
  { value: 'DISABLED', label: '全局只读禁写' },
]

const providers = ref<ProviderDescriptor[]>([])
const selectedId = ref('')
const policy = ref<ProviderPolicy | null>(null)
const quota = ref<ProviderQuota | null>(null)
const bindings = ref<AccountBindingAudit[]>([])
const reservations = ref<ReservationAudit[]>([])
const denylist = ref<DenylistEntry[]>([])
const servers = ref<NasServer[]>([])
const showcases = ref<ShowcaseItem[]>([])

const policyForm = reactive({
  enabled: true,
  publicReadMode: 'ALL' as AudienceMode,
  publicReadRolesText: '',
  bindMode: 'ADMIN_ONLY' as AudienceMode,
  bindRolesText: '',
  libraryWriteMode: 'INHERIT_BIND' as LibraryWriteMode,
})
const quotaInput = ref(1)

const serverForm = reactive({
  displayName: '',
  baseUrl: '',
  fnId: '',
  allowLan: false,
  allowedLanCidrsText: '',
  spkiPinsText: '',
})

const showcaseForm = reactive({
  serverId: '',
  flowId: 'password',
  username: '',
  password: '',
  apiKey: '',
  ack: false,
})

const busy = ref(false)
const notice = ref('')
const error = ref('')

const current = computed(() => providers.value.find(p => p.id === selectedId.value) ?? null)
const isNas = computed(() => current.value?.serverModel === 'ADMIN_MANAGED_SERVER')
const supportsShowcase = computed(() => current.value?.accessModel === 'ACCOUNT_ONLY_WITH_SHOWCASE')

async function loadAllProviders() {
  try {
    const items = await musicApi.listProviders()
    providers.value = items.sort((a, b) => a.order - b.order)
    if (!selectedId.value && providers.value.length > 0) {
      selectedId.value = providers.value[0]!.id
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : '加载音源失败'
  }
}

async function loadSelected() {
  if (!selectedId.value) return
  const p = selectedId.value
  error.value = ''
  try {
    const [pol, q, acc, deny] = await Promise.all([
      musicApi.getPolicy(p),
      musicApi.getQuota(p),
      musicApi.listAccounts(p),
      musicApi.listDenylist(p),
    ])
    policy.value = pol
    policyForm.enabled = pol.enabled
    policyForm.publicReadMode = pol.publicReadMode
    policyForm.publicReadRolesText = (pol.publicReadRoles ?? []).join(', ')
    policyForm.bindMode = pol.bindMode
    policyForm.bindRolesText = (pol.bindRoles ?? []).join(', ')
    policyForm.libraryWriteMode = pol.libraryWriteMode

    quota.value = q
    quotaInput.value = q.effectiveMaxBindings
    bindings.value = acc.bindings ?? []
    reservations.value = acc.reservations ?? []
    denylist.value = deny

    if (isNas.value) {
      servers.value = await musicApi.listServers(p)
      if (!showcaseForm.serverId && servers.value.some(s => !s.retired)) {
        showcaseForm.serverId = servers.value.find(s => !s.retired)!.serverId
      }
    } else {
      servers.value = []
    }
    showcases.value = supportsShowcase.value ? await musicApi.listShowcase(p) : []
  } catch (e) {
    error.value = e instanceof Error ? e.message : '读取音源详情失败'
  }
}

watch(selectedId, () => {
  notice.value = ''
  void loadSelected()
})

async function savePolicy() {
  if (!selectedId.value || !policy.value) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    await musicApi.updatePolicy(selectedId.value, {
      enabled: policyForm.enabled,
      publicReadMode: policyForm.publicReadMode,
      publicReadRoles: splitCommaList(policyForm.publicReadRolesText),
      bindMode: policyForm.bindMode,
      bindRoles: splitCommaList(policyForm.bindRolesText),
      libraryWriteMode: policyForm.libraryWriteMode,
      expectedPoolVersion: policy.value.poolVersion,
    })
    notice.value = '受众与开关策略已保存'
    await loadAllProviders()
    await loadSelected()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '保存策略失败'
  } finally {
    busy.value = false
  }
}

async function saveQuota() {
  if (!selectedId.value || !quota.value) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    await musicApi.updateQuota(selectedId.value, Number(quotaInput.value), quota.value.poolVersion)
    notice.value = '名额上限已更新'
    await loadSelected()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '更新名额失败'
  } finally {
    busy.value = false
  }
}

async function revokeBinding(bindingId: string, deny: boolean) {
  if (!selectedId.value) return
  const msg = deny ? '强制解绑并加入该音源黑名单？' : '强制解绑该账号（媒体票据将立即失效）？'
  if (!window.confirm(msg)) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    await musicApi.forceRevokeBinding(selectedId.value, bindingId, deny)
    notice.value = deny ? '已强退并加入黑名单' : '已强制解绑'
    await loadSelected()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '强退失败'
  } finally {
    busy.value = false
  }
}

async function cancelRes(ownerKey: string, opId: string) {
  if (!selectedId.value) return
  busy.value = true; error.value = ''
  try {
    await musicApi.adminCancelReservation(selectedId.value, ownerKey, opId, false)
    notice.value = '已取消占位'
    await loadSelected()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '取消占位失败'
  } finally {
    busy.value = false
  }
}

async function unblockOwner(ownerKey: string) {
  if (!selectedId.value) return
  busy.value = true; error.value = ''
  try {
    await musicApi.removeDenylist(selectedId.value, ownerKey)
    notice.value = `已解除 ${ownerKey} 的黑名单`
    await loadSelected()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '解除失败'
  } finally {
    busy.value = false
  }
}

async function createNasServer() {
  if (!selectedId.value) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    await musicApi.createServer(selectedId.value, {
      displayName: serverForm.displayName.trim() || serverForm.baseUrl.trim() || serverForm.fnId.trim(),
      baseUrl: serverForm.baseUrl.trim(),
      fnId: serverForm.fnId.trim(),
      allowLan: serverForm.allowLan,
      allowedLanCidrs: splitCommaList(serverForm.allowedLanCidrsText),
      spkiSha256Pins: splitCommaList(serverForm.spkiPinsText),
    })
    serverForm.displayName = ''
    serverForm.baseUrl = ''
    serverForm.fnId = ''
    serverForm.allowLan = false
    serverForm.allowedLanCidrsText = ''
    serverForm.spkiPinsText = ''
    notice.value = 'NAS 服务器已注册（baseUrl 创建后不可变，切换地址请退役后新建）'
    await loadSelected()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '注册服务器失败'
  } finally {
    busy.value = false
  }
}

async function retireNasServer(serverId: string) {
  if (!selectedId.value) return
  if (!window.confirm('退役该服务器将立即阻断所有关联请求并撤销绑定/Showcase，不可恢复！继续？')) return
  busy.value = true; error.value = ''
  try {
    await musicApi.retireServer(selectedId.value, serverId)
    notice.value = '服务器已退役并触发批量撤销'
    await loadSelected()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '退役失败'
  } finally {
    busy.value = false
  }
}

async function saveShowcase() {
  if (!selectedId.value) return
  if (!showcaseForm.ack) {
    error.value = '启用独立 Showcase 展柜前必须勾选版权与带宽风险确认'
    return
  }
  busy.value = true; error.value = ''; notice.value = ''
  try {
    const credentials: Record<string, string> = {}
    if (showcaseForm.flowId === 'apikey') {
      credentials.apiKey = showcaseForm.apiKey.trim()
    } else {
      credentials.username = showcaseForm.username.trim()
      credentials.password = showcaseForm.password
    }
    await musicApi.saveShowcase(selectedId.value, {
      serverId: showcaseForm.serverId,
      flowId: showcaseForm.flowId,
      credentials,
      acknowledgeCopyrightAndBandwidth: true,
    })
    showcaseForm.password = ''
    showcaseForm.apiKey = ''
    notice.value = '独立只读 Showcase 账号已启用（与个人绑定账号互斥）'
    await loadSelected()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '保存 Showcase 失败'
  } finally {
    busy.value = false
  }
}

async function removeShowcase(serverId: string) {
  if (!selectedId.value) return
  if (!window.confirm('停用后已签发的 Showcase 媒体票据将在下一次 Range 请求立即返回 403。继续？')) return
  busy.value = true; error.value = ''
  try {
    await musicApi.disableShowcase(selectedId.value, serverId)
    notice.value = 'Showcase 已立即停用'
    await loadSelected()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '停用失败'
  } finally {
    busy.value = false
  }
}

onMounted(() => {
  void loadAllProviders()
})
</script>

<template>
  <div style="display: flex; flex-direction: column; gap: 16px">
    <div v-if="error" class="hm-alert hm-alert-err">{{ error }}</div>
    <div v-if="notice" class="hm-alert hm-alert-ok">{{ notice }}</div>

    <div class="hm-provider-strip">
      <button
        v-for="p in providers"
        :key="p.id"
        type="button"
        class="hm-pill"
        :class="{ 'is-active': p.id === selectedId }"
        @click="selectedId = p.id"
      >
        <span class="hm-badge" :style="{ background: p.badge.color }">{{ p.badge.glyph }}</span>
        <span>{{ p.displayName }}</span>
        <span class="hm-tag" :class="p.enabled ? 'hm-tag-ok' : ''">{{ p.enabled ? '已启用' : '已停用' }}</span>
      </button>
    </div>

    <template v-if="current && policy && quota">
      <!-- 1. 开关与受众策略 -->
      <section class="hm-card">
        <div class="hm-row" style="justify-content: space-between">
          <h3 class="hm-card-title">{{ current.displayName }} · 开关与受众策略</h3>
          <span class="hm-muted">
            模型: {{ current.accessModel }} · 能力: {{ current.capabilities.join(', ') }}
          </span>
        </div>

        <label class="hm-row" style="font-size: 13px">
          <input v-model="policyForm.enabled" type="checkbox" />
          <span>启用此音源（关闭后前台与 UC 绑定均不可访问）</span>
        </label>

        <div class="hm-grid">
          <label class="hm-field">
            <span>公开读取受众</span>
            <select v-model="policyForm.publicReadMode">
              <option v-for="o in AUDIENCE_OPTIONS" :key="o.value" :value="o.value">{{ o.label }}</option>
            </select>
          </label>
          <label v-if="policyForm.publicReadMode === 'ROLE_ALLOWLIST'" class="hm-field">
            <span>允许公开读取的角色（逗号分隔）</span>
            <input v-model="policyForm.publicReadRolesText" type="text" placeholder="role-a, role-b" />
          </label>

          <label class="hm-field">
            <span>个人账号绑定受众</span>
            <select v-model="policyForm.bindMode">
              <option v-for="o in AUDIENCE_OPTIONS" :key="o.value" :value="o.value">{{ o.label }}</option>
            </select>
          </label>
          <label v-if="policyForm.bindMode === 'ROLE_ALLOWLIST'" class="hm-field">
            <span>允许绑定的角色（逗号分隔）</span>
            <input v-model="policyForm.bindRolesText" type="text" placeholder="editor, member" />
          </label>

          <label class="hm-field">
            <span>个人曲库写操作策略</span>
            <select v-model="policyForm.libraryWriteMode">
              <option v-for="o in WRITE_OPTIONS" :key="o.value" :value="o.value">{{ o.label }}</option>
            </select>
          </label>
        </div>

        <div class="hm-row">
          <button type="button" class="hm-btn hm-btn-primary" :disabled="busy" @click="savePolicy">保存策略</button>
          <span class="hm-muted">policyVersion={{ policy.policyVersion }} · poolVersion={{ policy.poolVersion }}</span>
        </div>
      </section>

      <!-- 2. 名额与 Pool 字节/槽位积压 -->
      <section class="hm-card">
        <h3 class="hm-card-title">账号池名额与安全预算</h3>
        <div class="hm-grid">
          <div>
            <div class="hm-muted">当前占用 / 名额上限</div>
            <strong>{{ quota.occupied }} / {{ quota.effectiveMaxBindings }}</strong>
            <div class="hm-muted">正式绑定 {{ quota.activeBindings }} · 占位 {{ quota.activeReservations }}</div>
          </div>
          <div>
            <div class="hm-muted">待删 Secret 队列 / 最坏槽位</div>
            <strong>{{ quota.pendingSecretDeletes }} / {{ quota.totalWorstCaseDeleteSlots }} (硬顶 {{ quota.hardDeleteQueueCap }})</strong>
          </div>
          <div>
            <div class="hm-muted">Pool 序列化体积</div>
            <strong>{{ formatBytes(quota.serializedBytes) }}</strong>
            <div class="hm-muted">authzEpoch={{ quota.authzEpoch }}</div>
          </div>
        </div>
        <div class="hm-row">
          <label class="hm-row" style="font-size: 13px">
            <span>有效名额上限：</span>
            <input v-model.number="quotaInput" type="number" min="0" max="5000" style="width: 100px; padding: 5px 8px; border: 1px solid #d1d5db; border-radius: 6px" />
          </label>
          <button type="button" class="hm-btn hm-btn-primary" :disabled="busy" @click="saveQuota">更新名额</button>
        </div>
      </section>

      <!-- 3. 托管 NAS 服务器与独立 Showcase（按描述符动态展示） -->
      <section v-if="isNas" class="hm-card">
        <h3 class="hm-card-title">托管 NAS 服务器（管理员白名单）</h3>
        <table v-if="servers.length > 0" class="hm-table">
          <thead>
            <tr>
              <th>名称</th>
              <th>serverId</th>
              <th>地址 (不可变)</th>
              <th>状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="s in servers" :key="s.serverId">
              <td>{{ s.displayName }}</td>
              <td><code>{{ s.serverId }}</code></td>
              <td>{{ s.baseUrl }}</td>
              <td>
                <span class="hm-tag" :class="s.retired ? 'hm-tag-err' : 'hm-tag-ok'">{{ s.retired ? '已退役' : '运行中' }}</span>
              </td>
              <td>
                <button v-if="!s.retired" type="button" class="hm-btn hm-btn-danger" :disabled="busy" @click="retireNasServer(s.serverId)">退役</button>
              </td>
            </tr>
          </tbody>
        </table>
        <div v-else class="hm-muted">尚未注册服务器。</div>

        <div class="hm-grid">
          <label class="hm-field">
            <span>展示名称</span>
            <input v-model="serverForm.displayName" type="text" placeholder="家用 Navidrome / 飞牛" />
          </label>
          <label class="hm-field">
            <span>HTTPS 地址 (baseUrl)</span>
            <input v-model="serverForm.baseUrl" type="url" placeholder="https://music.example.com" />
          </label>
          <label class="hm-field">
            <span>中继短 ID（可选，如 FN Connect ID）</span>
            <input v-model="serverForm.fnId" type="text" placeholder="仅支持官方后缀中继的源" />
          </label>
          <label class="hm-field">
            <span>TLS SPKI SHA-256 Pin（可选，逗号分隔，支持双 pin 轮换）</span>
            <input v-model="serverForm.spkiPinsText" type="text" placeholder="sha256/..." />
          </label>
        </div>
        <div class="hm-row">
          <label class="hm-row" style="font-size: 13px">
            <input v-model="serverForm.allowLan" type="checkbox" />
            <span>允许访问内网（必须填写 CIDR 白名单，永不禁解回环/元数据段）</span>
          </label>
          <input
            v-if="serverForm.allowLan"
            v-model="serverForm.allowedLanCidrsText"
            type="text"
            placeholder="192.168.1.0/24, 10.0.0.10/32"
            style="min-width: 240px; padding: 5px 8px; border: 1px solid #d1d5db; border-radius: 6px"
          />
          <button type="button" class="hm-btn hm-btn-primary" :disabled="busy" @click="createNasServer">注册服务器</button>
        </div>

        <template v-if="supportsShowcase">
          <hr style="border: 0; border-top: 1px solid #e5e7eb; width: 100%" />
          <h4 class="hm-card-title">独立只读 Showcase 展柜账号（默认关闭）</h4>
          <p class="hm-muted" style="margin: 0">
            与个人绑定账号严格互斥；仅用于站长显式发布的精选歌单只读试听，禁止任意搜索。所有流经同源代理并实时校验。
          </p>
          <table v-if="showcases.length > 0" class="hm-table">
            <thead>
              <tr><th>serverId</th><th>上游账号</th><th>状态</th><th>epoch</th><th>操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="sc in showcases" :key="sc.serverId">
                <td><code>{{ sc.serverId }}</code></td>
                <td>{{ sc.upstreamSubject }}</td>
                <td><span class="hm-tag" :class="sc.active ? 'hm-tag-ok' : ''">{{ sc.active ? '启用中' : '已停用' }}</span></td>
                <td>{{ sc.showcaseEpoch }}</td>
                <td>
                  <button v-if="sc.active" type="button" class="hm-btn hm-btn-danger" :disabled="busy" @click="removeShowcase(sc.serverId)">立即停用</button>
                </td>
              </tr>
            </tbody>
          </table>
          <div class="hm-grid">
            <label class="hm-field">
              <span>选择服务器</span>
              <select v-model="showcaseForm.serverId">
                <option v-for="s in servers.filter(x => !x.retired)" :key="s.serverId" :value="s.serverId">
                  {{ s.displayName }} ({{ s.serverId.slice(0, 8) }})
                </option>
              </select>
            </label>
            <label class="hm-field">
              <span>认证方式</span>
              <select v-model="showcaseForm.flowId">
                <option value="password">只读用户名/密码</option>
                <option value="apikey">API Key</option>
              </select>
            </label>
            <label v-if="showcaseForm.flowId !== 'apikey'" class="hm-field">
              <span>只读用户名</span>
              <input v-model="showcaseForm.username" type="text" />
            </label>
            <label v-if="showcaseForm.flowId !== 'apikey'" class="hm-field">
              <span>密码</span>
              <input v-model="showcaseForm.password" type="password" />
            </label>
            <label v-else class="hm-field">
              <span>API Key</span>
              <input v-model="showcaseForm.apiKey" type="password" />
            </label>
          </div>
          <label class="hm-row" style="font-size: 13px">
            <input v-model="showcaseForm.ack" type="checkbox" />
            <span>我已确认所发布曲目符合版权规范，并自行承担服务器代理出站带宽风险。</span>
          </label>
          <div>
            <button type="button" class="hm-btn hm-btn-primary" :disabled="busy || !showcaseForm.serverId" @click="saveShowcase">保存并启用 Showcase</button>
          </div>
        </template>
      </section>

      <!-- 4. 账号池审计与黑名单 -->
      <section class="hm-card">
        <h3 class="hm-card-title">已绑定账号（脱敏审计）与黑名单</h3>
        <table v-if="bindings.length > 0" class="hm-table">
          <thead>
            <tr><th>Halo 用户</th><th>上游账号 / 昵称</th><th>bindingId</th><th>状态</th><th>操作</th></tr>
          </thead>
          <tbody>
            <tr v-for="b in bindings" :key="b.bindingId">
              <td>{{ b.ownerKey }}</td>
              <td>{{ b.profile?.nickname || '-' }} ({{ b.accountId }})</td>
              <td><code>{{ b.bindingId.slice(0, 12) }}…</code></td>
              <td><span class="hm-tag">{{ b.status }}</span></td>
              <td class="hm-row">
                <button type="button" class="hm-btn" :disabled="busy" @click="revokeBinding(b.bindingId, false)">强退</button>
                <button type="button" class="hm-btn hm-btn-danger" :disabled="busy" @click="revokeBinding(b.bindingId, true)">强退并拉黑</button>
              </td>
            </tr>
          </tbody>
        </table>
        <div v-else class="hm-muted">暂无已绑定账号。</div>

        <template v-if="reservations.length > 0">
          <h4 style="margin: 8px 0 0; font-size: 13px">进行中占位 ({{ reservations.length }})</h4>
          <table class="hm-table">
            <thead><tr><th>Halo 用户</th><th>类型/通道</th><th>opId</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="r in reservations" :key="r.opId">
                <td>{{ r.ownerKey }}</td>
                <td>{{ r.kind }} / {{ r.flowId }}</td>
                <td><code>{{ r.opId.slice(0, 12) }}…</code></td>
                <td><button type="button" class="hm-btn" :disabled="busy" @click="cancelRes(r.ownerKey, r.opId)">取消</button></td>
              </tr>
            </tbody>
          </table>
        </template>

        <template v-if="denylist.length > 0">
          <h4 style="margin: 8px 0 0; font-size: 13px">黑名单 ({{ denylist.length }})</h4>
          <table class="hm-table">
            <thead><tr><th>Halo 用户</th><th>操作人</th><th>原因</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="d in denylist" :key="d.ownerKey">
                <td>{{ d.ownerKey }}</td>
                <td>{{ d.by || '-' }}</td>
                <td>{{ d.reason || '-' }}</td>
                <td><button type="button" class="hm-btn" :disabled="busy" @click="unblockOwner(d.ownerKey)">解除</button></td>
              </tr>
            </tbody>
          </table>
        </template>
      </section>
    </template>
  </div>
</template>
