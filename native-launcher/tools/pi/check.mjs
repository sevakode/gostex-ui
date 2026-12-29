// Run in a newly created temporary .gostex-pi containing the pinned npm modules.
import { createServer } from 'node:net'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { readFileSync, writeFileSync, mkdirSync, mkdtempSync, symlinkSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import assert from 'node:assert/strict'
import { createInterface } from 'node:readline'

const home = mkdtempSync(join(tmpdir(), 'pi-fixture-'))
const root = join(home, '.gostex-pi')
mkdirSync(join(root, 'agent'), { recursive: true })
symlinkSync(join(process.cwd(), 'node_modules'), join(root, 'node_modules'), 'dir')
const worker = readFileSync(new URL('../../app/src/main/res/raw/gostex_pi.mjs', import.meta.url), 'utf8')
const fixture = readFileSync(new URL('./fixture.mjs', import.meta.url), 'utf8')
const target = { provider: 'openai', model: 'gpt-6.3-astra' }
const tool = { name: 'playback_status', description: 'Read player state',
  parameters: { type: 'object', properties: {}, required: [], additionalProperties: false } }
const chat = { op: 'chat', ...target, messages: [{ role: 'user', text: 'status?' },
  { role: 'assistant', text: 'Earlier answer' }, { role: 'user', text: 'check' }], tools: [tool] }
const accounts = {
  openai: { type: 'api_key', key: 'sk-synthetic-test' },
  'openai-codex': { type: 'oauth', access: 'fake-access', refresh: 'fake-refresh', expires: Date.now() + 3_600_000 },
  anthropic: { type: 'api_key', key: '!false' },
}
const store = item => writeFileSync(join(root, 'agent/auth.json'), JSON.stringify(item))
const nonce = 'abc123'
async function run(request, scenario = 'normal') {
  const server = createServer()
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const incoming = once(server, 'connection', { signal: AbortSignal.timeout(8000) })
  const child = spawn(process.execPath, ['--input-type=module', '-'], { cwd: root,
    env: { HOME: home, GOOGLE_API_KEY: 'foreign-credential', PI_CODING_AGENT_DIR: '/nonexistent' },
    timeout: 12000 })
  const done = once(child, 'close')
  let stderr = ''
  child.stderr.on('data', part => { stderr += part })
  child.stdin.end('const GOSTEX_PORT=' + server.address().port + ';const GOSTEX_NONCE=' +
    JSON.stringify(nonce) + ';const scenario=' + JSON.stringify(scenario) + ';\n' + fixture + '\n' + worker)
  const [socket] = await incoming
  server.close()
  let greeted = false
  const frames = []
  for await (const line of createInterface({ input: socket })) {
    assert.ok(Buffer.byteLength(line) < 256 * 1024)
    assert.doesNotMatch(line, /synthetic-test|synthetic-claude|fake-access|fake-refresh|foreign-credential/)
    const frame = JSON.parse(line)
    if (!greeted) {
      assert.deepEqual(frame, { type: 'hello', nonce })
      greeted = true
      socket.write(JSON.stringify(request) + '\n')
      if (scenario === 'stall') {
        child.stdout.once('data', () => socket.end())
      }
    } else {
      frames.push(frame)
      if (frame.type === 'tool') {
        assert.deepEqual(frame, { type: 'tool', name: tool.name, arguments: {} })
        socket.write(JSON.stringify({ type: 'output', output: { available: true } }) + '\n')
      }
    }
  }
  const [code] = await done
  assert.equal(stderr, '')
  assert.equal(code, 0, 'worker failed or stalled')
  assert.ok(greeted)
  return frames
}

try {
  store({})
  assert.deepEqual(await run({ op: 'catalog' }), [{ type: 'result', models: [] }])
  store(accounts)
  const [catalog] = await run({ op: 'catalog' })
  assert.equal(catalog.type, 'result')
  assert.ok(catalog.models.length <= 2000)
  assert.deepEqual(new Set(catalog.models.map(m => m.provider)), new Set(['openai', 'openai-codex']))
  assert.ok(catalog.models.every(m => Object.keys(m).join() === 'provider,model'))
  for (const provider of ['openai', 'openai-codex']) {
    assert.deepEqual(await run({ op: 'verify', ...target, provider }), [{ type: 'result' }])
  }
  assert.deepEqual(await run({ op: 'verify', ...target, provider: 'google' }), [{ type: 'error', code: 'AUTH' }])
  assert.deepEqual(await run({ op: 'verify', ...target, model: 'unknown' }), [{ type: 'error', code: 'MODEL' }])
  assert.deepEqual(await run({ op: 'catalog', padding: 'x'.repeat(262144) }), [{ type: 'error', code: 'LIMIT' }])
  assert.deepEqual(await run({ ...chat, messages: [{ role: 'system', text: 'bad' }] }), [{ type: 'error', code: 'INPUT' }])
  const frames = await run(chat)
  assert.deepEqual(frames, [{ type: 'tool', name: tool.name, arguments: {} }, { type: 'result', text: 'Done' }])
  const chatOnly = { ...chat, tools: [] }
  assert.deepEqual(await run(chatOnly, 'chat-only'), [{ type: 'result', text: 'Done' }])
  assert.deepEqual(await run(chatOnly, 'unsolicited'), [{ type: 'error', code: 'RESPONSE' }])
  store({ ...accounts, anthropic: { type: 'api_key', key: 'synthetic-claude' } })
  const [multi] = await run({ op: 'catalog' })
  const claude = multi.models.find(item => item.provider === 'anthropic' && item.model.startsWith('claude-'))
  assert.ok(claude)
  assert.deepEqual(await run({ ...chat, ...claude }, 'anthropic'), [{ type: 'result', text: 'Готово' }])
  assert.deepEqual(await run({ ...chatOnly, ...claude }, 'anthropic-chat'), [{ type: 'result', text: 'Готово' }])
  console.log('PASS: OpenAI and Anthropic chat without TV tools, unsolicited tool rejected')
  assert.deepEqual(await run(chat), frames)
  store({ openai: accounts['openai-codex'] })
  assert.deepEqual(await run(chat, 'subscription'), frames)
  store(accounts)
  assert.deepEqual(await run(chat, 'unsupported'), [{ type: 'error', code: 'RESPONSE' }])
  assert.deepEqual(await run(chat, 'echo'), [{ type: 'error', code: 'RESPONSE' }])
  assert.deepEqual(await run(chat, 'auth'), [{ type: 'error', code: 'AUTH' }])
  assert.deepEqual(await run(chat, 'quota'), [{ type: 'error', code: 'RATE_LIMIT' }])
  const limited = await run(chat, 'loop')
  assert.equal(limited.length, 5)
  assert.deepEqual(limited.at(-1), { type: 'error', code: 'LIMIT' })
  assert.deepEqual(await run(chat, 'stall'), [])
  console.log('PASS: Pi 1.12.0 isolated catalog, OpenAI and Anthropic SSE, API / OAuth, local verification, tool results, HTTP 429, limits, cancellation')
} finally { rmSync(home, { force: true, recursive: true }) }
