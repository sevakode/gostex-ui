// Test-only prefix injected into a separate Node worker. SDK and providers are real.
import net from 'node:net'
const connect = net.Socket.prototype.connect
net.Socket.prototype.connect = function (...args) {
  const options = Array.isArray(args[0]) ? args[0][0] : args[0]
  if (options?.host !== '127.0.0.1' || options?.port !== GOSTEX_PORT) process.exit(90)
  return connect.apply(this, args)
}
let turn = 0
globalThis.fetch = async (url, init) => {
  if (scenario === 'anthropic' || scenario === 'anthropic-chat') {
    const headers = new Headers(init.headers)
    const endpoint = new URL(String(url))
    if (endpoint.origin !== 'https://api.anthropic.com' || endpoint.pathname !== '/v1/messages' ||
        headers.get('x-api-key') !== 'synthetic-claude' || headers.has('authorization')) process.exit(95)
    const { model, messages, tools } = JSON.parse(init.body)
    if (!model.startsWith('claude-') || !messages.length) process.exit(96)
    if (scenario === 'anthropic-chat' && tools?.length) process.exit(97)
    const events = [
      { type: 'message_start', message: { id: 'msg_test', type: 'message', role: 'assistant', content: [],
        model, stop_reason: null, usage: { input_tokens: 8, output_tokens: 0 } } },
      { type: 'content_block_start', index: 0, content_block: { type: 'text', text: '' } },
      { type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text: 'Готово' } },
      { type: 'content_block_stop', index: 0 },
      { type: 'message_delta', delta: { stop_reason: 'end_turn' }, usage: { output_tokens: 2 } },
      { type: 'message_stop' },
    ]
    return new Response(events.map(event => 'event: ' + event.type + '\ndata: ' + JSON.stringify(event) + '\n\n').join(''),
      { headers: { 'Content-Type': 'text/event-stream' } })
  }
  if (String(url) !== 'https://api.openai.com/v1/responses') process.exit(91)
  const expected = scenario === 'subscription' ? 'fake-access' : 'sk-synthetic-test'
  if (new Headers(init.headers).get('authorization') !== 'Bearer ' + expected) process.exit(92)
  if (scenario === 'auth') return Response.json({ error: { message: 'Unauthorized sk-synthetic-test' } }, { status: 401 })
  if (scenario === 'quota') return Response.json({ error: { message: 'Usage limit reached' } }, { status: 429 })
  if (scenario === 'stall') return new Promise((_, reject) => {
    let aborted = false
    process.on('exit', () => { if (!aborted) process.exitCode = 94 })
    init.signal.addEventListener('abort', () => { aborted = true; reject(new Error('aborted')) })
    process.stdout.write('waiting')
  })
  const body = JSON.parse(init.body)
  // Pi also serializes declarations inside additional_tools transcript entries.
  const declared = [...(body.tools ?? []), ...body.input.flatMap(item => item.tools ?? [])]
  if ((scenario === 'chat-only' || scenario === 'unsolicited') && declared.length) process.exit(97)
  if (scenario === 'normal' && !turn && !declared.some(t => t.name === 'playback_status')) process.exit(98)
  if (turn && !body.input.some(item => item.type === 'function_call_output' &&
      item.call_id === 'call_' + turn && JSON.parse(item.output).available)) process.exit(93)
  turn++
  const item = scenario !== 'echo' && scenario !== 'chat-only' && (turn === 1 || scenario === 'loop')
    ? { type: 'function_call', call_id: 'call_' + turn, id: 'fc_' + turn, status: 'completed',
        name: scenario === 'unsupported' ? 'shell' : 'playback_status', arguments: '{}' }
    : { type: 'message', id: 'msg_1', role: 'assistant', status: 'completed',
        content: [{ type: 'output_text', text: scenario === 'echo' ? 'sk-synthetic-test' : 'Done', annotations: [] }] }
  const events = [
    { type: 'response.output_item.added', output_index: 0, item: { ...item, content: [] } },
    { type: 'response.output_item.done', output_index: 0, item },
    { type: 'response.completed', response: { id: 'resp_' + turn, status: 'completed', output: [item] } },
  ]
  return new Response(events.map(event => 'data: ' + JSON.stringify(event) + '\n\n').join(''),
    { headers: { 'Content-Type': 'text/event-stream' } })
}
