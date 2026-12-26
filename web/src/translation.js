import { settings as opt } from './library.js'
const cache = new Map()
export async function translate(text, target = opt.lang) {
  const input = text.trim()
  if (!/\p{L}/u.test(input) || input.length > 5000) return text
  const id = [opt.provider, opt.endpoint, opt.model, target, input].join('\n')
  if (cache.has(id)) return cache.get(id)
  let url,
    body,
    headers = {},
    read
  const token = sessionStorage.getItem('iflow.key') || ''
  const lang = target.split('-')[0]
  switch (opt.provider) {
    case 'google':
      url =
        'https://translate.googleapis.com/translate_a/single?' +
        new URLSearchParams({ client: 'gtx', sl: 'auto', tl: target, dt: 't', q: input })
      read = (r) => r[0].map((t) => t[0]).join('')
      break
    case 'deepl':
      url = 'https://api' + (token.endsWith(':fx') ? '-free' : '') + '.deepl.com/v2/translate'
      headers.Authorization = 'DeepL-Auth-Key ' + token
      body = { text: [input], target_lang: lang.toUpperCase() }
      read = (r) => r.translations[0].text
      break
    case 'azure':
      url = 'https://api.cognitive.microsofttranslator.com/translate?api-version=3.0&to=' + target
      headers = { 'Ocp-Apim-Subscription-Key': token, 'Ocp-Apim-Subscription-Region': opt.region }
      body = [{ Text: input }]
      read = (r) => r[0].translations[0].text
      break
    case 'ai':
      url = (opt.endpoint || 'https://api.openai.com/v1').replace(/\/$/, '')
      if (!url.endsWith('/chat/completions')) url += '/chat/completions'
      headers.Authorization = 'Bearer ' + token
      body = {
        model: opt.model || 'gpt-4o-mini',
        messages: [
          {
            role: 'system',
            content: 'Translate the text to ' + target + '. Output only the translated text.',
          },
          { role: 'user', content: input },
        ],
      }
      read = (r) => r.choices[0].message.content
      break
    case 'libre':
      url = opt.endpoint.replace(/\/$/, '')
      if (!url.endsWith('/translate')) url += '/translate'
      body = { q: input, source: 'auto', target: lang, api_key: token }
      read = (r) => r.translatedText
      break
    default:
      url = opt.endpoint
        .replaceAll('{text}', encodeURIComponent(input))
        .replaceAll('{target}', encodeURIComponent(target))
      read = (r) => r.translatedText || r.translation || r.text || r.data?.translations?.[0]?.text
  }
  if (!url.startsWith('https://')) throw Error('HTTPS URL required')
  if (body) headers['Content-Type'] = 'application/json'
  const res = await fetch(url, {
    method: body ? 'POST' : 'GET',
    body: JSON.stringify(body),
    headers,
    credentials: 'omit',
    redirect: 'error',
    signal: AbortSignal.timeout(15000),
  })
  if (!res.ok) throw Error('HTTP ' + res.status)
  const output = read(await res.json())
  if (typeof output !== 'string') throw Error('翻译失败')
  if (cache.size > 500) cache.clear()
  cache.set(id, output)
  return output
}
