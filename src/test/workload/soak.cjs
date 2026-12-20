// Run from the repository root after installDist. Requires Node 24 and a JDK on PATH.
const assert = require('node:assert/strict')
const {spawn, execFileSync} = require('node:child_process')
const {once} = require('node:events')
const fs = require('node:fs')
const http = require('node:http')
const path = require('node:path')
const {DatabaseSync} = require('node:sqlite')
const {setTimeout: delay} = require('node:timers/promises')

const seconds = Number(process.argv[2] ?? 600)
assert(Number.isSafeInteger(seconds) && seconds > 0, 'Specify a positive duration in seconds')

function heap(pid) {
  // A live histogram forces collection. Compare retained objects at minute boundaries.
  const table = execFileSync('jcmd', [String(pid), 'GC.class_histogram'],
    {encoding:'utf8', windowsHide:true, maxBuffer:16*1024*1024})
  const bytes = Number(table.match(/Total\s+\d+\s+(\d+)/)[1])
  const sessions = Number(table.match(/(\d+)\s+\d+\s+canoe\.server\.ProfileSession\s/)?.[1] ?? 0)
  assert.equal(sessions, 1, 'Expected one persistent browser session')
  return {liveMiB: +(bytes/1048576).toFixed(2), sessions}
}

// Start at capacity so even short runs exercise retention. Only touch this run's fixture.
function seedLedger(db) {
  db.exec(`
    WITH RECURSIVE seq(n) AS (VALUES (1) UNION ALL SELECT n+1 FROM seq WHERE n<5000)
    INSERT INTO request_telemetry
      (id, started_at, profile_id, connection_id, provider_name, protocol, model_id, state, usage_source)
    SELECT 'seed_' || n, '2025-01-01T00:00:00Z', 'prof_default', 'seed', 'Fixture',
           'openai-chat', 'seed', 'done', 'unavailable' FROM seq
  `)
}

function verifyLedger(db, turns) {
  db.exec('BEGIN')
  const counts = db.prepare(`
    SELECT COUNT(*) AS total, COUNT(finished_at) AS finished,
           SUM(state = 'cancelled') AS cancelled, SUM(state NOT IN ('done','cancelled')) AS bad
    FROM request_telemetry
  `).get()
  assert.equal(counts.total, 5000)
  assert.equal(counts.finished, Math.min(5000, turns))
  assert.equal(counts.cancelled, Math.min(1000, Math.floor(turns/5)))
  assert.equal(counts.bad, 0)
  assert.equal(db.prepare('SELECT COUNT(*) AS n FROM chat_messages').get().n, turns*2)
  assert.equal(db.prepare('PRAGMA integrity_check').get().integrity_check, 'ok')
  assert.equal(db.prepare('PRAGMA foreign_key_check').get(), undefined)
  assert.equal(db.prepare("SELECT COUNT(*) AS n FROM chat_search_fts WHERE chat_search_fts MATCH 'partial'").get().n, turns)
  db.exec('COMMIT')
}

function inspect(file, turns) {
  // Use a fresh read-only connection for each snapshot after external FTS writes.
  const reader = new DatabaseSync(file, {readOnly:true, timeout:3000})
  try { verifyLedger(reader, turns) } finally { reader.close() }
}

async function soak() {
  const dir = fs.mkdtempSync(path.resolve('build/workload-'))
  let calls = 0
  const mock = http.createServer((req, res) => {
    req.resume()
    res.writeHead(200, {'Content-Type':'text/event-stream'})
    const turn = ++calls
    res.write('data: {"choices":[{"delta":{"content":"partial ' + turn + '"}}]}\n\n')
    // Stall every fifth response until the client cancels.
    if (turn % 5) setTimeout(() => res.end('data: {"choices":[{"delta":{"content":" done"}}]}\n\ndata: [DONE]\n\n'), 100)
  })
  mock.listen(0, '127.0.0.1')
  await once(mock, 'listening')
  const app = spawn('java', ['-Xmx128m', '-XX:TieredStopAtLevel=1', '-XX:+UseSerialGC',
    '--enable-native-access=ALL-UNNAMED',
    '-cp', path.resolve('build/install/canoe/lib/*'), 'canoe.server.CanoeMain', 'start', '--no-open'],
    {env:{...process.env, CANOE_DATA_DIR:dir, CANOE_PORT:'0'}, stdio:'inherit', windowsHide:true})
  const interrupt = () => { app.kill(); process.exitCode = 130 }
  process.once('SIGINT', interrupt)
  try {
    const record = path.join(dir,'server.json')
    for (let i=0; i<300 && !fs.existsSync(record) && app.exitCode === null; i++) await delay(100)
    const {url, pid} = JSON.parse(fs.readFileSync(record,'utf8'))
    assert.equal(pid, app.pid)
    const file = path.join(dir, 'canoe.sqlite')
    const db = new DatabaseSync(file, {timeout:3000})
    try { seedLedger(db) } finally { db.close() }
    let cookie, requests = 0, probes = 0
    const times = []
    async function request(route, form) {
      const probe = route === '/healthz'
      const headers = {'X-Canoe':'1','HX-Request':'true'}
      if (!probe && cookie) headers.Cookie = cookie
      const start = performance.now()
      const response = await fetch(url + route, {headers, signal:AbortSignal.timeout(10000),
        method: form ? 'POST' : 'GET', body: form ? new URLSearchParams(form) : undefined})
      const text = await response.text()
      times.push(performance.now()-start)
      requests++
      assert.equal(response.status, 200, route + ': ' + text.slice(0,200))
      if (probe) {
        probes++
        assert(!response.headers.has('set-cookie'))
      } else cookie ??= response.headers.get('set-cookie')?.split(';')[0]
      return text
    }
    const saved = await request('/providers/save', {kind:'custom', name:'Soak', protocol:'openai-chat',
      baseUrl:'http://127.0.0.1:' + mock.address().port + '/v1', manualModelId:'soak'})
    const modelRef = saved.match(/\/providers\/(conn_[a-f0-9]+)\/test/)[1] + '::soak'
    assert(cookie)
    const start = performance.now()
    const elapsed = () => (performance.now()-start)/1000
    let turns = 0, chat, next = 60
    do {
      const tick = performance.now()
      if (turns % 10 === 0) {
        if (chat) await request(chat + '/archive', {archived:'1'})
        chat = (await request('/chats', {})).match(/(\/chats\/chat_[a-f0-9]+)\/messages/)[1]
      }
      const n = ++turns
      const cancel = n % 5 === 0
      await request(chat + '/messages', {content:'Synthetic turn ' + n, modelRef})
      const deadline = performance.now()+10000
      if (cancel) {
        while (calls < n && performance.now()<deadline) await delay(20)
        await delay(250)
        assert.match(await request(chat + '/stop', {}), /Generation stopped/)
      }
      let messages
      do {
        await delay(100)
        messages = JSON.parse(await request(chat + '/export?format=json')).messages
        assert(performance.now()<deadline, 'Stuck turn ' + n)
      } while (messages.at(-1).state === 'streaming')
      assert.equal(messages.length, 2*((n-1)%10+1))
      assert.equal(messages.at(-1).state, cancel ? 'cancelled' : 'done')
      assert.equal(messages.at(-1).content, 'partial ' + n + (cancel ? '' : ' done'))
      assert.equal(calls, n)
      await request(n%2 ? '/dashboard' : '/chat')
      // The message commit precedes the final telemetry write.
      while (JSON.parse(await request('/healthz')).active_streams !== 0) {
        assert(performance.now()<deadline, 'Stream still active after turn ' + n)
        await delay(50)
      }
      await delay(Math.max(0, 500-(performance.now()-tick)))
      if (elapsed()>=next || elapsed()>=seconds) {
        inspect(file, turns)
        times.sort((a,b)=>a-b)
        console.log(JSON.stringify({seconds:Math.round(elapsed()), turns, requests, probes,
          p95ms:+times[Math.ceil(times.length*0.95)-1].toFixed(2), ...heap(pid)}))
        times.length = 0
        next += 60
      }
    } while (elapsed()<seconds)
  } finally {
    process.removeListener('SIGINT', interrupt)
    if (app.exitCode === null) app.kill()
    mock.closeAllConnections()
    mock.close()
  }
}
soak().catch(err => {console.error(err); process.exitCode = 1})
