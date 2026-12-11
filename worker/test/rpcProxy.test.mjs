import { test } from 'node:test';
import assert from 'node:assert/strict';
import { route, httpRpc, RateLimiter } from '../src/api.ts';
import { MemoryStore } from '../src/store.ts';

const SECRET_URL = 'https://mainnet.rpc.example/v2/SECRETKEY123?api-key=SECRETKEY123';

function deps(over = {}) {
  const seen = [];
  return {
    seen,
    store: new MemoryStore(),
    rpc: {
      async call() { throw new Error('not used'); },
      async raw(network, body) {
        seen.push({ network, body: JSON.parse(body) });
        return JSON.stringify({ jsonrpc: '2.0', id: 1, result: { value: 42 } });
      },
    },
    now: () => 0,
    randomBytes: (n) => new Uint8Array(n),
    allowedNetworks: ['devnet', 'mainnet'],
    maxAmountAtomic: 1n,
    ...over,
  };
}

const post = (path, body) => new Request(`http://x${path}`, { method: 'POST', body: JSON.stringify(body) });

async function quiet(fn) {
  const orig = { log: console.log, error: console.error };
  const lines = [];
  console.log = (...a) => lines.push(a.join(' '));
  console.error = (...a) => lines.push(a.join(' '));
  try { return { value: await fn(), lines }; } finally { Object.assign(console, orig); }
}

test('rpc proxy forwards an allowed method to the configured network and returns the upstream body', async () => {
  const d = deps();
  const { value: r, lines } = await quiet(() => route(post('/v1/rpc/mainnet', { jsonrpc: '2.0', id: 7, method: 'getBalance', params: ['addr', { commitment: 'confirmed' }] }), d));
  assert.equal(r.status, 200);
  assert.deepEqual(await r.json(), { jsonrpc: '2.0', id: 1, result: { value: 42 } });
  assert.equal(d.seen[0].network, 'mainnet');
  assert.equal(d.seen[0].body.method, 'getBalance');
  assert.deepEqual(d.seen[0].body.params, ['addr', { commitment: 'confirmed' }]);
  assert.match(lines.join('\n'), /rpc_proxy mainnet getBalance ok/);
  assert.doesNotMatch(lines.join('\n'), /addr/, 'params (addresses) are never logged');
});

test('rpc proxy refuses unknown methods, networks, disallowed networks and bad bodies', async () => {
  const d = deps({ allowedNetworks: ['devnet'] });
  let r = await route(post('/v1/rpc/devnet', { method: 'getProgramAccounts', params: [] }), d);
  assert.equal(r.status, 400);
  assert.equal((await r.json()).code, 'RPC_METHOD_NOT_ALLOWED');
  r = await route(post('/v1/rpc/testnet', { method: 'getBalance', params: [] }), d);
  assert.equal(r.status, 404);
  r = await route(post('/v1/rpc/mainnet', { method: 'getBalance', params: [] }), d);
  assert.equal(r.status, 403);
  r = await route(post('/v1/rpc/devnet', { method: 'getBalance' }), d);
  assert.equal(r.status, 400);
  r = await route(post('/v1/rpc/devnet', [{ method: 'getBalance', params: [] }]), d);
  assert.equal(r.status, 400, 'batch requests refused');
  assert.equal(d.seen.length, 0);
});

test('rpc proxy passes JSON-RPC errors through so the phone sees e.g. BlockhashNotFound', async () => {
  const d = deps();
  d.rpc.raw = async () => JSON.stringify({ jsonrpc: '2.0', id: 1, error: { code: -32002, message: 'Blockhash not found' } });
  const { value: r, lines } = await quiet(() => route(post('/v1/rpc/mainnet', { method: 'sendTransaction', params: ['tx'] }), d));
  assert.equal(r.status, 200);
  assert.equal((await r.json()).error.code, -32002);
  assert.match(lines.join('\n'), /rpc_proxy mainnet sendTransaction rpc_error -32002/);
});

test('rpc proxy uses its own rate-limit bucket', async () => {
  const d = deps({ rateLimiter: new RateLimiter({ max: 1, windowMs: 1000 }), rpcRateLimiter: new RateLimiter({ max: 2, windowMs: 1000 }) });
  const call = () => quiet(() => route(post('/v1/rpc/mainnet', { method: 'getBlockHeight', params: [] }), d)).then((x) => x.value.status);
  assert.equal(await call(), 200);
  assert.equal(await call(), 200);
  assert.equal(await call(), 429);
});

test('httpRpc.raw posts to the secret URL without logging it, and retries 5xx', async () => {
  let calls = 0;
  const rpc = httpRpc({ devnet: '', mainnet: SECRET_URL }, {
    sleep: async () => {}, retryDelaysMs: [1],
    fetchImpl: async (url, init) => {
      calls++;
      assert.equal(url, SECRET_URL);
      assert.equal(JSON.parse(init.body).method, 'getBlockHeight');
      return calls === 1 ? new Response('busy', { status: 503 }) : new Response('{"jsonrpc":"2.0","id":1,"result":5}');
    },
  });
  const { value, lines } = await quiet(() => rpc.raw('mainnet', JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'getBlockHeight', params: [] })));
  assert.equal(JSON.parse(value).result, 5);
  assert.equal(calls, 2);
  assert.doesNotMatch(lines.join('\n'), /SECRETKEY123/);
  await assert.rejects(rpc.raw('devnet', '{}'), (e) => e.code === 'RPC_NOT_CONFIGURED');
});
