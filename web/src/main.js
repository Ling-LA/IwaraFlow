import {
  House,
  Users,
  Flame,
  Compass,
  Search,
  Upload,
  UserRound,
  Settings,
  History,
  Star,
  Heart,
  Download,
  SlidersHorizontal,
  ChevronRight,
  ChevronDown,
  ChevronUp,
  ChevronLeft,
  RefreshCw,
  Play,
  Pause,
  Volume2,
  VolumeX,
  Maximize,
  Minimize,
  PictureInPicture,
  MessageCircle,
  Share2,
  MoreHorizontal,
  X,
  Plus,
  Check,
  ArrowRight,
  LoaderCircle,
  Eye,
  CloudOff,
  Clapperboard,
  RotateCcw,
  RotateCw,
  ThumbsUp,
  Info,
  Trash2,
  ListVideo,
  Menu,
  Send,
  Subtitles,
  Film,
  Radio,
  Bookmark,
  Globe,
  SquarePen,
  Wifi,
  Link,
  Languages,
  ArrowUpDown,
  Keyboard,
} from 'lucide'
import * as rank from '../build/js/ranking.mjs'
import dictionary from '../build/text.json'
import * as api from './api.js'
import {
  state as s,
  settings as opt,
  init,
  save,
  saveOptions,
  restore,
  log,
  mark,
  report,
  sync,
  reorder,
  recommend,
} from './library.js'
import { translate } from './translation.js'

const icons = {
  House,
  Users,
  Flame,
  Compass,
  Search,
  Upload,
  UserRound,
  Settings,
  History,
  Star,
  Heart,
  Download,
  SlidersHorizontal,
  ChevronRight,
  ChevronDown,
  ChevronUp,
  ChevronLeft,
  RefreshCw,
  Play,
  Pause,
  Volume2,
  VolumeX,
  Maximize,
  Minimize,
  PictureInPicture,
  MessageCircle,
  Share2,
  MoreHorizontal,
  X,
  Plus,
  Check,
  ArrowRight,
  LoaderCircle,
  Eye,
  CloudOff,
  Clapperboard,
  RotateCcw,
  RotateCw,
  ThumbsUp,
  Info,
  Trash2,
  ListVideo,
  Menu,
  Send,
  Subtitles,
  Film,
  Radio,
  Bookmark,
  Globe,
  SquarePen,
  Wifi,
  Link,
  Languages,
  ArrowUpDown,
  Keyboard,
}
const $ = (q, p = document) => p.querySelector(q)
const $$ = (q, p = document) => Array.from(p.querySelectorAll(q))
const main = $('#main'),
  viewer = $('#viewer'),
  stage = $('#stage'),
  video = $('video'),
  sheet = $('#sheet'),
  panel = $('#panel')
const E = (v) =>
  String(v ?? '').replace(
    /[&<>"']/g,
    (c) => ({ '<': '&lt;', '>': '&gt;', '&': '&amp;', '"': '&quot;', "'": '&#39;' })[c],
  )
const t = (str) => dictionary[str]?.[['en', 'ja', 'ko'].indexOf(opt.lang)] || str
const I = (name, size = 20) =>
  name
    ? `<svg width="${size}" height="${size}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${icons[
        name
      ][2]
        .map(
          ([tag, attrs]) =>
            `<${tag} ${Object.entries(attrs)
              .map(([k, v]) => (k === 'key' ? '' : k + '="' + v + '"'))
              .join(' ')}/>`,
        )
        .join('')}</svg>`
    : ''
const attr = (a, v = '') => `data-act="${a}" data-val="${E(v)}"`
const button = (a, icon, label = '', v = '', cls = '', tip = '') =>
  `<button type="button" ${attr(a, v)} class="${cls}" aria-label="${E(t(tip || label || a))}" title="${E(t(tip || label))}">${I(icon)}${E(t(label))}</button>`
const ico = (a, name, tip, v = '', cls = '') => button(a, name, '', v, 'icon ' + cls, tip)
const time = (n) =>
  isFinite(n) && n > 0 ? Math.floor(n / 60) + ':' + String(Math.floor(n % 60)).padStart(2, '0') : '0:00'
const num = (n) =>
  new Intl.NumberFormat(opt.lang, { notation: 'compact', maximumFractionDigits: 1 }).format(n || 0)
const date = (n) => (n ? new Date(n).toLocaleDateString(opt.lang) : '')
const link = (id) => 'https://www.iwara.tv/video/' + api.segment(id)
const user = api.account.user
const profile = (v) => ({
  name: v.author,
  id: v.authorId,
  avatar: v.avatar,
  username: v.username,
  following: v.following,
})
const image = (url, cls = '') =>
  url && /^(https:\/\/i\.iwara\.tv\/|blob:)/.test(url)
    ? `<img class="${cls}" loading="lazy" src="${E(url)}" alt="">`
    : ''
const avatar = (u) => `<span class="avatar">${image(u?.avatar) || E((u?.name || 'I').slice(0, 1))}</span>`
const section = (title, extra = '') => `<div class="row heading"><h2>${E(t(title))}</h2>${extra}</div>`
const tabs = (values, active, a) =>
  `<div class="tabs">${values.map(([k, v]) => button(a, '', v, k, k === active ? 'active' : '')).join('')}</div>`
const busy = () => `<div class="empty">${I('LoaderCircle', 30)} ${t('加载中…')}</div>`
const empty = (text, actions = '', icon = 'Film') =>
  `<div class="empty">${I(icon, 35)}<p>${E(t(text))}</p><div class="line">${actions}</div></div>`
const repo = 'https://github.com/Ling-LA/IwaraFlow'
const out = (href, label) =>
  `<a href="${E(href)}" rel="noopener noreferrer" target="_blank">${E(t(label))} ${I('ArrowRight', 16)}</a>`
const options = (pairs, value) =>
  pairs
    .map((pair) => {
      const [val, title] = Array.isArray(pair) ? pair : [pair, pair]
      return `<option value="${E(val)}" ${val == value ? 'selected' : ''}>${E(t(title))}</option>`
    })
    .join('')
let timer
function toast(msg) {
  clearTimeout(timer)
  const node = $('#toast')
  node.hidden = false
  node.textContent = t(msg)
  timer = setTimeout(() => (node.hidden = true), 3050)
}
const fail = (e) => {
  if (e?.name !== 'AbortError') toast(e.message || String(e))
}
function dialog(title, html) {
  sheet.innerHTML = section(title, ico('close', 'X', '关闭')) + html
  if (!sheet.open) sheet.showModal()
  sheet.scrollTop = 0
}
function auth() {
  if (user) return true
  loginBox()
  return false
}
const nav = [
  ['home', 'House', '推荐'],
  ['following', 'Users', '关注'],
  ['trending', 'Flame', '流行'],
  ['discover', 'Compass', '发现'],
  ['stars', 'Star', '我的收藏'],
  ['likes', 'Heart', '我的点赞'],
  ['history', 'History', '浏览历史'],
  ['interests', 'SlidersHorizontal', '兴趣管理'],
  ['settings', 'Settings', '设置'],
]
const libraryLinks = () =>
  nav
    .slice(4)
    .map(([k, i, name]) => button('nav', i, name, k, 'listbtn'))
    .join('')
let page,
  request,
  playing,
  failed = false,
  working = false
const pages = new Map(),
  people = new Map()
const personKey = (u) => {
  people.set(u.id, u)
  return u.id
}
function shell() {
  document.documentElement.lang = opt.lang
  $('#header').innerHTML =
    `<button class="brand" data-act="nav" data-val="home"><span class="logo"><img src="./icon.png" alt=""></span>Iwara<span>Flow</span></button>
  <div class="mobile">${nav
    .slice(0, 4)
    .map(([k, i, n]) => button('nav', '', n, k, page?.key === k ? 'active' : ''))
    .join('')}</div>
  <form id="find">${I('Search')}<input name="term" type="search" placeholder="${t('搜索视频、标签或作者')}" aria-label="${t('搜索')}" maxlength="180" autocomplete="off" value="${E(page?.term)}"><kbd>/</kbd></form>
  <nav id="wideNav">${nav
    .slice(0, 8)
    .map(
      ([key, ic, n], i) =>
        (i === 4 ? '<i></i>' : '') + ico('nav', ic, n, key, page?.key === key ? 'active' : ''),
    )
    .join('')}</nav>
  <div class="line tools">${ico('settings', 'Settings', '设置', '', 'desktop')} ${ico('find', 'Search', '搜索', '', 'phone')}${button('upload', 'Upload', '上传', '', 'desktop')}
  ${user ? `<button data-act="mine" class="account">${avatar(user)}</button>` : button('login', 'UserRound', '登录', '', 'primary desktop')}
  ${ico('mine', 'Menu', '菜单', '', 'phone')}</div>`
  $('#nav').innerHTML =
    nav
      .map(
        ([k, i, n], j) =>
          (j === 4 || j === 8 ? '<hr>' : '') + button('nav', i, n, k, page?.key === k ? 'selected' : ''),
      )
      .join('') +
    `<div class="foot">${button('connect', failed ? 'CloudOff' : 'Globe', failed ? '连接助手' : '网络设置')}<small>IwaraFlow Web</small></div>`
}
function mine() {
  dialog(
    user?.name || 'IwaraFlow',
    `<div class="menu">${user ? button('author', 'UserRound', '我的主页', personKey(user)) + button('relations', 'Users', '全部关注', 'following') + button('relations', 'Users', '我的粉丝', 'followers') : button('login', 'UserRound', '登录')}
  ${button('upload', 'Upload', '上传')}${libraryLinks()}${button('connect', 'Globe', '网络设置')}${user ? button('logout', 'UserRound', '退出登录') : ''}</div>`,
  )
}
function loginBox() {
  dialog(
    '登录',
    `<form id="login" class="stack"><label>${t('邮箱')}<input type="email" name="email" autocomplete="username" required></label>
    <label>${t('密码')}<input name="password" type="password" autocomplete="current-password" required></label>
    <button class="primary">${t('登录')}</button><small>${t('密码仅发送给 Iwara，登录状态保留在当前标签页。')}</small>
    <div class="row">${out('https://www.iwara.tv/register', '注册')}${button('connect', 'Globe', '连接助手')}</div></form>`,
  )
}
function connection() {
  dialog(
    '网络设置',
    `<div class="stack"><p>${t(api.helper() ? '已启用连接助手' : '网页优先直连 Iwara。若浏览器限制跨域请求，可在支持用户脚本的浏览器中安装连接助手。')}</p>
  ${out('https://www.iwara.tv/', '访问 Iwara 官网')}${out('https://www.tampermonkey.net/', '安装用户脚本管理器')}
  ${out('./iwara-flow.user.js', '安装 IwaraFlow 连接助手')}
  <small>${t('助手仅在此网页生效，通过浏览器读取 Iwara 接口。安装后刷新网页。遇到站点验证请先在官网完成。')}</small>
  ${button('online', 'RefreshCw', '重新连接', '', 'primary')}
  ${out(repo + '/releases/latest', '下载 Android 版')}</div>`,
  )
}
function welcome(msg) {
  return `<div class="coast" style="margin-top:22px"><div><div class="eyebrow">${I('Radio', 17)} IWARA FLOW</div>
    <h1>${t('连接 Iwara')}</h1><p>${E(t(msg))}</p>
    <div class="line">${button('connect', 'Globe', '连接助手', '', 'primary')}${page?.busy ? I('LoaderCircle') : button('online', 'RefreshCw', '重新连接', '', 'glass')}</div></div></div>
    ${section('我的资料库', button('interests', 'SlidersHorizontal', '兴趣管理'))}
    <div class="shelves">${[
      ['likes', 'Heart', '我的点赞'],
      ['stars', 'Star', '我的收藏'],
      ['history', 'History', '浏览历史'],
    ]
      .map(
        ([k, i, n]) =>
          `<button ${attr('nav', k)}><span>${I(i, 23)}</span>${t(n)}<small>${(k === 'stars' ? s.favorites : s[k]).length}</small>${I('ChevronRight', 17)}</button>`,
      )
      .join('')}</div>
    ${s.history.length ? section('继续观看') + grid(s.history.slice(0, 4), 'resume') : ''}`
}
function cover(v) {
  return `<div class="cover">${image(v.cover) || I('Film', 30)}${v.duration ? `<small>${time(v.duration)}</small>` : ''}${v.issue ? `<b>${E(v.issue)}</b>` : ''}
    ${v.position && v.duration ? `<i style="width:${Math.min(100, (v.position * 100) / v.duration)}%"></i>` : ''}</div>`
}
function grid(items, action = 'play') {
  return `<div class="grid">${items
    .map(
      (v, i) => `<article><button class="card" ${attr(action, i)}>${cover(v)}<strong>${E(v.title)}</strong>
  <small>${E(v.author)} <span>${I('Eye', 14)} ${num(v.views)}</span></small></button>
  </article>`,
    )
    .join('')}</div>`
}
const byline = (u) =>
  `<button class="byline" ${attr('author', personKey(u))}>${avatar(u)}<strong>${E(u.name)}</strong></button>`
function following() {
  const watched = (id) => s.history.filter((t) => t.authorId === id).reduce((n, v) => n + v.visits, 0)
  const authors = unique([...s.follows, ...page.items.map(profile)]).sort(
    (a, b) => watched(b.id) - watched(a.id),
  )
  return `<div class="timeline">${section('最常访问', button('relations', 'ChevronRight', '全部关注', 'following'))}
    <div class="strip">${authors.slice(0, 24).map(byline).join('')}</div>${page.items
      .map(
        (
          v,
          i,
        ) => `<article class="post"><div class="row">${byline(profile(v))}<small>${date(v.createdAt)}</small></div>
      <button class="card" ${attr('play', i)}>${cover(v)}<strong>${E(v.title)}</strong></button>
      <div class="row">${button('send', 'Share2', '分享', i)}${button('post', 'MessageCircle', num(v.comments), i)}${button('likeCard', 'Heart', num(v.likes), i, v.liked ? 'pink' : '')}</div></article>`,
      )
      .join('')}</div>`
}
function profileHeader(u) {
  return `<div class="profile"><div class="row">${avatar(u)}<h2>${E(u.name)}</h2>${user?.id !== u.id ? button('followUser', u.following ? 'Check' : 'Plus', u.following ? '已关注' : '关注', u.id, 'primary') : ''}</div>
    <details><summary>@${E(u.username)} · ${t('简介')}</summary><p>${E(u.bio)}</p></details><div class="line">
    ${user?.id !== u.id ? button('friend', 'Users', u.friend ? '删除好友' : u.pending ? '取消申请' : '申请好友', u.id) : ''}${button('shareUser', 'Share2', '分享', u.id)}</div></div>`
}
const unique = (items) => Array.from(new Map(items.map((v) => [v.id, v])).values())
const userList = (items) =>
  `<div class="stack people">${items.map((u) => `<div class="row">${byline(u)}<small>${E(u.username)}</small></div>`).join('')}</div>`
function listBody() {
  const p = page
  if (p.key === 'following') return following()
  if (p.kind === 'users' || p.key === 'relations') return userList(p.items)
  return grid(p.items)
}
function draw() {
  const p = page
  main.hidden = false
  let h = section(
    p.title,
    (p.key === 'stars' && user
      ? button('folders', 'Bookmark', '收藏夹')
      : p.key === 'history'
        ? button('clearHistory', 'Trash2', '清空')
        : '') + ico('refresh', 'RefreshCw', '刷新'),
  )
  if (p.key === 'discover')
    h += tabs(
      [
        ['date', '最新'],
        ['popularity', '人气'],
      ],
      opt.discover,
      'discover',
    )
  if (p.key === 'author') h += profileHeader(p.u)
  if (p.key === 'search') {
    h +=
      tabs(
        [
          ['videos', '视频名'],
          ['tags', '标签'],
          ['users', '作者名'],
        ],
        p.kind,
        'kind',
      ) +
      `<div class="line filters">${button('literal', 'Languages', p.literal ? '精确匹配' : '多语言匹配')}${
        p.kind !== 'users'
          ? `<select id="sort">${options(
              [
                ['date', '上传时间'],
                ['likes', '点赞数'],
                ['views', '播放量'],
              ],
              p.sort,
            )}</select>${button('order', 'ArrowUpDown', p.asc ? '升序' : '降序')}`
          : ''
      }</div>`
  }
  if (p.key === 'home' && p.exhausted)
    h += empty('暂无可推荐的视频', button('interests', 'SlidersHorizontal', '兴趣管理'))
  else if (p.key === 'home' && !p.items.length && (p.error || p.busy))
    h = welcome(
      p.busy
        ? '正在连接 Iwara…'
        : api.helper()
          ? '连接助手已启用。请检查网络或在 Iwara 官网完成验证后重试。'
          : '浏览器暂时无法读取视频。请检查网络，或在支持用户脚本的浏览器中启用连接助手。',
    )
  else {
    if (p.items.length) h += listBody()
    if (p.error)
      h += empty(
        p.error,
        button('refresh', 'RefreshCw', '重试') + button('connect', 'Wifi', '连接助手'),
        'CloudOff',
      )
    else if (p.busy) h += busy()
    else if (p.more) h += button('more', 'ChevronDown', '加载更多', '', 'more')
    else if (!p.items.length) h += empty('暂无内容')
  }
  main.innerHTML = h
  if ($('.more', main)) observer.observe($('.more', main))
}
const observer = new IntersectionObserver(
  (entries) => {
    if (entries.some((e) => e.isIntersecting && e.target.isConnected) && viewer.hidden && page.items.length)
      loadMore()
  },
  { rootMargin: '280px' },
)
function go(key, props = {}, push = true) {
  if (['likes', 'following', 'relations', 'folder'].includes(key) && !auth()) return
  if (key === 'settings') return settings()
  if (key === 'interests') return interests()
  sheet.close()
  leavePlayer()
  request?.abort()
  request = new AbortController()
  if (page) {
    page.y = scrollY
    page.busy = false
  }
  page = {
    key,
    title: nav.find(([k]) => k === key)?.[2] || '',
    items: [],
    num: 0,
    more: true,
    kind: 'videos',
    sort: 'date',
    ...props,
  }
  page.uid = crypto.randomUUID()
  pages.set(page.uid, page)
  if (pages.size > 15) pages.delete(pages.keys().next().value)
  history[push ? 'pushState' : 'replaceState']({ uid: page.uid }, '', './')
  shell()
  window.scrollTo(0, 0)
  return loadMore()
}
async function query(p, signal) {
  const page = p.num,
    limit = 36
  const base = { page, limit, rating: 'all' }
  if (p.key === 'home') {
    const items = await recommend(signal)
    if (!page && items.length > 1 && !signal.aborted) {
      // Only promote a verified first playable item. Keep all other items in rank order.
      const candidates = items.slice(0, navigator.connection?.saveData ? 1 : 3)
      const ready = await Promise.race([
        Promise.any(
          candidates.map(async (v) => {
            await resolve(v, signal)
            return v
          }),
        ).catch(() => null),
        new Promise((r) => setTimeout(() => r(null), 3800)),
      ])
      if (ready && ready !== items[0]) items.unshift(items.splice(items.indexOf(ready), 1)[0])
    }
    if (signal.aborted) return
    if (items.length) return { items, more: true }
    if (!p.items.length) p.exhausted = true
    return { items: [], more: false }
  }
  if (p.key === 'relations')
    return {
      items: (await api.all('user/' + api.segment(user.id) + '/' + p.relation)).map((r) =>
        api.author(r.user && p.relation === 'following' ? r.user : r.follower || r),
      ),
    }
  if (p.key === 'search') {
    const q = rank.search(p.term, p.literal)
    const results = await Promise.allSettled(
      q.seeds.slice(0, 6).map(async (term) => {
        if (p.kind === 'tags') return api.list('videos', { ...base, sort: p.sort, tags: term }, signal)
        if (p.kind === 'users') {
          const r = await api.get('search', { page, limit, query: term, type: 'users' }, signal)
          return { items: r.results.map((u) => api.author(u.user || u)), more: (page + 1) * limit < r.count }
        }
        return api.list('search', { page, limit, query: term, type: 'videos', sort: p.sort }, signal)
      }),
    )
    const ok = results.filter((r) => r.status === 'fulfilled').map((r) => r.value)
    if (!ok.length) throw results[0]?.reason || Error('请输入搜索内容')
    return {
      items: ok.flatMap((r) => r.items).filter((v) => q.test(v, p.kind)),
      more: ok.some((r) => r.more),
    }
  }
  if (p.key === 'author') {
    if (!page && p.u.username)
      api
        .get('profile/' + api.segment(p.u.username), {}, signal)
        .then((r) => {
          if (p !== windowPage()) return
          Object.assign(p.u, api.author(r.user), {
            bio: r.body || '',
            pending: r.user?.friendStatus === 'pending',
          })
          draw()
        })
        .catch(() => {})
    return api.list('videos', { ...base, user: p.u.id }, signal)
  }
  if (p.key === 'folder') return api.list('playlist/' + api.segment(p.folder), { page, limit: 50 }, signal)
  if (p.key === 'likes') return api.list('favorites/videos', { page, limit: 50 }, signal)
  if (p.key === 'following') return api.list('videos', { ...base, subscribed: true, sort: 'date' }, signal)
  if (['stars', 'history'].includes(p.key)) return { items: [...s[p.key === 'stars' ? 'favorites' : p.key]] }
  return api.list('videos', { ...base, sort: p.key === 'trending' ? 'trending' : opt.discover }, signal)
}
const windowPage = () => page
async function loadMore() {
  const p = page
  if (p.busy || !p.more) return
  p.busy = true
  p.error = ''
  if (viewer.hidden) draw()
  try {
    const result = await query(p, request.signal)
    if (p !== page || !result) return
    p.num++
    const count = p.items.length
    const known = new Set(p.items.map((v) => v.id))
    p.items.push(...unique(result.items).filter((v) => !known.has(v.id)))
    p.more = result.more && (p.key !== 'home' || p.items.length > count)
    if (p.key === 'search') sortSearch()
    if (failed) {
      failed = false
      shell()
    }
  } catch (e) {
    if (e.name === 'AbortError' || page !== p) return
    p.error = e.message
    failed = true
    shell()
    if (p.key === 'home' && !p.items.length && s.cache.length) {
      p.items = reorder(s.cache)
      toast('暂时离线，已恢复上次的推荐')
    }
  } finally {
    p.busy = false
    if (page === p) {
      if (!viewer.hidden) queue()
      else if (p.key === 'home' && p.items.length) play(0, true)
      else draw()
    }
  }
}
function sortSearch() {
  const k = page.kind === 'users' ? 'followers' : page.sort === 'date' ? 'createdAt' : page.sort
  page.items.sort((a, b) => ((b[k] || 0) - (a[k] || 0)) * (page.asc ? -1 : 1))
}
function refresh() {
  if (!viewer.hidden && page.key !== 'home') {
    leavePlayer()
    draw()
    return
  }
  const { key, title, kind, term, sort, literal, asc, u, folder, relation } = page
  go(key, { title, kind, term, sort, literal, asc, u, folder, relation }, false)
}
function search(term, kind = 'videos') {
  term = term.trim()
  if (!term) return
  const id = term.match(/^https:\/\/(?:www\.)?iwara\.tv\/video\/([\w-]+)/)?.[1]
  if (id) {
    openLink(id)
    return
  }
  s.searches = [term, ...s.searches.filter((a) => a !== term)].slice(0, 20)
  if (kind === 'tags')
    log(
      { ...api.item({ id: 'tag:' + term, title: term }), author: '', tags: [rank.canonical(term)] },
      'search',
      0.25,
    )
  save()
  go('search', { title: term, term, kind })
}
async function openLink(id) {
  try {
    const v = api.item(await api.get('video/' + api.segment(id)))
    sheet.close()
    go('shared', { title: '分享', items: [v], more: false })
    draw()
    play(0)
  } catch (e) {
    fail(e)
  }
}

const current = () => playing?.v
const saved = (v) => s.favorites.some((x) => x.id === v.id)
const started = () => {
  if (playing) {
    playing.tick = performance.now()
    playing.frame = true
  }
}
function tick() {
  if (playing?.tick) {
    playing.ms += Math.max(0, performance.now() - playing.tick)
    playing.tick = 0
  }
}
function release(swipe = false, end = false) {
  const p = playing
  if (!p) return
  tick()
  p.ctrl.abort()
  if (p.frame && !p.error) {
    mark(p.v, end ? 0 : video.currentTime)
    report(p.v, p.ms, (video.duration || 0) * 1000, end, p.repeated, p.rewind, swipe, page.key === 'home')
    save().catch(fail)
  }
  playing = null
  video.pause()
  video.removeAttribute('src')
  video.removeAttribute('poster')
  video.load()
  $('#dan').replaceChildren()
  $('#status').innerHTML = ''
  panel.hidden = true
  panel.innerHTML = ''
}
function leavePlayer() {
  release()
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {})
  viewer.classList.remove('full')
  viewer.hidden = true
  main.hidden = false
  document.body.classList.remove('viewing')
}
function queue() {
  if (!playing) return
  const idx = playing.i
  page.index = idx
  const v = playing.v
  $('#queue').innerHTML =
    `<div class="authorCard">${byline(profile(v))}
    <small>${'@' + E(v.username || v.author)}</small>
    <div class="line">${v.authorId && v.authorId !== user?.id ? button('followUser', v.following ? 'Check' : 'Plus', v.following ? '已关注' : '关注', v.authorId, 'primary') : button('panel', 'Info', '简介', 'intro')}
    ${button('why', 'Radio', '推荐理由')}</div></div>${button('panel', 'Subtitles', '弹幕列表', 'comments', 'railBtn')}
    <div class="listHead"><strong>${t('接下来播放')}</strong>${check('auto', '自动连播')}</div>` +
    `<div class="qscroll">${page.items
      .slice(Math.max(0, idx - 3), idx + 25)
      .map((v, j) => {
        const n = j + Math.max(0, idx - 3)
        return `<button ${attr('play', n)} class="qcard ${n === idx ? 'now' : ''}">${cover(v)}<span><strong>${E(v.title)}</strong>
        <small>${E(v.author)}</small><small>${n === idx ? I('Radio', 15) + ' ' + t('正在播放') : E(t(v.reason || date(v.createdAt)))}</small></span></button>`
      })
      .join('')}</div>`
  const now = $('.now')
  if (now) now.parentElement.scrollTop = Math.max(0, now.offsetTop - 12)
  belowVideo()
}
function controls() {
  const p = playing
  if (!p) return
  const v = p.v
  $('#top').innerHTML =
    (page.key !== 'home' ? ico('back', 'ChevronLeft', '返回') : '') +
    `<div class="line">${ico('prev', 'ChevronUp', '上一条')}${ico('next', 'ChevronDown', '下一条')}${ico('queue', 'ListVideo', '播放列表', '', 'mobileQueue')}</div>`
  $('#caption').innerHTML =
    `<div class="line">${byline(profile(v))}${v.authorId && v.authorId !== user?.id ? button('followUser', v.following ? 'Check' : 'Plus', v.following ? '已关注' : '关注', v.authorId, v.following ? 'glass' : 'primary') : ''}</div>
    <button data-act="panel" data-val="intro" class="title">${E(v.title)}</button>
    <div class="tags">${v.tags
      .slice(0, 5)
      .map((tag) => button('tag', '', '#' + tag, tag))
      .join('')}</div>`
  const action = (a, i, n, title, on = '') =>
    `<button ${attr(a)} title="${E(t(title))}" aria-label="${E(t(title))}" class="${on}">${I(i, 26)}${E(t(n))}</button>`
  $('#actions').innerHTML =
    action('like', 'Heart', num(v.likes), '点赞', v.liked ? 'pink' : '') +
    action('favorite', 'Star', saved(v) ? '已收藏' : '收藏', '收藏', saved(v) ? 'gold' : '') +
    (action('panel', 'MessageCircle', v.comments ? num(v.comments) : '评论', '评论') +
      action('share', 'Share2', '分享', '分享')) +
    action('moreVideo', 'MoreHorizontal', '', '更多')
  $('#controls').innerHTML =
    `<input id="seek" aria-label="${t('进度')}" type="range" min="0" step="0.05" max="${video.duration || 1}" value="${video.currentTime}">
    <div class="line">${ico('toggle', video.paused ? 'Play' : 'Pause', '播放 / 暂停')}${ico('jump', 'RotateCcw', '后退', -opt.delay, 'desktop')}${ico('jump', 'RotateCw', '快进', opt.delay, 'desktop')}
    <span id="clock"></span><div class="spacer"></div>${ico('sound', video.muted ? 'VolumeX' : 'Volume2', '声音')}
    <select id="rate" aria-label="${t('倍速')}">${options(
      [0.5, 0.75, 1, 1.25, 1.5, 2, 3].map((n) => [n, n + '×']),
      opt.rate,
    )}</select>
    ${
      p.choices?.length > 1
        ? `<select id="quality" aria-label="${t('清晰度')}">${options(
            p.choices.map((v) => v.name),
            p.choices[p.quality].name,
          )}</select>`
        : ''
    }
    ${ico('danmaku', 'Subtitles', '弹幕', '', opt.danmaku ? 'active' : '')}
    ${document.pictureInPictureEnabled ? ico('pip', 'PictureInPicture', '画中画') : ''}
    ${ico('full', viewer.classList.contains('full') ? 'Minimize' : 'Maximize', '全屏')}</div>`
  belowVideo()
  progress()
}
function belowVideo() {
  const v = current()
  if (!v) return
  $('#videoTitle').innerHTML =
    `<h1>${page.key === 'home' ? '' : ico('back', 'ChevronLeft', '返回')}${E(v.title)}</h1>
  <div class="metrics">${I('Eye', 15)}${num(v.views)}<i></i>${I('MessageCircle', 14)}${num(v.comments)}<i></i>${date(v.createdAt)}</div>`
  const selection = s.drafts[v.id] || ''
  $('#under').innerHTML =
    `${`<form id="quick" class="line">${ico('danmaku', 'Subtitles', '弹幕', '', opt.danmaku ? 'active' : '')}${ico('panel', 'Settings', '弹幕设置', 'dan')}
   <input name="body" maxlength="2000" placeholder="${t('发送弹幕评论')}" value="${E(selection)}" required><button>${t('发送')}</button></form>`}
   <div class="line reactions">${button('like', 'ThumbsUp', num(v.likes), '', v.liked ? 'active' : '', '点赞')}
   ${button('favorite', 'Star', saved(v) ? '已收藏' : '收藏', '', saved(v) ? 'gold' : '')}
   ${button('folders', 'Bookmark', '收藏夹') + button('share', 'Share2', '分享') + button('download', 'Download', '下载') + button('panel', 'MessageCircle', '评论', 'comments')}
   <div class="spacer"></div>${ico('moreVideo', 'MoreHorizontal', '更多')}</div>
   <div class="line wrap">${v.tags.map((tag) => button('tag', '', '#' + tag, tag, 'soft')).join('')}</div>
   ${v.description ? textBody(v.description) : ''}`
  const followBtn = $('.authorCard [data-act="followUser"]')
  if (followBtn)
    followBtn.outerHTML = button(
      'followUser',
      v.following ? 'Check' : 'Plus',
      v.following ? '已关注' : '关注',
      v.authorId,
      'primary',
    )
}
function progress() {
  const bar = $('#seek')
  if (!bar) return
  bar.max = video.duration || 1
  bar.value = video.currentTime
  bar.style.setProperty('--value', (video.currentTime / (video.duration || 1)) * 100 + '%')
  $('#clock').textContent = time(video.currentTime) + ' / ' + time(video.duration)
}
const resolved = new Map()
function resolve(v, signal) {
  const previous = resolved.get(v.id)
  if (previous && previous.until > Date.now() && !previous.signal.aborted) return previous.data
  if (resolved.size > 45) resolved.delete(resolved.keys().next().value)
  const row = { until: Date.now() + 90000, signal, data: api.sources(v.id, signal) }
  resolved.set(v.id, row)
  row.data.catch(() => {
    if (resolved.get(v.id) === row) resolved.delete(v.id)
  })
  return row.data
}
async function play(i, root = false, swipe = false) {
  if (!page.items[i]) return
  const v = page.items[i]
  if (viewer.hidden) {
    page.y = scrollY
    if (!root) history.pushState({ uid: page.uid, watch: true }, '', './')
  }
  release(swipe, video.ended)
  if (page.key === 'search') log(v, 'search_open', 1)
  replyTo = null
  if (!viewer.classList.contains('full')) window.scrollTo(0, 0)
  const position = s.history.find((t) => t.id === v.id)?.position || 0
  const p = (playing = {
    v,
    i,
    ctrl: new AbortController(),
    ms: 0,
    tick: 0,
    repeated: position > 0,
    comments: [],
    lines: [],
    next: 0,
  })
  main.hidden = true
  viewer.hidden = false
  document.body.classList.add('viewing')
  stage.classList.remove('clean')
  video.muted = opt.mute
  if (v.cover?.startsWith('https://i.iwara.tv/')) video.poster = v.cover
  $('#status').innerHTML = I('LoaderCircle', 36)
  controls()
  queue()
  try {
    {
      const { detail, choices } = await resolve(v, p.ctrl.signal)
      if (p !== playing) return
      Object.assign(v, detail)
      queue()
      p.choices = choices
    }
    setSource(
      Math.max(
        0,
        p.choices.findIndex((x) => x.name === opt.quality),
      ),
      position,
    )
    if (opt.danmaku) comments(p)
    if (page.items.length - i <= 4 && page.more) loadMore()
  } catch (e) {
    if (p === playing) playError(e.message)
  }
}
function playError(msg) {
  if (!playing) return
  playing.error = true
  $('#status').innerHTML = empty(
    msg,
    button('retry', 'RefreshCw', '重试') +
      out(link(current().id), '官网播放') +
      button('next', 'ArrowRight', '下一条'),
    'CloudOff',
  )
}
function setSource(index, position = 0) {
  const p = playing
  p.quality = index
  p.resume = position
  video.src = p.choices[index].url
  video.playbackRate = opt.rate
  controls()
  resume(p)
}
async function resume(p) {
  try {
    await video.play()
  } catch (e) {
    if (p !== playing || e.name !== 'NotAllowedError') return
    if (!video.muted) {
      video.muted = true
      controls()
      return resume(p)
    }
    $('#status').innerHTML = ico('toggle', 'Play', '播放')
  }
}
async function step(direction) {
  const p = playing
  if (!p || working) return
  if (direction > 0 && p.i + 1 >= page.items.length && page.more) {
    working = true
    try {
      await loadMore()
    } finally {
      working = false
    }
  }
  if (p !== playing) return
  if (!page.items[p.i + direction]) return toast(direction === 1 ? '没有更多视频了' : '已经是第一条')
  play(p.i + direction, false, true)
}
function toggle() {
  if (!playing) return
  if (video.paused) resume(playing)
  else video.pause()
}
video.onloadedmetadata = () => {
  const p = playing
  if (!p) return
  if (p.resume > 0 && p.resume < video.duration - 1) video.currentTime = p.resume
  p.v.duration = video.duration
  progress()
  if (opt.pip && navigator.mediaSession && 'setActionHandler' in navigator.mediaSession) {
    try {
      navigator.mediaSession.setActionHandler('enterpictureinpicture', () =>
        video.requestPictureInPicture().catch(fail),
      )
    } catch {}
  }
}
video.onplaying = () => {
  if (!playing) return
  started()
  controls()
  $('#status').innerHTML = ''
  const p = playing
  const next = page.items[p.i + 1]
  if (next && !navigator.connection?.saveData && !navigator.connection?.effectiveType?.includes('2g')) {
    setTimeout(() => {
      if (playing === p && video.readyState >= 3) resolve(next, request.signal).catch(() => {})
    }, 900)
  }
}
video.onpause = () => {
  tick()
  controls()
  stage.classList.remove('clean')
}
video.onwaiting = () => {
  tick()
  if (playing && !playing.error) $('#status').innerHTML = I('LoaderCircle', 32)
}
video.onseeking = tick
video.onseeked = () => {
  if (!video.paused && video.readyState >= 3) started()
}
video.ontimeupdate = () => {
  progress()
  if (playing && opt.danmaku) fly()
}
video.onended = () => {
  if (!playing) return
  if (opt.auto && (playing.i + 1 < page.items.length || page.more)) step(1)
  else {
    const p = playing
    report(p.v, p.ms, video.duration * 1000, true, p.repeated, p.rewind, false, page.key === 'home')
    mark(p.v, 0)
    save()
    p.ms = 0
    p.frame = false
    p.repeated = true
  }
}
video.onerror = () => {
  const p = playing
  if (!p?.choices || !video.getAttribute('src')) return
  if (p.quality + 1 < p.choices.length) return setSource(p.quality + 1, video.currentTime || p.resume)
  if (!p.retry && navigator.onLine) {
    p.retry = true
    resolved.delete(p.v.id)
    resolve(p.v, p.ctrl.signal)
      .then((r) => {
        if (playing === p) {
          p.choices = r.choices
          setSource(0, video.currentTime || p.resume)
        }
      })
      .catch((e) => {
        if (playing === p) playError(e.message)
      })
  } else playError('暂时无法播放，请检查网络或视频格式')
}
function burst(icon = 'ThumbsUp') {
  const el = document.createElement('div')
  el.className = 'burst'
  el.innerHTML = I(icon, 90)
  stage.append(el)
  setTimeout(() => el.remove(), 1000)
}
let pending = false
const guard = async (fn) => {
  if (pending) return
  pending = true
  try {
    await fn()
  } catch (e) {
    fail(e)
  } finally {
    pending = false
  }
}
function react(v, action, weight) {
  log(v, action, weight)
  save().catch(fail)
  if (page.key === 'home' && playing) {
    const start = playing.i + 1
    page.items.splice(start, Infinity, ...reorder(page.items.slice(start)))
    queue()
  }
  if (playing) controls()
  else draw()
}
async function like(v, enable = !v.liked, extra = false) {
  if (!auth()) return
  if (enable === v.liked) {
    if (extra && enable && !s.extra[v.id]) react(v, 'extra', 0.25)
    return
  }
  await api.write('video/' + api.segment(v.id) + '/like', enable)
  v.liked = enable
  v.likes = Math.max(0, v.likes + (enable ? 1 : -1))
  s.likes = s.likes.filter((x) => x.id !== v.id)
  if (enable) s.likes.unshift(v)
  react(v, enable ? 'like' : 'unlike', enable ? 2 : -1.2)
}
async function follow(u, enable, v) {
  if (!u.id || !auth()) return
  if (enable !== u.following) await api.write('user/' + api.segment(u.id) + '/followers', enable)
  u.following = enable
  s.follows = s.follows.filter((a) => a.id !== u.id)
  if (enable) s.follows.unshift(u)
  for (const video of page.items) if (video.authorId === u.id) video.following = enable
  if (v) v.following = enable
  react(
    v || { ...api.item({ id: 'user:' + u.id, user: u }), title: '' },
    enable ? 'follow' : 'unfollow',
    enable ? 1.5 : -1,
  )
}
const members = (v) => api.all('light/playlists', { id: v.id })
const inFolder = (v, id, enabled) =>
  api.write('playlist/' + api.segment(id) + '/' + api.segment(v.id), enabled)
async function favorite(v, enable = !saved(v)) {
  if (enable === saved(v)) return
  if (!enable && user) {
    const folders = await members(v)
    for (const f of folders.filter((x) => x.added)) await inFolder(v, f.id, false)
  }
  s.favorites = s.favorites.filter((x) => x.id !== v.id)
  if (enable) s.favorites.unshift(v)
  react(v, enable ? 'favorite' : 'unfavorite', enable ? 1.4 : -0.9)
}
async function triple() {
  const v = current()
  if (!v || !auth()) return
  if (!v.authorId) throw Error('未取得作者资料，请稍后重试')
  const tasks = [like(v, true), favorite(v, true)]
  if (!v.following && v.authorId && user.id !== v.authorId) tasks.push(follow(profile(v), true, v))
  const results = await Promise.allSettled(tasks)
  const error = results.find((r) => r.status === 'rejected')
  if (error) throw error.reason
  if (v === current()) burst()
}
let hold,
  tap,
  drag,
  wheelAt = 0,
  ignoreClick = false
const touch = $('#touch')
function stopHold() {
  clearTimeout(hold)
  if (drag?.fast) {
    video.playbackRate = opt.rate
    $('#status').innerHTML = ''
  }
}
viewer.addEventListener('pointerdown', (e) => {
  const a = e.target.closest('[data-act]')?.dataset.act
  if (!['favorite', 'like', 'panel'].includes(a) && e.target !== touch) return
  if (!stage.contains(e.target) && !['favorite', 'like'].includes(a)) return
  if (e.button !== 0) return
  ignoreClick = false
  const r = stage.getBoundingClientRect()
  const part =
    viewer.classList.contains('full') && r.width > r.height
      ? (e.clientX - r.left) / r.width
      : (e.clientY - r.top) / r.height
  drag = { x: e.clientX, y: e.clientY, t: performance.now(), pos: video.currentTime, a }
  if (!a) touch.setPointerCapture(e.pointerId)
  const action = a || (part < 0.33 ? 'dislike' : part > 0.67 ? 'speed' : 'like')
  hold = setTimeout(
    () => {
      if (!drag) return
      drag.held = true
      ignoreClick = !!drag.a
      if (action === 'like') guard(triple)
      if (action === 'dislike') dislike()
      if (action === 'favorite') folders(current()).catch(fail)
      if (action === 'panel') showPanel('dan', true)
      if (action === 'speed') {
        drag.fast = true
        video.playbackRate = 2
        $('#status').textContent = '2×'
      }
    },
    action === 'like' ? 1500 : 500,
  )
})
viewer.addEventListener('pointermove', (e) => {
  if (!drag || drag.held) return
  const dx = e.clientX - drag.x,
    dy = e.clientY - drag.y
  if (Math.hypot(dx, dy) < 10) return
  stopHold()
  drag.moved = true
  if (!drag.a && Math.abs(dx) > Math.abs(dy) && video.duration) {
    drag.scrub = true
    const diff =
      Math.sign(dx) * Math.pow(Math.abs(dx) / stage.clientWidth, 1.8) * Math.min(video.duration, 300)
    const dest = Math.min(video.duration, Math.max(0, drag.pos + diff))
    if (Math.abs(dest - video.currentTime) > 0.25) video.currentTime = dest
    $('#status').textContent = time(dest) + ' / ' + time(video.duration)
  }
})
window.addEventListener('pointercancel', () => {
  stopHold()
  drag = null
})
window.addEventListener('pointerup', (e) => {
  if (!drag) return
  stopHold()
  const d = drag
  drag = null
  if (d.a || d.held) {
    setTimeout(() => {
      ignoreClick = false
    }, 100)
    return
  }
  if (d.scrub) {
    if (video.currentTime < d.pos) playing.rewind = true
    $('#status').textContent = ''
    return
  }
  const dy = e.clientY - d.y
  if (Math.abs(dy) > 55) return step(dy < 0 ? 1 : -1)
  if (d.moved) return
  if (!panel.hidden) {
    panel.hidden = true
    return
  }
  if (tap) {
    clearTimeout(tap)
    tap = 0
    guard(async () => {
      const v = current()
      await like(v, true, true)
      if (v?.liked) burst('Heart')
    })
  } else
    tap = setTimeout(() => {
      tap = 0
      if (opt.tap) toggle()
      else stage.classList.toggle('clean')
    }, 235)
})
stage.oncontextmenu = (e) => e.preventDefault()
touch.onwheel = (e) => {
  if (Math.abs(e.deltaY) < 12 || performance.now() - wheelAt < 680) return
  wheelAt = performance.now()
  step(e.deltaY > 0 ? 1 : -1)
}

let panelMode = 'intro',
  replyTo,
  folderVideo,
  folderRows = [],
  pendingUpload
async function comments(p, more = false) {
  if (p.loading || (!more && p.loaded)) return
  p.loading = true
  try {
    const row = await api.get(
      'video/' + api.segment(p.v.id) + '/comments',
      { page: p.loaded || 0, limit: 40 },
      p.ctrl.signal,
    )
    p.loaded = (p.loaded || 0) + 1
    p.comments.push(...row.results)
    p.lines.push(...row.results.slice(0, 80))
    p.more = p.comments.length < row.count
    p.fault = ''
  } catch (e) {
    p.fault = e.message
  } finally {
    p.loading = false
  }
}
function fly() {
  const p = playing
  if (!p.lines.length || p.next > performance.now() || video.paused) return
  p.next = performance.now() + ((opt.danTime * 1000) / opt.danRows) * 0.48
  const row = p.lines.shift()
  const el = document.createElement('span')
  el.textContent = row.body
  el.style.cssText = `font-size:${+opt.danSize}px;opacity:${opt.opacity / 100};top:${(p.lane || 0) * (opt.danSize + 7) + 50}px;animation-duration:${+opt.danTime}s`
  p.lane = ((p.lane || 0) + 1) % opt.danRows
  $('#dan').append(el)
  el.onanimationend = () => el.remove()
  if (opt.translateDan)
    translate(row.body)
      .then((v) => (el.textContent = v))
      .catch(() => {})
}
const textBody = (body) =>
  `<div class="body"><p>${E(body)}</p>${body ? button('translate', 'Languages', '翻译', '', 'tiny') : ''}</div>`
const comment = (c) =>
  `<article class="comment">${byline(api.author(c.user || {}))}${textBody(c.body)}<div class="line"><small>${date(c.createdAt)}</small>${button('reply', '', '回复', c.id)}${c.numReplies ? button('replies', 'ChevronDown', '回复 ' + c.numReplies, c.id) : ''}</div><div class="children"></div></article>`
async function convert(btn) {
  const p = $('p', btn.parentElement)
  if (btn.dataset.original) {
    p.textContent = btn.dataset.original
    btn.dataset.original = ''
    btn.textContent = t('翻译')
    return
  }
  btn.disabled = true
  try {
    const original = p.textContent
    const target = await translate(original)
    if (!target || original === target) {
      btn.hidden = true
      return
    }
    btn.dataset.original = original
    p.textContent = target
    btn.textContent = t('查看原文')
  } catch (e) {
    btn.textContent = t('翻译失败，点击重试')
    btn.title = e.message
  } finally {
    btn.disabled = false
  }
}
async function autoTranslate(root) {
  if (!opt.translate) return
  for (const el of $$('[data-act="translate"]', root)) {
    if (!el.isConnected || panel.hidden) return
    if (!el.dataset.original) await convert(el)
  }
}
const check = (key, title) =>
  `<label class="row">${t(title)}<input type="checkbox" data-option="${key}" ${opt[key] ? 'checked' : ''}></label>`
const select = (key, title, vals) =>
  `<label class="row">${t(title)}<select data-option="${key}">${options(vals, opt[key])}</select></label>`
async function showPanel(kind = 'comments', focus = false) {
  const p = playing
  if (!p) return
  const v = p.v
  panelMode = kind
  panel.hidden = false
  panel.innerHTML = `<div class="row">${tabs(
    [
      ['intro', '简介'],
      ['comments', '评论'],
      ['dan', '弹幕'],
    ],
    kind,
    'panel',
  )}${ico('closePanel', 'X', '关闭')}</div><div class="scroll"></div>`
  const body = $('.scroll', panel)
  if (kind === 'intro') {
    body.innerHTML = `<h2>${E(v.title)}</h2><small>${E(v.author)} · ${date(v.createdAt)} · ${num(v.views)} ${t('播放')}</small>
    <div class="line wrap">${v.tags.map((tag) => button('tag', '', '#' + tag, tag, 'soft')).join('')}</div>${textBody(v.description)}`
  } else {
    if (kind === 'dan')
      body.innerHTML =
        check('danmaku', '开启弹幕') +
        check('translateDan', '翻译弹幕') +
        select('danRows', '行数', [2, 3, 5, 8]) +
        select('danTime', '显示时长', [5, 7, 9, 12]) +
        select('danSize', '字号', [14, 18, 22, 26]) +
        select('opacity', '不透明度', [40, 60, 85, 100])
    panel.insertAdjacentHTML(
      'beforeend',
      `<form id="reply"><input maxlength="2000" placeholder="${t(kind === 'dan' ? '发送弹幕评论' : '写评论')}" name="body" value="${E(s.drafts[v.id])}" required><button aria-label="${t('发送')}">${I('Send')}</button></form>`,
    )
    if (focus) $('#reply input').focus()
    if (kind === 'dan') return
    body.innerHTML = busy()
    await comments(p)
    while (p.loading && p === playing) await new Promise((r) => setTimeout(r, 80))
    if (!body.isConnected) return
    body.innerHTML =
      p.comments.map(comment).join('') +
      (p.fault
        ? empty(p.fault, button('moreComments', 'RefreshCw', '重试'))
        : p.more
          ? button('moreComments', 'ChevronDown', '加载更多')
          : !p.comments.length
            ? empty('暂无评论')
            : '')
  }
  autoTranslate(body)
}
function interests(kind = 'manual') {
  const weights = rank.interests(s)
  const entries =
    kind === 'manual'
      ? Object.entries(s.manual)
      : kind === 'auto'
        ? Object.entries(weights)
            .filter(([tag]) => !s.blocked.includes(tag))
            .sort((a, b) => b[1] - a[1])
        : []
  const row = (tag, desc, action) => button(action, '', tag + '  ' + desc, tag, 'soft')
  dialog(
    '兴趣管理',
    tabs(
      [
        ['manual', '手动兴趣'],
        ['auto', '系统兴趣'],
        ['blocked', '已屏蔽'],
      ],
      kind,
      'interests',
    ) +
      (kind === 'manual'
        ? `<form id="interest" class="stack"><input name="tag" maxlength="100" placeholder="${t('输入标签')}" required>
      <div class="line wrap"><button class="primary" value="1">${t('感兴趣')}</button><button value="-1">${t('不感兴趣')}</button><button value="0">${t('屏蔽该标签')}</button></div></form>`
        : '') +
      `<div class="line wrap">${entries.map(([tag, w]) => row(tag, kind === 'manual' ? t(w > 0 ? '感兴趣' : '不感兴趣') : w.toFixed(2) + ' · ' + (s.multipliers[tag] ?? 1) * 100 + '%', 'edit' + kind)).join('')}
    ${
      kind === 'blocked'
        ? [
            ['blocked', '标签'],
            ['names', '作者'],
            ['authors', 'ID'],
          ]
            .flatMap(([k, n]) => s[k].map((v) => button('unmute', 'X', n + ' · ' + v, k + ':' + v, 'soft')))
            .join('')
        : ''
    }</div>`,
  )
}
function mute(tag) {
  tag = rank.canonical(tag)
  if (tag && !s.blocked.includes(tag)) s.blocked.push(tag)
  delete s.manual[tag]
  save()
}
function adjust(tag, auto) {
  dialog(
    '#' + tag,
    `<div class="stack">${(auto
      ? [
          [0, '忽略系统判断'],
          [0.25, '25%'],
          [0.5, '50%'],
          [1, '100%'],
          [1.5, '150%'],
        ]
      : [
          [1, '感兴趣'],
          [-1, '不感兴趣'],
          [0, '移除主动偏好'],
        ]
    )
      .map(([n, title]) => button(auto ? 'weight' : 'manual', '', title, n + ':' + tag))
      .join('')}${button('mute', 'X', '屏蔽该标签', tag)}</div>`,
  )
}
function dislike() {
  const v = current()
  dialog(
    '不感兴趣',
    `<div class="stack">${button('hideVideo', 'X', '不感兴趣')}${button('hideAuthor', 'UserRound', '屏蔽作者', v.authorId)}<div class="line wrap">${v.tags.map((tag) => button('hideTag', 'X', '#' + tag, tag)).join('')}</div></div>`,
  )
}
function moreVideo() {
  const v = current()
  dialog(
    '更多',
    `<div class="stack">${button('panel', 'Info', '简介', 'intro')}${button('why', 'Radio', '为什么推荐给我')}${button('dislike', 'X', '不感兴趣')}
   ${button('folders', 'Star', '收藏夹') + button('download', 'Download', '下载') + out(link(v.id), '官网播放')}
   ${button('settings', 'Settings', '设置')}</div>`,
  )
}
async function folders(v) {
  if (!auth()) return
  folderVideo = v
  dialog('收藏夹', busy())
  const rows = await api.all('playlists', { user: user.id })
  const selected = new Set(v ? (await members(v)).filter((r) => r.added).map((r) => r.id) : [])
  if (!sheet.open) return
  folderRows = rows
  dialog(
    '收藏夹',
    `<form id="newFolder" class="line"><input required name="title" maxlength="100" placeholder="${t('新建收藏夹')}"><button>${I('Plus')}</button></form>
  <div class="stack">${rows.map((f) => `<div class="row">${button(v ? 'membership' : 'folder', selected.has(f.id) ? 'Check' : 'ListVideo', f.title, f.id, selected.has(f.id) ? 'active' : '')}${v ? '' : ico('renameFolder', 'SquarePen', '重命名', f.id) + ico('deleteFolder', 'Trash2', '删除', f.id)}</div>`).join('')}</div>`,
  )
}
function settings() {
  dialog(
    '设置',
    `<div class="stack">
    ${select('lang', '语言', [
      ['zh-CN', '简体中文'],
      ['en', 'English'],
      ['ja', '日本語'],
      ['ko', '한국어'],
    ])}
    ${check('auto', '自动播放下一条')}${check('tap', '点一下画面暂停播放')}${check('skip', '刷新推荐时排除已看视频')}
    ${check('pip', '切到后台自动进入画中画')}${select('delay', '快进 / 后退（秒）', [5, 10, 15, 30, 60])}
    ${select('classics', '经典穿插间隔', [0, 6, 12, 18, 24, 36])}
    ${check('translate', '自动翻译')}${check('danmaku', '开启弹幕')}
    ${button('translator', 'Languages', '翻译服务')}${button('interests', 'SlidersHorizontal', '兴趣管理')}
    ${button('connect', 'Wifi', '网络设置')}${button('keys', 'Keyboard', '操作指南')}
    ${button('backup', 'Download', '导出数据')}${button('restore', 'Upload', '导入数据')}${button('diagnostics', 'Info', '诊断信息')}
    ${out(repo, 'GitHub')}${out(repo + '/releases/latest', '下载 Android 版')}</div>`,
  )
}
function translator() {
  dialog(
    '翻译服务',
    `<form id="translator" class="stack">
    <select name="provider">${options(
      [
        ['google', 'Google'],
        ['deepl', 'DeepL'],
        ['azure', 'Microsoft Azure'],
        ['libre', 'LibreTranslate'],
        ['ai', 'OpenAI API'],
        ['custom', '自定义接口'],
      ],
      opt.provider,
    )}</select>
    <input name="endpoint" type="url" placeholder="https://… / {text} / {target}" value="${E(opt.endpoint)}">
    <input name="model" placeholder="Model" value="${E(opt.model)}"><input name="region" placeholder="Azure Region" value="${E(opt.region)}">
    <input name="token" type="password" autocomplete="off" placeholder="API Key" value="${E(sessionStorage.getItem('iflow.key'))}">
    <small>${t('目标语言跟随界面。密钥仅在此标签页中使用。请仅填写可信服务地址。')}</small><button class="primary">${t('保存')}</button></form>`,
  )
}
function uploadForm() {
  if (!auth()) return
  dialog(
    '上传',
    pendingUpload
      ? `<p id="uploadState">${E(pendingUpload.status)}</p>${button('cancelUpload', 'X', '取消')}`
      : `<form id="upload" class="stack">
    <input type="file" accept="video/mp4" name="file" required><input name="title" placeholder="${t('标题')}" required maxlength="180">
    <textarea name="body" placeholder="${t('简介')}" maxlength="50000"></textarea>
    <input name="tags" placeholder="${t('标签（用逗号分隔）')}" required>
    <select name="rating">${options([
      ['general', 'General'],
      ['ecchi', 'Ecchi'],
    ])}</select>
    <label><input type="checkbox" name="private"> ${t('仅限好友')}</label>
    <label><input type="checkbox" name="unlisted"> ${t('不公开列出')}</label>
    <label><input type="checkbox" required> ${out('https://www.iwara.tv/rules', '我已阅读并同意 Iwara 规则')}</label>
    <button class="primary">${t('上传')}</button></form>` +
          s.uploads.map((v) => `<p>${E(v.title)} · ${date(v.at)}</p>`).join(''),
  )
}
function downloadBlob(blob, name) {
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = name
  a.click()
  setTimeout(() => URL.revokeObjectURL(a.href), 60000)
}
async function download() {
  const v = current(),
    src = playing.choices?.[playing.quality]
  if (!src) return
  dialog('下载', `<div class="stack">${out(src.download, '在浏览器中下载')}</div>`)
}
async function share(url, title) {
  if (navigator.share) return navigator.share({ url, title })
  await navigator.clipboard.writeText(url)
  toast('链接已复制')
}
function showSearch() {
  dialog(
    '搜索',
    `<form id="search" class="line"><input name="term" maxlength="180" placeholder="${t('搜索视频、标签或作者')}" required><button>${I('Search')}</button></form><div class="line wrap">${s.searches.map((v) => button('term', 'History', v, v)).join('')}</div>`,
  )
  $('#search input').focus()
}

const actions = {
  nav: (key) => go(key),
  close: () => sheet.close(),
  login: loginBox,
  connect: connection,
  settings,
  translator,
  upload: uploadForm,
  mine,
  find: showSearch,
  term: (v) => search(v),
  tag: (v) => search(v, 'tags'),
  interest: () => interests(),
  interests: (k) => interests(k || 'manual'),
  logout: () => {
    api.logout()
    sessionStorage.removeItem('iflow.key')
    location.reload()
  },
  online: () => go('home'),
  refresh,
  more: loadMore,
  discover: (v) => {
    opt.discover = v
    saveOptions()
    refresh()
  },
  kind: (k) => {
    page.kind = k
    refresh()
  },
  literal: () => {
    page.literal = !page.literal
    refresh()
  },
  order: () => {
    page.asc = !page.asc
    sortSearch()
    draw()
  },
  author: (id) => {
    const u = people.get(id)
    if (!u?.id) return
    const v = current()
    if (v?.authorId === id) log(v, 'author_visit', 0.3)
    go('author', { title: '作者主页', u })
  },
  relations: (relation) =>
    go('relations', { title: relation === 'following' ? '全部关注' : '我的粉丝', relation }),
  followUser: (id) =>
    guard(async () => {
      const u = people.get(id)
      if (!u) return
      const v = current()
      await follow(u, !u.following, v?.authorId === id ? v : null)
    }),
  friend: async (id) => {
    if (!auth()) return
    const u = page.u,
      path = 'user/' + api.segment(id) + '/friends'
    const status = (await api.get(path + '/status')).status
    const enable = !u.friend && (!status || status === 'none')
    if (!enable && !confirm(t('确认取消好友关系或申请？'))) return
    await api.write(path, enable)
    u.friend = false
    u.pending = enable
    draw()
  },
  shareUser: (id) =>
    share('https://www.iwara.tv/profile/' + api.segment(people.get(id).username), people.get(id).name),
  likeCard: (i) => guard(() => like(page.items[i])),
  post: (i) => {
    play(+i)
    showPanel('comments')
  },
  send: (i) => share(link(page.items[i].id), page.items[i].title),
  play: (i) => {
    sheet.close()
    play(+i)
  },
  resume: async (i) => {
    await go('history')
    play(+i)
  },
  retry: () => {
    resolved.delete(current().id)
    play(playing.i)
  },
  toggle,
  prev: () => step(-1),
  next: () => step(1),
  back: () => history.back(),
  queue: () => dialog('播放列表', $('.qscroll').outerHTML),
  jump: (n) => {
    if (+n < 0) playing.rewind = true
    video.currentTime = Math.max(0, video.currentTime + Number(n))
  },
  sound: () => {
    video.muted = opt.mute = !video.muted
    saveOptions()
    controls()
  },
  pip: async () => {
    panel.hidden = true
    if (document.pictureInPictureElement) await document.exitPictureInPicture()
    else await video.requestPictureInPicture()
  },
  full: async () => {
    if (document.fullscreenElement) await document.exitFullscreen()
    else if (viewer.classList.contains('full')) viewer.classList.remove('full')
    else {
      viewer.classList.add('full')
      if (viewer.requestFullscreen) await viewer.requestFullscreen().catch(() => {})
    }
    controls()
  },
  like: () =>
    guard(async () => {
      const v = current()
      await like(v)
      if (v.liked) burst('Heart')
    }),
  favorite: () =>
    guard(async () => {
      const v = current()
      await favorite(v)
      if (saved(v)) burst('Star')
    }),
  share: () => share(link(current().id), current().title),
  moreVideo,
  dislike,
  download,
  why: () =>
    dialog(
      '为什么推荐给我',
      `<p>${E(t(current().reason || '来自当前列表'))}</p><p>${E(rank.explain(current().id))}</p>`,
    ),
  hideAuthor: () => {
    const v = current()
    if (v.authorId) s.authors.push(v.authorId)
    if (v.author) s.names.push(v.author.toLowerCase())
    hide()
  },
  hideTag: (tag) => {
    mute(tag)
    hide()
  },
  hideVideo: () => {
    log(current(), 'dislike_video', -6)
    hide()
  },
  editmanual: (v) => adjust(v, false),
  editauto: (v) => adjust(v, true),
  mute: (tag) => {
    mute(tag)
    interests('blocked')
  },
  unmute: (value) => {
    const [k, ...rest] = value.split(':')
    s[k] = s[k].filter((item) => item !== rest.join(':'))
    save()
    interests('blocked')
  },
  weight: (v) => updateTag(v, true),
  manual: (v) => updateTag(v, false),
  panel: (k) => {
    sheet.close()
    replyTo = null
    showPanel(k || 'comments')
  },
  closePanel: () => {
    panel.hidden = true
    replyTo = null
  },
  danmaku: () => {
    opt.danmaku = !opt.danmaku
    saveOptions()
    if (opt.danmaku) comments(playing)
    else $('#dan').replaceChildren()
    controls()
  },
  translate: (v, b) => convert(b),
  reply: (id) => {
    if (auth()) {
      replyTo = id
      $('#reply input').placeholder = t('回复') + ' · ' + id
      $('#reply input').focus()
    }
  },
  replies: async (id, btn) => {
    const box = $('.children', btn.closest('article'))
    if (box.innerHTML) {
      box.innerHTML = ''
      return
    }
    const rows = await api.all('video/' + api.segment(current().id) + '/comments', { parent: id })
    box.innerHTML = rows.map(comment).join('')
    autoTranslate(box)
  },
  moreComments: async () => {
    const p = playing
    await comments(p, true)
    if (p === playing) showPanel('comments')
  },
  folders: () => folders(current()),
  folder: (id) => go('folder', { folder: id, title: folderRows.find((f) => f.id === id).title }),
  membership: (id, btn) =>
    guard(async () => {
      const added = !btn.classList.contains('active')
      await inFolder(folderVideo, id, added)
      if (added) await favorite(folderVideo, true)
      await folders(folderVideo)
    }),
  deleteFolder: async (id) => {
    if (confirm(t('确定删除收藏夹？'))) {
      await api.write('playlist/' + api.segment(id), false)
      folders()
    }
  },
  renameFolder: async (id) => {
    const title = prompt(t('重命名'), folderRows.find((f) => f.id === id).title)?.trim()
    if (title) {
      await api.write('playlist/' + api.segment(id), 'PUT', { title })
      await folders()
    }
  },
  clearHistory: () => {
    if (confirm(t('确认清空浏览历史？'))) {
      s.history = []
      s.seen = []
      save()
      refresh()
    }
  },
  restore: () => $('#restore').click(),
  backup: () =>
    downloadBlob(
      new Blob([JSON.stringify({ format: 'iflow-web-1', data: { ...s, cache: [], drafts: {} } })], {
        type: 'application/json',
      }),
      'IwaraFlow-Web.json',
    ),
  diagnostics: () =>
    dialog(
      '诊断信息',
      `<p>${navigator.onLine ? 'Online' : 'Offline'} · ${api.helper() ? 'Bridge' : 'Direct'}</p>
    <p>${t('播放')} ${s.shown.length} · ${t('兴趣管理')} ${s.events.length}</p><p>${E(page.error)}</p>`,
    ),
  keys: () =>
    dialog(
      '操作指南',
      `<p>${t('上下滑动或滚轮切换视频，左右滑动调进度。按住画面上方可减少推荐，中间按住 1.5 秒三连，下方按住以 2 倍速播放。')}</p>
  <p>Space · ${t('播放 / 暂停')}<br>↑ ↓ · ${t('切换视频')}<br>← → · ±${opt.delay}s<br>F · ${t('全屏')}<br>M · ${t('声音')}<br>/ · ${t('搜索')}</p>`,
    ),
  cancelUpload: () => {
    pendingUpload?.abort()
    sheet.close()
  },
}
function hide() {
  sheet.close()
  save()
  if (page.key === 'home') {
    page.items.splice(playing.i + 1, Infinity, ...reorder(page.items.slice(playing.i + 1)))
    queue()
  }
  step(1)
}
function updateTag(v, auto) {
  const [x, ...parts] = v.split(':'),
    tag = parts.join(':')
  if (auto) s.multipliers[tag] = +x
  else if (+x) s.manual[tag] = +x
  else delete s.manual[tag]
  save()
  interests(auto ? 'auto' : 'manual')
}
document.addEventListener('click', (e) => {
  const b = e.target.closest('[data-act]')
  if (!b) {
    if (e.target === sheet && e.clientX < sheet.getBoundingClientRect().left) sheet.close()
    return
  }
  if (ignoreClick && viewer.contains(b)) {
    ignoreClick = false
    return
  }
  Promise.resolve()
    .then(() => actions[b.dataset.act](b.dataset.val, b))
    .catch(fail)
})
const tags = (raw) => [
  ...new Set(
    raw
      .split(/[,，\n]/)
      .map((v) => v.trim().replace(/^#/, ''))
      .filter(Boolean),
  ),
]
document.addEventListener('submit', async (e) => {
  e.preventDefault()
  const form = e.target
  const fields = Object.fromEntries(new FormData(form))
  if (e.submitter) e.submitter.disabled = true
  try {
    switch (form.id) {
      case 'find':
      case 'search':
        search(fields.term)
        break
      case 'login':
        await api.login(fields.email, fields.password)
        location.reload()
        break
      case 'interest': {
        const tag = rank.canonical(fields.tag)
        if (!tag || ['__proto__', 'constructor', 'prototype'].includes(tag)) throw Error('无效标签')
        const n = +e.submitter.value
        if (!n) {
          mute(tag)
          interests('blocked')
        } else {
          s.blocked = s.blocked.filter((t) => t !== tag)
          s.manual[tag] = n
          save()
          interests()
        }
        break
      }
      case 'translator': {
        const { token, ...prefs } = fields
        sessionStorage.setItem('iflow.key', token)
        Object.assign(opt, prefs)
        saveOptions()
        settings()
        break
      }
      case 'quick': {
        if (!auth()) return
        const p = playing,
          v = p.v
        const raw = await api.write('video/' + api.segment(v.id) + '/comments', true, { body: fields.body })
        if (p !== playing) return
        const c = { body: fields.body, user, ...raw }
        p.lines.unshift(c)
        if (p.loaded) p.comments.unshift(c)
        v.comments++
        delete s.drafts[v.id]
        form.reset()
        react(v, 'comment', 1.5)
        toast('已发送')
        break
      }
      case 'reply': {
        if (!auth()) return
        const p = playing,
          v = p.v
        const raw = await api.write('video/' + api.segment(v.id) + '/comments', true, {
          body: fields.body,
          parentId: replyTo || undefined,
        })
        delete s.drafts[v.id]
        if (p !== playing) return
        const c = { body: fields.body, user, ...raw }
        if (!replyTo) p.comments.unshift(c)
        else ((p.loaded = 0), (p.comments = []))
        p.lines.unshift(c)
        replyTo = null
        v.comments++
        react(v, 'comment', 1.5)
        await showPanel(panelMode)
        break
      }
      case 'newFolder':
        await api.write('playlists', true, { title: fields.title.trim() })
        await folders(folderVideo)
        break
      case 'upload': {
        const payload = {
          title: fields.title.trim(),
          body: fields.body,
          rating: fields.rating,
          tags: tags(fields.tags).map((id) => ({ id })),
          private: !!fields.private,
          unlisted: !!fields.unlisted,
          rulesAgreement: true,
        }
        if (!payload.tags.length || !payload.title) throw Error('请填写标题和标签')
        const ctrl = (pendingUpload = new AbortController())
        ctrl.status = '上传中…'
        uploadForm()
        try {
          const result = await api.upload(
            fields.file,
            payload,
            (msg) => {
              ctrl.status = msg
              if ($('#uploadState')) $('#uploadState').textContent = msg
            },
            ctrl.signal,
          )
          s.uploads.unshift({ title: payload.title, id: result.id, at: Date.now() })
          save()
          toast('已上传')
        } finally {
          pendingUpload = null
          if ($('#uploadState')) sheet.close()
        }
        break
      }
    }
  } catch (e) {
    if (sheet.open) {
      $('.form-error', sheet)?.remove()
      sheet.insertAdjacentHTML('beforeend', `<p class="form-error">${E(e.message)}</p>`)
    } else fail(e)
  } finally {
    if (e.submitter) e.submitter.disabled = false
  }
})
document.oninput = (e) => {
  if (e.target.id === 'seek') {
    if (e.target.valueAsNumber < video.currentTime) playing.rewind = true
    video.currentTime = e.target.valueAsNumber
    progress()
  }
  if (e.target.closest('#reply,#quick') && current()) s.drafts[current().id] = e.target.value
}
document.onchange = async (e) => {
  const el = e.target,
    k = el.dataset.option
  try {
    if (k) {
      opt[k] = el.type === 'checkbox' ? el.checked : typeof opt[k] === 'number' ? Number(el.value) : el.value
      saveOptions()
      if (k === 'lang') {
        shell()
        if (playing) {
          controls()
          queue()
        } else draw()
        settings()
      }
      if (k === 'danmaku' && playing) {
        if (opt.danmaku) comments(playing)
        else $('#dan').replaceChildren()
        controls()
      }
    }
    if (el.id === 'sort') {
      page.sort = el.value
      refresh()
    }
    if (el.id === 'rate') {
      video.playbackRate = opt.rate = Number(el.value)
      saveOptions()
    }
    if (el.id === 'quality') {
      opt.quality = el.value
      saveOptions()
      setSource(el.selectedIndex, video.currentTime)
    }
    if (el.id === 'restore' && el.files[0] && confirm(t('用备份覆盖此账号的浏览数据？'))) {
      await restore(JSON.parse(await el.files[0].text()))
      location.reload()
    }
  } catch (e) {
    fail(e)
  }
}
document.onkeydown = (e) => {
  if (sheet.open || e.target.matches('input,textarea,select,[contenteditable]')) return
  if (e.key === '/') {
    e.preventDefault()
    if ($('#find').offsetWidth) $('#find input').focus()
    else showSearch()
    return
  }
  if (!playing) return
  const key = e.key.toLowerCase()
  const fn = {
    arrowup: actions.prev,
    arrowdown: actions.next,
    arrowleft: () => actions.jump(-opt.delay),
    arrowright: () => actions.jump(opt.delay),
    ' ': toggle,
    m: actions.sound,
    f: actions.full,
    escape: () => {
      if (!panel.hidden) panel.hidden = true
      else if (viewer.classList.contains('full')) actions.full()
      else if (page.key !== 'home') history.back()
    },
  }[key]
  if (fn) {
    e.preventDefault()
    fn()
  }
}
document.onfullscreenchange = () => {
  viewer.classList.toggle('full', !!document.fullscreenElement)
  controls()
}
window.onpopstate = (e) => {
  sheet.close()
  if (!panel.hidden) panel.hidden = true
  const old = pages.get(e.state?.uid)
  if (!old) return go('home', {}, false)
  leavePlayer()
  request.abort()
  request = new AbortController()
  page = old
  page.busy = false
  shell()
  draw()
  if ((page.key === 'home' || e.state.watch) && page.items.length) play(page.index || 0, true)
  else {
    window.scrollTo(0, page.y || 0)
    if (!page.items.length && page.more) loadMore()
  }
}
window.ononline = () => {
  if (playing?.error) actions.retry()
  else if (page.error) refresh()
}
window.onpagehide = () => {
  if (playing?.frame && !playing.error) {
    tick()
    mark(current(), video.currentTime)
    save()
  }
}
let pull
main.addEventListener(
  'touchstart',
  (e) => {
    pull = scrollY === 0 ? e.touches[0].clientY : null
  },
  { passive: true },
)
main.addEventListener('touchend', (e) => {
  if (pull != null && e.changedTouches[0].clientY - pull > 95 && !page.busy) refresh()
})
async function boot() {
  await init()
  const direct = new URL(location.href).searchParams.get('video')
  if (direct && /^[\w-]+$/.test(direct)) {
    go('shared', { title: '分享', more: false }, false)
    main.innerHTML = busy()
    const v = api.item(await api.get('video/' + direct))
    page.items = [v]
    play(0, true)
  } else go('home', {}, false)
  if (user) sync().catch(fail)
  if ('serviceWorker' in navigator) navigator.serviceWorker.register('./sw.js').catch(() => {})
}
boot().catch((e) => {
  shell()
  main.innerHTML = welcome(e.message)
})
