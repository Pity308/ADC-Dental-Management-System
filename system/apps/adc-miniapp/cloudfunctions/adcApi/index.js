/**
 * 云函数：把小程序请求转发到 ADC 后端。
 *
 * 为什么要多这一跳：微信体验版只允许请求「已备案的 HTTPS 域名」，
 * 本系统后端是明文 IP（http://47.111.70.208:8080），客户端直连会被拦。
 * 云函数调用走的是微信自己的通道，完全不校验域名白名单，
 * 所以小程序端换成 wx.cloud.callFunction 之后，体验版不点「打开调试」也能联网。
 *
 * 安全收口：
 * 1. 仅放行患者端白名单前缀（/api/wx/、/api/public/、/api/availability、/api/treatment-items、/api/clinics、/api/health），
 *    不再把员工/总部管理接口暴露给小程序云函数；
 * 2. 拒绝路径穿越（.. / 反斜杠 / 协议注入 / 控制字符）并校验规范化后的 pathname 与 origin。
 */
const http = require('http')
const https = require('https')

const BASE = process.env.ADC_API_BASE || 'http://47.111.70.208:8080'
const TIMEOUT = 8000
const ALLOWED_METHODS = new Set(['GET', 'POST'])
const ALLOWED_PREFIXES = [
  '/api/wx/',
  '/api/public/',
  '/api/availability',
  '/api/treatment-items',
  '/api/clinics',
  '/api/health'
]

function isAllowedPath(rawPath) {
  if (typeof rawPath !== 'string' || !rawPath.startsWith('/api/')) return false
  if (rawPath.includes('..') || rawPath.includes('\\') || rawPath.includes('@') || /[\r\n\0]/.test(rawPath)) {
    return false
  }
  let baseUrl
  let resolved
  try {
    baseUrl = new URL(BASE)
    resolved = new URL(rawPath, baseUrl)
  } catch (e) {
    return false
  }
  if (resolved.origin !== baseUrl.origin) return false
  const pathname = resolved.pathname
  return ALLOWED_PREFIXES.some(function (prefix) {
    return pathname === prefix || pathname.startsWith(prefix)
  })
}

function forward(path, method, headers, body) {
  return new Promise(function (resolve, reject) {
    const baseUrl = new URL(BASE)
    const u = new URL(path, baseUrl)
    const client = u.protocol === 'https:' ? https : http
    const req = client.request(
      {
        hostname: u.hostname,
        port: u.port || (u.protocol === 'https:' ? 443 : 80),
        path: u.pathname + u.search,
        method: method,
        headers: headers,
        timeout: TIMEOUT
      },
      function (res) {
        let buf = ''
        res.setEncoding('utf8')
        res.on('data', function (c) { buf += c })
        res.on('end', function () { resolve({ status: res.statusCode, text: buf }) })
      }
    )
    req.on('timeout', function () { req.destroy(new Error('上游超时')) })
    req.on('error', reject)
    if (body) req.write(body)
    req.end()
  })
}

exports.main = async function (event) {
  const path = (event && event.path) || ''
  const method = ((event && event.method) || 'GET').toUpperCase()

  if (!ALLOWED_METHODS.has(method)) {
    return { status: 405, data: { message: '不允许的请求方法' } }
  }
  if (!isAllowedPath(path)) {
    return { status: 400, data: { message: '非法或未授权的路径' } }
  }

  const headers = { 'Content-Type': 'application/json' }
  if (event.token) headers.Authorization = 'Bearer ' + event.token

  let body = null
  if (method !== 'GET' && method !== 'HEAD') body = JSON.stringify(event.data || {})

  try {
    const r = await forward(path, method, headers, body)
    let data
    try { data = JSON.parse(r.text) } catch (e) { data = r.text }
    return { status: r.status, data: data }
  } catch (e) {
    return { status: 0, data: { message: '云函数转发失败：' + e.message } }
  }
}
