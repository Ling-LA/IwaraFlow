import { test } from 'node:test'
import assert from 'node:assert/strict'
import * as r from '../build/js/ranking.mjs'
import { item, trusted } from '../src/api.js'

const state = () => ({
  shown: [],
  events: [],
  longTerm: {},
  extra: {},
  blocked: [],
  authors: [],
  names: [],
  manual: {},
  multipliers: {},
})
const video = (index) =>
  item({
    id: 'v' + index,
    title: 'Sky World ' + index,
    tags: [{ id: 'topic' + (index % 3) }],
    user: { id: 'A' + index, name: 'Art' },
    numViews: 100,
    numLikes: 4,
    createdAt: new Date().toISOString(),
  })
test('Android watch time signal, with skip and completion', () => {
  assert.equal(r.watch(10000, 0, false, false, false, false), 0)
  assert.ok(r.watch(1000, 100000, false, false, false, false) < -0.08)
  assert.ok(r.watch(20000, 20000, true, false, false, false) > 1)
})
test('Kotlin search tests whole words, AND and Unicode normalization', () => {
  assert.ok(r.search('Sky world', false).test(video(1), 'videos'))
  assert.ok(!r.search('Sky clouds', false).test(video(1), 'videos'))
  assert.equal(r.canonical('Ｈello World'), 'hello_world')
})
test('recall, source merging, hard mutes, reranking and skip seen', () => {
  const s = state()
  s.manual.topic1 = 1
  s.blocked = ['topic2']
  s.authors = ['A1']
  r.start(s, true, 12)
  const plan = r.plan(0)
  assert.ok(plan.some((t) => t.sort === '__subscribed__'))
  assert.ok(plan.some((t) => t.sort === '__tag__:topic1'))
  const items = Array.from({ length: 35 }, (_, i) => video(i))
  r.merge(
    0,
    plan.map((t) => (t.sort === 'date' || t.sort === 'trending' ? { items, total: 350 } : null)),
  )
  const result = r.finish(true, ['v0'], ['v3'], [], [], 0)
  assert.equal(result.size, 35)
  assert.ok(result.items.length >= 12)
  assert.ok(result.items.every((v) => !['v0', 'v1', 'v3'].includes(v.id) && +v.id.slice(1) % 3 !== 2))
  assert.ok(result.items.every((v) => v.sources.includes('trending') && v.sources.includes('date')))
  s.blocked.push('topic1')
  assert.ok(r.rerank(s, items).every((v) => +v.id.slice(1) % 3 === 0))
})
test('interest profile learns with decay and system multipliers', () => {
  const s = state()
  s.events.push(r.record(s, video(2), 'like', 2))
  assert.ok(r.interests(s).topic2 > 0)
  s.events.push(r.record(s, video(2), 'skip', -0.5))
  assert.ok(Number.isFinite(r.interests(s).topic2))
  for (let i = 0; i < 20; i++) r.record(s, video(2), 'like', 2)
  assert.equal(s.longTerm['id:A2'][0], 8)
  assert.ok(r.start(s, false, 12) >= 8)
})
test('media URLs cannot redirect account requests to untrusted origins', () => {
  for (const u of [
    'https://evil.example',
    'https://iwara.tv.example.org',
    'http://api.iwara.tv',
    'javascript:alert(1)',
  ])
    assert.throws(() => trusted(u))
})
