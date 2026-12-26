// ==UserScript==
// @name         IwaraFlow · 网页连接助手
// @version      1.0.0
// @description  Allow the IwaraFlow Pages app to request Iwara JSON in your browser.
// @match        https://ling-la.github.io/IwaraFlow/*
// @connect      iwara.tv
// @grant        GM_xmlhttpRequest
// @run-at       document-start
// ==/UserScript==
;(() => {
  'use strict'
  const allowed = () =>
    window.top === window &&
    location.origin === 'https://ling-la.github.io' &&
    /^\/IwaraFlow\/(index\.html)?$/.test(location.pathname)
  if (!allowed()) return
  const ready = () => {
    document.documentElement.dataset.iwaraFlowBridge = '1'
  }
  if (document.documentElement) ready()
  else document.addEventListener('DOMContentLoaded', ready, { once: true })
  const active = new Map()
  window.addEventListener('message', (e) => {
    if (allowed() && e.source === window && e.origin === location.origin && e.data?.type === 'iwara:cancel') {
      active.get(e.data.id)?.abort()
      active.delete(e.data.id)
      return
    }
    if (!allowed() || e.source !== window || e.origin !== location.origin || e.data?.type !== 'iwara:request')
      return
    const { url, id, options, timeout } = e.data
    const target = new URL(url)
    const api = target.hostname === 'apiq.iwara.tv'
    if (target.protocol !== 'https:' || target.port || target.username || target.password) return
    const upload =
      target.hostname === 'files.iwara.tv' &&
      target.pathname === '/upload/video' &&
      options.method === 'POST' &&
      options.upload
    if (!api && !upload && (!target.hostname.endsWith('.iwara.tv') || options.method !== 'GET')) return
    if (!['GET', 'POST', 'DELETE', 'PUT'].includes(options.method)) return
    const headers = { Accept: 'application/json', 'X-Site': 'www.iwara.tv' }
    for (const h of ['Content-Type', 'Authorization', 'X-Version']) {
      if (options.headers[h] && (api || upload || h === 'X-Version')) headers[h] = options.headers[h]
    }
    const reply = (status = 0, text = '') => {
      active.delete(id)
      window.postMessage({ type: 'iwara:response', id, status, text }, location.origin)
    }
    let data = options.body
    if (upload) {
      data = new FormData()
      data.append('file', options.upload, options.upload.name)
    }
    active.set(
      id,
      GM_xmlhttpRequest({
        method: options.method,
        url,
        headers,
        data,
        anonymous: true,
        timeout: Math.min(upload ? 1800000 : 20000, timeout),
        redirect: 'error',
        onload: (r) => reply(r.status, r.responseText),
        onerror: () => reply(),
        ontimeout: () => reply(),
      }),
    )
  })
})()
