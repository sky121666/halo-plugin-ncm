import type { FormKitNode } from '@formkit/core'

const proxyAddress =
  /^(?:http|socks|socks4|socks5|socks5h):\/\/(\[[\da-f:.]+\]|[a-z\d.-]+)(?::(\d+))?\/?$/i
const hostLabel = /^[a-z\d](?:[a-z\d-]{0,61}[a-z\d])?$/i

/** 只检查地址格式。部署允许名单与 DNS 结果由服务端校验。 */
export function validProxyAddress({ value }: Pick<FormKitNode, 'value'>): boolean {
  if (value == null || value === '') return true
  if (typeof value !== 'string' || value.length > 2048) return false
  const address = value.trim()
  if (!address) return true
  const match = proxyAddress.exec(address)
  if (!match) return false
  const [, host, port] = match
  if (!host || (port !== undefined && (+port < 1 || +port > 65535))) return false

  try {
    // 先按原文限制结构，再由 URL 解析 IPv6；避免 URL 自动修正路径、反斜线或简写 IPv4。
    const parsedHost = new URL('http://' + host).hostname
    if (host.startsWith('[')) return true
    if (parsedHost !== host.toLowerCase()) return false
    const name = host.replace(/\.$/, '')
    const labels = name.split('.')
    // Java URI 接受 IPv4 或顶级标签以字母开头的域名。
    if (
      labels.length > 1 &&
      !/^[a-z]/i.test(labels[labels.length - 1]!) &&
      !/^\d+(?:\.\d+){3}$/.test(name)
    ) {
      return false
    }
    return name.length <= 253 && labels.every((label) => hostLabel.test(label))
  } catch {
    return false
  }
}
