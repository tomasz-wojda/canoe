// Browser regression for the packaged app. Run from the repository root.
const {chromium} = require('../../../build/browser/node_modules/playwright-core')
const {spawn, execFileSync} = require('node:child_process')
const fs = require('node:fs')
const path = require('node:path')
const http = require('node:http')
const {once} = require('node:events')
const {setTimeout: delay} = require('node:timers/promises')
const assert = require('node:assert/strict')

async function smoke() {
  const dir = fs.mkdtempSync(path.resolve('build/browser/workspace-'))
  const env = {...process.env, CANOE_DATA_DIR: dir, CANOE_PORT: '0'}
  const win = process.platform === 'win32'
  const command = win ? 'java' : './build/install/canoe/bin/canoe'
  const args = win ? ['--enable-native-access=ALL-UNNAMED', '-cp',
    path.resolve('build/install/canoe/lib/*'), 'canoe.server.CanoeMain'] : []
  const app = spawn(command, [...args, 'start', '--no-open'], {env, stdio: 'inherit', windowsHide: true})
  let browser
  let turns = 0
  const mock = http.createServer((req, res) => {
    req.resume()
    res.writeHead(200, {'Content-Type':'text/event-stream'})
    turns++
    res.write('data: {"choices":[{"delta":{"content":"Browser delta"}}]}\n\n')
    if (turns === 1) setTimeout(() => res.end('data: {"choices":[{"delta":{"content":" complete"}}]}\n\ndata: [DONE]\n\n'), 700)
  })
  try {
    mock.listen(0, '127.0.0.1')
    await once(mock, 'listening')
    const record = path.join(dir,'server.json')
    for (let i=0; i<300 && !fs.existsSync(record) && app.exitCode === null; i++) await delay(100)
    const {url, pid} = JSON.parse(fs.readFileSync(record, 'utf8'))
    assert.equal(pid, app.pid)
    const cli = win ? ['cmd.exe', ['/d','/c','bin\\canoe.bat status']] : ['./bin/canoe', ['status']]
    assert.match(execFileSync(...cli, {env, windowsHide:true, encoding:'utf8'}), /Canoe is running/)
    browser = await chromium.launch({channel:'chrome', headless:true})
    const page = await browser.newPage()
    page.setDefaultTimeout(8000)
    const errors = []
    const violations = []
    await page.addInitScript({path: require.resolve('../../../build/browser/node_modules/axe-core/axe.min.js')})
    async function audit(view) {
      await page.locator('#main-view:not(.htmx-settling)').waitFor()
      const issues = await page.evaluate(async () => {
        const report = await window.axe.run(document, {
          runOnly: {type:'tag', values:['wcag2a','wcag2aa','wcag21a','wcag21aa']}
        })
        return report.violations.map(rule => ({
          rule: rule.id, nodes: rule.nodes.map(n => n.target.join(' ')), why: rule.nodes[0].failureSummary
        }))
      })
      if (issues.length) violations.push({view, issues})
    }
    page.on('pageerror', err => errors.push(err.message))
    const result = await page.request.post(url + '/providers/save', {
      headers: {'X-Canoe':'1'}, form: {kind:'custom', name:'Browser fixture', protocol:'openai-chat',
        baseUrl:'http://127.0.0.1:' + mock.address().port + '/v1', manualModelId:'browser-model'}
    })
    assert.equal(result.status(), 200)
    await page.goto(url, {waitUntil:'domcontentloaded'})
    for (const [key, tab] of [['2','dashboard'], ['3','models'], ['1','chat']]) {
      await page.keyboard.press('Alt+' + key)
      await page.waitForURL(url + '/' + tab)
      await audit(tab)
    }
    await page.keyboard.press('/')
    await page.locator('#chat-search:focus').waitFor()
    await page.keyboard.press('Escape')
    await page.locator('#main-view:not(.htmx-settling) #btn-new-quick-chat').click()
    const model = page.getByLabel('Chat model')
    await model.selectOption(await model.locator('option[value$="::browser-model"]').getAttribute('value'))
    const input = page.locator('#chat-composer-input')
    await page.locator('#chat-stage:not(.htmx-settling) #chat-composer-form').waitFor()
    await page.getByRole('button', {name:'Delete conversation', exact:true}).waitFor()
    await page.getByRole('button', {name:'Stop', exact:true}).waitFor()
    await audit('composer')
    await input.fill('Browser test')
    await input.press('Shift+Enter')
    assert.match(await input.inputValue(), /\n/)
    await input.press('Control+Enter')
    await page.getByText('Browser delta complete', {exact:true}).waitFor()
    await page.locator('.msg-card__meta').getByText('Streaming').waitFor({state:'hidden'})
    await input.fill('Cancel me')
    const submitted = page.waitForResponse(r => r.url().endsWith('/messages') && r.request().method() === 'POST')
    await input.press('Enter')
    const sent = await submitted
    assert.equal(sent.status(), 200, await sent.text())
    try {
      await page.getByText('Browser delta', {exact:true}).waitFor()
    } catch (error) {
      console.error({turns, errors, transcript: await page.locator('#chat-transcript').innerText()})
      throw error
    }
    await input.press('Escape')
    await page.getByText('Cancelled', {exact:true}).waitFor()
    await page.getByRole('button',{name:'Archive',exact:true}).click()
    await page.getByText('Welcome to Canoe').waitFor()
    await page.locator('#main-view:not(.htmx-settling) [hx-get="/chats/archived"]').waitFor()
    await page.getByRole('button',{name:'Archived chats'}).click()
    await page.locator('#chat-stage:not(.htmx-settling) button').filter({hasText:'Restore'}).click()
    await page.getByText('Browser delta complete', {exact:true}).waitFor()
    await audit('transcript')
    assert.deepEqual(violations, [])
    assert.equal(turns, 2)
    assert.deepEqual(errors, [])
    console.log('Browser smoke passed with Chrome ' + browser.version())
  } finally {
    await browser?.close()
    mock.closeAllConnections()
    mock.close()
    if (app.exitCode === null) app.kill()
  }
}
smoke().catch(err => { console.error(err); process.exitCode = 1 })
