const root = 'https://apiq.iwara.tv/'
const image = 'https://i.iwara.tv/image/'
const enc = encodeURIComponent
const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
let renewal
export const account = JSON.parse(globalThis.sessionStorage?.getItem('iflow.auth') || '{}')
export function logout() {
  sessionStorage.removeItem('iflow.auth')
  for (const key of Object.keys(account)) delete account[key]
}
export function trusted(raw) {
  const u = new URL(raw, root)
  if (u.protocol !== 'https:' || !u.hostname.endsWith('.iwara.tv') || u.port || u.username || u.password)
    throw Error('无效的 Iwara 地址')
  return u.href
}
export function segment(id) {
  if (!id || id === '.' || id === '..') throw Error('缺少有效的 ID')
  return enc(id)
}
export const helper = () => document.documentElement.dataset.iwaraFlowBridge === '1'
function connected(url, options, timeout, signal) {
  return new Promise((resolve, reject) => {
    const id = crypto.randomUUID()
    const abort = () => {
      window.postMessage({ type: 'iwara:cancel', id }, location.origin)
      done(null, '请求已取消')
    }
    signal?.addEventListener('abort', abort, { once: true })
    const done = (value, error) => {
      signal?.removeEventListener('abort', abort)
      window.removeEventListener('message', receive)
      clearTimeout(timer)
      if (error) reject(Error(error))
      else resolve(value)
    }
    const timer = setTimeout(() => done(null, '接口响应超时'), timeout)
    function receive(e) {
      if (
        e.origin !== location.origin ||
        e.source !== window ||
        e.data?.type !== 'iwara:response' ||
        e.data.id !== id
      )
        return
      const { status, text } = e.data
      if (!status) return done(null, '无法连接 Iwara，请检查网络或在官网完成验证')
      done({ status, ok: status >= 200 && status < 300, text: async () => text })
    }
    window.addEventListener('message', receive)
    const payload =
      options.body instanceof FormData
        ? { ...options, body: null, upload: options.body.get('file') }
        : options
    window.postMessage({ type: 'iwara:request', id, url, options: payload, timeout }, location.origin)
  })
}

async function call(
  path,
  {
    method = 'GET',
    query = {},
    data,
    token = account.access,
    extra = {},
    timeout = 10500,
    signal,
    refresh = true,
  } = {},
) {
  const url = new URL(trusted(path))
  for (const [k, v] of Object.entries(query)) if (v != null && v !== '') url.searchParams.set(k, v)
  const headers = { Accept: 'application/json', ...extra }
  if (token) headers.Authorization = 'Bearer ' + token
  const form = data instanceof FormData
  if (data && !form) headers['Content-Type'] = 'application/json'
  const options = { method, headers, body: form ? data : JSON.stringify(data) }
  for (let attempt = 0; ; attempt++) {
    signal?.throwIfAborted()
    const ctrl = new AbortController()
    const timer = setTimeout(() => ctrl.abort(), timeout)
    const abort = () => ctrl.abort()
    signal?.addEventListener('abort', abort, { once: true })
    try {
      const res = helper()
        ? await connected(url.href, options, timeout, signal)
        : await fetch(url, {
            ...options,
            signal: ctrl.signal,
            credentials: 'omit',
            redirect: 'error',
            referrerPolicy: 'no-referrer',
          })
      const text = await res.text()
      if (res.status === 401 && refresh && account.refresh && token === account.access) {
        renewal ??= renew(account.refresh).finally(() => (renewal = null))
        await renewal
        return call(path, { method, query, data, extra, signal, timeout, refresh: false })
      }
      if (!res.ok) {
        const reason = {
          401: '请重新登录',
          403: 'Iwara 拒绝访问，请检查权限或完成官网验证',
          404: '内容不存在或已删除',
          429: '请求频繁，请稍后重试',
        }[res.status]
        throw Object.assign(Error(reason || 'Iwara HTTP ' + res.status), { status: res.status })
      }
      return text.trim() ? JSON.parse(text) : {}
    } catch (e) {
      signal?.throwIfAborted()
      if (method === 'GET' && !attempt && (!e.status || e.status >= 500) && timeout > 4500) {
        await wait(360)
        continue
      }
      if (e.name === 'AbortError') throw Error('连接超时')
      if (e instanceof TypeError || e instanceof SyntaxError)
        throw Error('浏览器未能读取 Iwara 接口，请检查网络或启用连接助手')
      throw e
    } finally {
      clearTimeout(timer)
      signal?.removeEventListener('abort', abort)
    }
  }
}
async function renew(key) {
  const result = await call('user/token', { method: 'POST', token: key, refresh: false })
  if (key !== account.refresh || !result.accessToken) throw Error('请重新登录')
  account.access = result.accessToken
  sessionStorage.setItem('iflow.auth', JSON.stringify(account))
}
export async function login(email, password) {
  const result = await call('user/login', {
    method: 'POST',
    data: { email, password },
    token: null,
    refresh: false,
  })
  if (!result.token) throw Error('登录失败')
  const { accessToken } = await call('user/token', { method: 'POST', token: result.token, refresh: false })
  if (!accessToken) throw Error('无法获取登录状态')
  const { user } = await call('user', { token: accessToken, refresh: false })
  if (!user?.id) throw Error('无法读取账号')
  Object.assign(account, { user: author(user), access: accessToken, refresh: result.token })
  sessionStorage.setItem('iflow.auth', JSON.stringify(account))
}
export function author(u = {}) {
  const a = u.avatar
  return {
    id: u.id || '',
    username: u.username || '',
    name: u.name || u.username || 'Iwara',
    following: !!u.following,
    friend: !!u.friend,
    followers: u.numFollowers,
    avatar:
      a?.id && a.name
        ? image + 'avatar/' + enc(a.id) + '/' + enc(a.name.includes('.') ? a.name : a.name + '.jpg')
        : '',
  }
}
export function item(v) {
  const u = author(v.user || {})
  const t = v.customThumbnail
  const cover =
    t?.id && t.name
      ? image + 'thumbnail/' + enc(t.id) + '/' + enc(t.name)
      : v.file?.id
        ? image +
          'thumbnail/' +
          enc(v.file.id) +
          '/thumbnail-' +
          String(v.thumbnail || 0).padStart(2, '0') +
          '.jpg'
        : ''
  return {
    id: v.id,
    title: v.title || 'Untitled',
    author: u.name,
    authorId: u.id,
    username: u.username,
    avatar: u.avatar,
    following: u.following,
    description: v.body || '',
    tags: (v.tags || []).map((t) => t.id || t.name).filter(Boolean),
    createdAt: Date.parse(v.createdAt) || 0,
    views: +v.numViews || 0,
    likes: +v.numLikes || 0,
    liked: !!v.liked,
    comments: +v.numComments || 0,
    duration: +v.file?.duration || 0,
    cover,
    private: !!v.private,
    status: v.status || '',
  }
}
export const get = (path, query, signal, timeout) => call(path, { query, signal, timeout })
export const write = (path, enable, data) =>
  call(path, { method: enable === true ? 'POST' : enable === false ? 'DELETE' : enable, data })
export async function list(path, query, signal, timeout) {
  const row = await get(path, query, signal, timeout)
  const items = (row.results || [])
    .map((v) => v.video || v)
    .filter((v) => v.id)
    .map(item)
  if (path === 'favorites/videos') for (const v of items) v.liked = true
  return {
    items,
    total: row.count ?? -1,
    more:
      !!items.length &&
      (row.count != null
        ? (query.page + 1) * (row.limit || query.limit) < row.count
        : items.length >= query.limit),
  }
}
export async function all(path, params = {}) {
  const result = []
  for (let page = 0; page < 200; page++) {
    const row = await get(path, { ...params, page, limit: 50 })
    const batch = row.results || row
    if (!Array.isArray(batch)) throw Error('列表格式错误')
    result.push(...batch)
    if (!batch.length || result.length >= row.count || batch.length < (row.limit || 50)) break
  }
  return result
}
export function recall(req, signal) {
  const { sort, page, month, order } = req
  const [prefix, ...parts] = sort.split(':')
  const value = parts.join(':')
  let params = { sort, date: month }
  if (sort === '__subscribed__') params = { sort: 'date', subscribed: true }
  if (prefix === '__author__') params = { user: value }
  if (['__seasonal__', '__text__', '__tag__'].includes(prefix)) params = { tags: value, sort: order }
  return list('videos', { rating: 'all', page, limit: 36, ...params }, signal, 4400)
}
export async function sources(id, signal) {
  const v = await get('video/' + segment(id), {}, signal, 7600)
  if (!v.fileUrl)
    throw Error(
      v.private ? '仅限好友或无访问权限' : v.embedUrl ? '外部视频，请到官网播放' : '视频正在处理或资源不可用',
    )
  const u = new URL(trusted(v.fileUrl))
  const key = [
    u.pathname.split('/').pop(),
    u.searchParams.get('expires'),
    'mSvL05GfEmeEmsEYfGCnVpEjYgTJraJN',
  ].join('_')
  const bytes = await crypto.subtle.digest('SHA-1', new TextEncoder().encode(key))
  const hash = Array.from(new Uint8Array(bytes), (v) => v.toString(16).padStart(2, '0')).join('')
  const data = await call(u.href, { extra: { 'X-Version': hash }, signal, token: null, timeout: 7000 })
  const choices = data
    .filter((s) => s.src?.view || s.src?.download)
    .map(({ name, src }) => ({
      name,
      url: trusted(src.view || src.download),
      download: trusted(src.download || src.view),
      score: /^source$/i.test(name) ? 10000 : parseInt(name.match(/\d+/)?.[0]) || 0,
    }))
    .sort((a, b) => b.score - a.score)
  if (!choices.length) throw Error('没有可播放的清晰度')
  return { detail: item(v), choices }
}
export async function upload(file, info, progress, signal) {
  const form = new FormData()
  form.append('file', file)
  const files = 'https://files.iwara.tv/upload/video'
  const ticket = await call(files, { method: 'POST', data: form, timeout: 1800000, signal })
  for (let i = 0; i < 600; i++) {
    signal.throwIfAborted()
    progress('等待处理…')
    await wait(3000)
    const status = await call(files + '/' + segment(ticket.id) + '/' + segment(ticket.key), {
      signal,
      token: null,
    })
    if (status.state === 'failed') throw Error('视频处理失败')
    if (status.state === 'completed' && status.data?.id) {
      progress('提交作品…')
      const published = await call('videos', {
        method: 'POST',
        data: { ...info, file: status.data, thumbnail: 0 },
        signal,
      })
      if (!published.id) throw Error('请先在官网确认作品是否已发布')
      return published
    }
    progress('处理中 ' + (+status.progress || 0) + '%')
  }
  throw Error('处理超时，请查看官网')
}
