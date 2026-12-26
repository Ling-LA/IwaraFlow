// End-to-end checks with neutral Android test movies. No live requests or accounts.
import { chromium } from 'playwright'
import { mkdirSync, readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import assert from 'node:assert/strict'
const base = process.argv[2] || 'http://127.0.0.1:4478/'
const out = 'output/playwright/'
mkdirSync(out, { recursive: true })
const clip = resolve('../app/src/androidTest/assets/browse-landscape-fixture.mp4')
const movie = readFileSync(clip)
const browser = await chromium.launch(process.env.CHANNEL ? { channel: process.env.CHANNEL } : {})
try {
  for (const [width, height] of [
    [1440, 900],
    [390, 844],
  ]) {
    const ctx = await browser.newContext({
      viewport: { width, height },
      serviceWorkers: 'block',
      isMobile: width < 500,
      hasTouch: width < 500,
    })
    const page = await ctx.newPage()
    page.setDefaultTimeout(7000)
    const errors = [],
      writes = []
    const v = (i) => ({
      id: 'v' + i,
      title: '星海漫游 · 第 ' + (i + 1) + ' 集',
      user: { id: 'p' + i, name: '天文台 ' + (i + 1), username: 'sky' + i },
      createdAt: new Date().toISOString(),
      numLikes: 128,
      numComments: 6,
      numViews: 12000,
      file: { id: 'v' + i, duration: 10 },
      tags: [{ id: 'Sky' }, { id: '星空' }],
      fileUrl: 'https://files.iwara.tv/file/v' + i + '?expires=1800000000',
    })
    const videos = Array.from({ length: 36 }, (_, i) => v(i))
    page.on('pageerror', (e) => {
      errors.push(e.message)
      console.log(e.stack.slice(0, 450))
    })
    await page.route('**/*', async (route) => {
      const req = route.request(),
        url = new URL(req.url()),
        path = url.pathname
      if (url.origin === new URL(base).origin) return route.continue()
      if (!url.hostname.endsWith('.iwara.tv')) return route.abort()
      if (req.method() !== 'GET') writes.push([req.method(), path])
      if (url.hostname === 'i.iwara.tv')
        return route.fulfill({ path: 'dist/coast.svg', contentType: 'image/svg+xml' })
      if (path === '/clip.mp4') return route.fulfill({ body: movie, contentType: 'video/mp4' })
      let json = { results: [], count: 0 }
      if (path === '/videos') json = { results: videos, count: 36 }
      if (path === '/user/login') json = { token: 'test' }
      if (path === '/user/token') json = { accessToken: 'test' }
      if (path === '/user') json = { user: { id: 'test', name: 'Test' } }
      if (path.startsWith('/video/') && path.split('/').length === 3)
        json = videos.find((v) => v.id === path.split('/')[2])
      if (path.startsWith('/file/'))
        json = [{ name: 'Source', src: { view: 'https://files.iwara.tv/clip.mp4' } }]
      if (path.endsWith('/comments'))
        json = { results: [{ id: 'c', body: '123', user: v(2).user }], count: 1 }
      return route.fulfill({ json, headers: { 'access-control-allow-origin': '*' } })
    })
    const btn = (a, root = '') => page.locator(root + ' [data-act="' + a + '"]:visible').first()
    const nav = (k) =>
      page
        .locator('[data-act=nav][data-val=' + k + ']:visible')
        .first()
        .click()
    const checkSize = async () =>
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1))
    await page.goto(base)
    await page.waitForSelector('#viewer:visible')
    await page.waitForFunction(() => document.querySelector('video').readyState >= 2)
    await page.locator('video').evaluate((v) => v.pause())
    await checkSize()
    assert.equal(await page.locator('#files').count(), 0)
    await page.screenshot({ path: out + 'player' + width + '.png' })
    await btn('favorite', width > 800 ? '#under' : '#actions').click()
    await page.waitForSelector('.gold:visible')
    await btn('panel', width > 800 ? '.reactions' : '#actions').click()
    await page.waitForSelector('.comment')
    await btn('closePanel').click()
    await nav('discover')
    await page.waitForSelector('.grid .card')
    const positions = await page
      .locator('.tabs button')
      .evaluateAll((els) => els.map((t) => [t.textContent, t.offsetLeft + t.offsetWidth / 2]))
    assert.equal(positions[0][0], '最新')
    assert.equal(positions[1][0], '人气')
    assert.ok(Math.abs(positions[0][1] + positions[1][1] - width) < 3)
    await page.locator('.tabs button').first().click()
    await checkSize()
    await page.locator('.card').first().click()
    await btn('back').click()
    await page.waitForSelector('.grid .card')
    assert.equal(await page.locator('#files,[data-val=files],[data-act=local]').count(), 0)
    await nav('home')
    await page.waitForSelector('#viewer:visible')
    if (width > 800) {
      await btn('settings').click()
      await btn('interests', '#sheet').click()
      await page.locator('#interest input').fill('Nature')
      await page.locator('#interest button').first().click()
      await btn('editmanual').click()
      await btn('mute').click()
      await page.waitForSelector('[data-act=unmute]')
      await btn('unmute').click()
      await btn('close').click()
      await btn('login').click()
      await page.fill('#login input[name=email]', 'test@example.com')
      await page.fill('#login input[name=password]', 'test')
      await page.locator('#login button.primary').click()
      await page.waitForSelector('.account')
      await page.waitForSelector('.reactions')
      await page.locator('video').evaluate((v) => v.pause())
      const heart = btn('like', '#under')
      await heart.hover()
      await page.mouse.down()
      await page.waitForSelector('.burst')
      await page.mouse.up()
      assert.ok(writes.some(([m, p]) => m === 'POST' && p.endsWith('/followers')))
      assert.ok(writes.some(([m, p]) => m === 'POST' && p.endsWith('/like')))
      assert.ok(!writes.some(([m]) => m === 'DELETE'))
    }
    assert.deepEqual(errors, [])
    console.log(width + '×' + height + ' OK')
    await ctx.close()
  }
  // Install the exact optional script on its permitted path with a local GM API double.
  const ctx = await browser.newContext({ serviceWorkers: 'block' })
  const p = await ctx.newPage()
  p.setDefaultTimeout(8000)
  const site = 'https://ling-la.github.io/IwaraFlow/'
  await p.route('**/*', (route) => {
    const url = route.request().url()
    if (!url.startsWith(site)) return route.abort()
    const file = url.slice(site.length) || 'index.html'
    return route.fulfill({ path: resolve('dist', file) })
  })
  await p.addInitScript({
    content: `
  window.GM_xmlhttpRequest = options=>{
    const u=new URL(options.url)
    if(!u.hostname.endsWith('.iwara.tv'))throw Error('bad origin')
    const video={id:'a',title:'Bridge test',createdAt:new Date().toISOString(),user:{id:'alice',name:'A'},fileUrl:'https://files.iwara.tv/test?expires=300'}
    const reply=u.pathname==='/videos'?{results:[video],count:1}:u.pathname==='/video/a'?video:[{name:'Source',src:{view:'https://files.iwara.tv/clip.mp4'}}]
    setTimeout(()=>options.onload({status:200,responseText:JSON.stringify(reply)}),0)
    return {abort(){}}
  }
  ${readFileSync('dist/iwara-flow.user.js', 'utf8')}
`,
  })
  await p.goto(site)
  await p.waitForSelector('#videoTitle h1')
  assert.equal(await p.locator('#videoTitle h1').textContent(), 'Bridge test')
  console.log('Pages userscript bridge OK')
  await ctx.close()
} finally {
  await browser.close()
}
