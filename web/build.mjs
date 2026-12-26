import { readFileSync, writeFileSync, mkdirSync, copyFileSync, existsSync } from 'node:fs'
import { coast } from './src/coast.mjs'
import { createHash } from 'node:crypto'
import { resolve } from 'node:path'
import { execFileSync } from 'node:child_process'
import { build } from 'esbuild'

const app = '../app/src/main'
const read = (file) => readFileSync(file, 'utf8').replaceAll('\r', '')
const android = (name) => read(app + '/java/com/ling/iwaraflow/' + name + '.kt')
const part = (text, from, to) => {
  const i = text.indexOf(from),
    j = to ? text.indexOf(to, i + from.length) : text.length
  if (i < 0 || j < 0) throw Error('Android source changed, review JS adapter at ' + from)
  return text.slice(i, j)
}

// Reuse the Android ranking, sampling and learning implementation. Only JVM-specific
// resources, clocks, synchronization and storage are replaced on the browser target.
function compile() {
  const dir = 'build/kotlin'
  mkdirSync(dir, { recursive: true })
  const files = []
  function emit(name, text) {
    const file = dir + '/' + name + '.kt'
    files.push(file)
    writeFileSync(
      file,
      text
        .replace(/^import java\..*$/gm, '')
        .replaceAll('@Volatile ', '')
        .replaceAll('java.util.Random', 'Random')
        .replaceAll('System::currentTimeMillis', '::clock')
        .replaceAll('System.currentTimeMillis()', 'clock()')
        .replaceAll(
          'Math.pow(0.5, days / PREFERENCE_HALF_LIFE_DAYS)',
          '0.5.pow(days / PREFERENCE_HALF_LIFE_DAYS)',
        )
        .replaceAll(/synchronized\(\w+\) \{/g, 'run {')
        .replaceAll(/R\.string\.(\w+)/g, '"$1"')
        .replaceAll('Random()', 'kotlin.random.Random.Default')
        .replace(
          'Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN',
          'han.matches(it.toString())',
        )
        .replace(
          /java.util.Collections.synchronizedMap\([\s\S]*?\n    \)/,
          'Cache<RecommendationCandidate>(MAX_TRACKED_CANDIDATES)',
        )
        .replace('[^]]*]', '[^\\\\]]*\\\\]')
        .replaceAll('script=', 'Script=')
        .replaceAll(
          /object : LinkedHashMap<String, (\w+)>\(.*?\) \{\n.*?size > (\d+)\n +\}/g,
          'Cache<$1>($2)',
        )
        .replace(/java.util.Collections.synchronizedMap\(\s*(Cache.*)\n    \)/, '$1'),
    )
  }
  for (const name of [
    'Models',
    'RecommendationCandidate',
    'RecommendationRanker',
    'ContentInterest',
    'TagSpecificity',
    'InterestEvidence',
  ])
    emit(name, android(name))
  emit(
    'SeasonalInterest',
    android('SeasonalInterest')
      .replace(', zone: ZoneId = ZoneId.systemDefault()', '')
      .replaceAll(/Instant\.ofEpochMilli\(now\).*\.toLocalDate\(\)/g, 'LocalDate.from(now)')
      .replace(
        'ChronoUnit.DAYS.between(LocalDate.of(year, holiday.month, holiday.day), date).toInt()',
        'date.day - LocalDate.of(year, holiday.month, holiday.day).day',
      ),
  )
  const aliases = read(app + '/resources/search_aliases.tsv')
    .split('\n')
    .filter((l) => l.trim() && !l.startsWith('#'))
  emit(
    'SearchQuery',
    android('SearchQuery')
      .replaceAll(
        'Normalizer.normalize(raw, Normalizer.Form.NFKC)',
        '(raw.asDynamic().normalize("NFKC") as String)',
      )
      .replace('lowercase(Locale.ROOT)', 'lowercase()')
      .replace(
        /SearchQuery::class.java[\s\S]*?\.orEmpty\(\)/,
        () =>
          JSON.stringify(aliases.join('\n')).replaceAll('$', '\\$') +
          `.lines().map { it.split('\\t').filter(String::isNotBlank) }`,
      ),
  )
  const engine = android('RecommendationEngine'),
    history = android('HistoryStore')
  const inject = (src, blocks) => {
    for (const [key, value] of Object.entries(blocks)) {
      if (!src.includes('// ' + key)) throw Error(key)
      src = src.replace('// ' + key, () => value)
    }
    return src
  }
  emit(
    'Bridge',
    inject(read('src/Bridge.kt'), {
      SAMPLING: part(engine, 'internal data class PageRequest', '    private fun mergeRound')
        .replace('api.isLoggedIn()', 'loggedInSession')
        .replace(
          'depthCeiling.merge(sort, lowered) { old, new -> minOf(old, new) }',
          'depthCeiling[sort] = minOf(depthCeiling[sort] ?: lowered, lowered)',
        ),
      MERGE: part(engine, 'if (request.month.isNotBlank()) {\n                // 过滤', '\n        }\n    }'),
      CONSTANTS: part(engine, 'private val RANKINGS =', '\n    }\n}'),
      CLASSIC: part(engine, 'val ceiling = ceilingFor(CLASSICS_SORT', '        sampledPages'),
      WATCH: part(android('WatchInteractionTracker'), 'const val QUICK_SKIP_MS', '\n    }\n}'),
      LEARNING: part(history, 'private fun countsTowardLongTerm', '    private fun applyPreferenceDeltas'),
      WINDOW: part(
        history,
        'val at = c.getLong(3)\n                val action =',
        '\n            }\n        }\n        authorSkips.forEach',
      ),
      PROFILE: part(history, 'authorSkips.forEach', '\n    }'),
      WEIGHTS: part(history, 'val total = stats.sumOf { it.samples }', '\n    }'),
      SIGNALS: part(history, 'const val ACTION_CLOUD_LIKE', '        private const val IMPRESSIONS_INDEX')
        .split('\n')
        .filter((line) => line.includes('const val'))
        .join('\n'),
    }),
  )
  const lib = resolve('node_modules/kotlin-compiler/lib')
  const kotlinc = (...args) =>
    execFileSync(
      'java',
      [
        '-Xmx2g',
        '-cp',
        lib + '/*',
        'org.jetbrains.kotlin.cli.js.K2JSCompiler',
        '-libraries',
        lib + '/kotlin-stdlib-js.klib',
        '-ir-output-name',
        'ranking',
        ...args,
      ],
      { stdio: 'inherit' },
    )
  kotlinc('-Xir-produce-klib-file', '-ir-output-dir', resolve('build/klib'), ...files)
  kotlinc(
    '-Xir-produce-js',
    '-Xir-dce',
    '-Xinclude=' + resolve('build/klib/ranking.klib'),
    '-module-kind',
    'es',
    '-ir-output-dir',
    resolve('build/js'),
  )
}

mkdirSync('dist', { recursive: true })
if (!process.argv.includes('--ui')) compile()
if (existsSync('src/index.html')) {
  for (const file of ['index.html', 'style.css', 'manifest.webmanifest', 'iwara-flow.user.js'])
    copyFileSync('src/' + file, 'dist/' + file)
  writeFileSync('dist/coast.svg', coast())
  copyFileSync(app + '/res/mipmap-xxxhdpi/ic_launcher_foreground.png', 'dist/icon.png')
  const words = read('../tools/ui_translations.tsv')
    .split('\n')
    .slice(1)
    .concat(read('src/text.tsv').split('\n'))
  const ui = read('src/main.js') + read('src/translation.js') + android('RecommendationCandidate')
  writeFileSync(
    'build/text.json',
    JSON.stringify(
      Object.fromEntries(
        words
          .map((row) => row.split('\t'))
          .filter(([k]) => k && ui.includes(k))
          .map(([k, ...v]) => [k, v]),
      ),
    ),
  )
  await build({
    entryPoints: ['src/main.js'],
    bundle: true,
    minify: true,
    format: 'esm',
    outfile: 'dist/app.js',
    legalComments: 'eof',
    target: 'es2022',
  })
  const hash = createHash('sha256')
  for (const asset of ['app.js', 'index.html', 'style.css', 'coast.svg', 'icon.png', 'manifest.webmanifest'])
    hash.update(readFileSync('dist/' + asset))
  writeFileSync('dist/sw.js', read('src/sw.js').replace('SITE_REVISION', hash.digest('hex').slice(0, 12)))
}
