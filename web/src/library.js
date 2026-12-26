import * as rank from '../build/js/ranking.mjs'
import * as api from './api.js'

const opening = new Promise((resolve, reject) => {
  const request = indexedDB.open('IwaraFlow-Web', 1)
  request.onupgradeneeded = () => {
    request.result.createObjectStore('accounts')
  }
  request.onsuccess = () => resolve(request.result)
  request.onerror = () => reject(request.error)
})
const scope = api.account.user?.id || 'guest'
async function db(store, key, op = 'get', data) {
  const db = await opening
  return new Promise((resolve, reject) => {
    const tx = db.transaction(store, op === 'get' ? 'readonly' : 'readwrite')
    const table = tx.objectStore(store)
    const request = op === 'put' ? table.put(data, scope + ':' + key) : table[op](scope + ':' + key)
    tx.oncomplete = () => resolve(request.result)
    tx.onabort = () => reject(tx.error)
  })
}
export function blank() {
  return {
    longTerm: {},
    extra: {},
    manual: {},
    multipliers: {},
    blocked: [],
    names: [],
    authors: [],
    events: [],
    shown: [],
    favorites: [],
    history: [],
    seen: [],
    likes: [],
    follows: [],
    searches: [],
    drafts: {},
    cache: [],
    uploads: [],
  }
}
export let state = blank()
export const settings = {
  lang: 'zh-CN',
  auto: true,
  skip: true,
  mute: true,
  danmaku: false,
  translate: true,
  translateDan: false,
  delay: 15,
  tap: true,
  pip: false,
  quality: '',
  rate: 1,
  classics: 12,
  provider: 'google',
  endpoint: '',
  model: '',
  region: '',
  discover: 'popularity',
  opacity: 85,
  danSize: 18,
  danTime: 9,
  danRows: 5,
  ...JSON.parse(localStorage.getItem('iflow.settings') || '{}'),
}
export const saveOptions = () => localStorage.setItem('iflow.settings', JSON.stringify(settings))
export async function init() {
  state = { ...blank(), ...(await db('accounts', 'state')) }
}
export function save() {
  if ((api.account.user?.id || 'guest') !== scope) return Promise.resolve()
  return db('accounts', 'state', 'put', state)
}
export async function restore(raw) {
  if (raw?.format !== 'iflow-web-1' || !raw.data) throw Error('无效的网页版备份')
  const target = blank()
  for (const k of Object.keys(target)) {
    if (k === 'cache' || k === 'drafts') continue
    const v = raw.data[k]
    if (v && typeof v === 'object' && Array.isArray(v) === Array.isArray(target[k])) target[k] = v
  }
  rank.interests(target)
  state = target
  await save()
}
export function log(v, action, weight) {
  const event = rank.record(state, v, action, weight)
  if (action === 'extra') state.extra[v.id] = event
  else state.events = [event, ...state.events].slice(0, 3000)
  if (action === 'unlike') delete state.extra[v.id]
}
export function mark(v, position) {
  const last = state.history.find((t) => t.id === v.id)
  state.history = [
    { ...v, position, when: Date.now(), visits: (last?.visits || 0) + 1 },
    ...state.history.filter((t) => t.id !== v.id),
  ].slice(0, 600)
  state.seen = [...new Set([v.id, ...state.seen])].slice(0, 30000)
}
let previous
export function report(v, ms, duration, end, repeat, rewind, swipe, recommend) {
  const saved = state.favorites.some((t) => v.id === t.id)
  const w = rank.watch(ms, duration, end, repeat, rewind, v.liked || saved)
  const skip = swipe && w <= -0.08
  if (w >= 0.08) {
    log(v, end ? 'complete' : 'watch', w)
    previous = null
  }
  if (skip) {
    log(v, 'skip', w)
    if (previous && previous.id !== v.id) {
      const author = previous.author.toLowerCase() === v.author.toLowerCase()
      const tags = v.tags.filter((tag) => previous.tags.some((t) => t.toLowerCase() === tag.toLowerCase()))
      if (author || tags.length)
        log(
          { ...v, tags, description: '', author: author ? v.author : '', authorId: author ? v.authorId : '' },
          'skip_streak',
          -0.5,
        )
    }
    previous = v
  }
  if (recommend) {
    const sources = [...(v.sources || [])]
    if (v.classic) sources.push('classic')
    if (v.explore) sources.push('exploration')
    state.shown = [{ sources: sources.length ? sources : ['other'], skip, ms }, ...state.shown].slice(0, 2000)
  }
}
export async function sync() {
  if (!api.account.user) return
  await Promise.allSettled([
    api.all('user/' + api.segment(scope) + '/following').then((rows) => {
      state.follows = rows.map((t) => api.author(t.user || t))
    }),
    api.all('favorites/videos').then((rows) => {
      const known = new Set(state.likes.map((t) => t.id))
      const liked = rows.map((r) => ({ ...api.item(r.video || r), liked: true }))
      for (const v of liked.slice(0, 2000).reverse()) if (!known.has(v.id)) log(v, 'cloud_like', 1.2)
      state.likes = liked
      state.seen = [...new Set([...state.seen, ...liked.map((t) => t.id)])]
    }),
  ])
  await save()
}
function decorate(ranked, lookup) {
  return ranked.map((info) => ({ ...lookup.get(info.id), ...info }))
}
export function reorder(items) {
  return decorate(rank.rerank(state, items), new Map(items.map((t) => [t.id, t])))
}
export async function recommend(signal) {
  const classicPage = rank.start(state, !!api.account.user, settings.classics)
  const lookup = new Map()
  const deadline = performance.now() + 9000
  let classic = [],
    error,
    answer,
    size = 0
  const classicJob = !settings.classics
    ? null
    : api
        .recall({ sort: 'likes', page: classicPage }, signal)
        .then((row) => {
          classic = row.items
        })
        .catch(() => {})
  for (let round = 0; round <= 3; round++) {
    signal.throwIfAborted()
    const plan = rank.plan(round)
    const pages = Array(plan.length).fill(null)
    const start = performance.now()
    const limit = Math.min(deadline - start, round && answer?.fresh >= 12 ? 1500 : 9000)
    let grace
    await new Promise((resolve) => {
      const cap = setTimeout(resolve, Math.max(0, limit))
      const ready = new Set()
      let useful = 0,
        waiting = plan.length
      Promise.all(
        plan.map(async (req, i) => {
          try {
            const row = await api.recall(req, signal)
            pages[i] = row
            waiting--
            if (row.items.length) useful++
            row.items.forEach((v) => {
              if (ready.size < 36 && rank.eligible(v)) ready.add(v.id)
            })
            if (useful >= 3 && waiting <= plan.length / 2 && ready.size >= 36 && !grace)
              grace = setTimeout(resolve, 550)
          } catch (e) {
            waiting--
            error = e
          }
        }),
      ).finally(() => {
        clearTimeout(grace)
        clearTimeout(cap)
        resolve()
      })
    })
    signal.throwIfAborted()
    for (const row of pages) for (const v of row?.items || []) if (!lookup.has(v.id)) lookup.set(v.id, v)
    if (!lookup.size && error) throw error
    rank.merge(round, pages)
    if (!round && classicJob)
      await Promise.race([
        classicJob,
        new Promise((r) => setTimeout(r, Math.max(0, 350 - performance.now() + start))),
      ])
    signal.throwIfAborted()
    classic.forEach((v) => {
      if (!lookup.has(v.id)) lookup.set(v.id, v)
    })
    answer = rank.finish(
      settings.skip,
      state.seen,
      state.favorites.map((v) => v.id),
      state.follows.map((u) => u.id),
      classic,
      round,
      size,
      performance.now() < deadline,
    )
    if (!answer.refill) break
    size = answer.size
  }
  const result = decorate(answer.items, lookup)
  if (result.length) {
    state.cache = result.slice(0, 60)
    save()
  }
  return result
}
