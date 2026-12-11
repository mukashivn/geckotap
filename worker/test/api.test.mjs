import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { route } from '../src/api.ts';
import { MemoryStore } from '../src/store.ts';
import { parseTransferRequest } from '../src/solanaPay.ts';
import { getTransactionDecoder, getCompiledTransactionMessageDecoder, getBase58Decoder } from '@solana/kit';

const MERCHANT = '9WzDXwBbmkg8ZTbNMqUxvQRAyrZzDsGYdLVL9zYtAWWM';
const PAYER = 'G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y';
const DEVNET_USDC = '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU';
const BH = getBase58Decoder().decode(new Uint8Array(32).fill(7));

function deps(over = {}) {
  let t = 1_800_000_000_000;
  const calls = [];
  const d = {
    store: new MemoryStore(),
    calls,
    rpc: {
      async call(network, method, params) {
        calls.push({ network, method });
        if (method === 'getLatestBlockhash') return { value: { blockhash: BH, lastValidBlockHeight: 1000 } };
        if (method === 'getAccountInfo') return d.merchantAtaExists ? { value: { lamports: 1 } } : { value: null };
        if (method === 'getMinimumBalanceForRentExemption') return 2039280;
        if (method === 'simulateTransaction') return d.simResult ?? { value: { err: null, unitsConsumed: 19995, logs: [] } };
        throw new Error(method);
      },
    },
    now: () => t,
    advance: (ms) => { t += ms; },
    randomBytes: (n) => new Uint8Array(randomBytes(n)),
    allowedNetworks: ['devnet'],
    maxAmountAtomic: 100_000_000n,
    invoiceTtlMs: 15 * 60 * 1000,
    ...over,
  };
  return d;
}

const post = (path, body) => new Request(`http://x${path}`, { method: 'POST', body: typeof body === 'string' ? body : JSON.stringify(body) });
const get = (path) => new Request(`http://x${path}`);

async function mkInvoice(d, extra = {}) {
  const r = await route(post('/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '1500000', label: 'Gecko Cafe', ...extra }), d);
  return { status: r.status, body: await r.json() };
}

test('create invoice: devnet USDC, random reference, QR round-trips through strict parser', async () => {
  const d = deps();
  const { status, body } = await mkInvoice(d, { memo: 'order-42' });
  assert.equal(status, 201);
  assert.match(body.id, /^[0-9a-f]{32}$/);
  assert.equal(body.mint, DEVNET_USDC);
  assert.equal(body.amount, '1.5');
  assert.equal(body.status, 'OPEN');
  const parsed = parseTransferRequest(body.qr, 'devnet');
  assert.equal(parsed.recipient, MERCHANT);
  assert.equal(parsed.amountAtomic, 1_500_000n);
  assert.equal(parsed.reference, body.reference);
  assert.equal(parsed.memo, 'order-42');
  const again = await mkInvoice(d);
  assert.notEqual(again.body.reference, body.reference);
});

test('create invoice rejects bad input and disabled network', async () => {
  const d = deps();
  for (const [extra, code] of [
    [{ network: 'mainnet' }, 'NETWORK_DISABLED'],
    [{ network: 'testnet' }, 'BAD_FIELD'],
    [{ recipient: 'nope' }, 'BAD_FIELD'],
    [{ amountAtomic: 1500000 }, 'BAD_FIELD'],
    [{ amountAtomic: '0' }, 'BAD_FIELD'],
    [{ amountAtomic: '01' }, 'BAD_FIELD'],
    [{ amountAtomic: '1.5' }, 'BAD_FIELD'],
    [{ amountAtomic: '100000001' }, 'AMOUNT_LIMIT'],
    [{ label: 'a\u202eb' }, 'BAD_FIELD'],
    [{ label: 'x'.repeat(65) }, 'BAD_FIELD'],
  ]) {
    const { status, body } = await mkInvoice(d, extra);
    assert.ok(status >= 400, JSON.stringify(extra));
    assert.equal(body.code, code, JSON.stringify(extra));
  }
  const r = await route(post('/v1/invoices', '{bad'), d);
  assert.equal((await r.json()).code, 'BAD_JSON');
  assert.equal(d.store.invoices.size, 0);
});

test('get invoice: found, unknown, malformed id, expiry is reported', async () => {
  const d = deps();
  const { body } = await mkInvoice(d);
  const r = await route(get(`/v1/invoices/${body.id}`), d);
  assert.equal(r.status, 200);
  assert.deepEqual(await r.json(), body);
  assert.equal((await route(get('/v1/invoices/' + '0'.repeat(32)), d)).status, 404);
  assert.equal((await route(get('/v1/invoices/../../etc'), d)).status, 404);
  d.advance(15 * 60 * 1000);
  assert.equal((await (await route(get(`/v1/invoices/${body.id}`), d)).json()).status, 'EXPIRED');
});

test('build direct USDC payment: unsigned v0, payer sole signer, terms from invoice, attempt stored', async () => {
  const d = deps();
  const { body: inv } = await mkInvoice(d);
  const r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: DEVNET_USDC }), d);
  const b = await r.json();
  assert.equal(r.status, 200, JSON.stringify(b));
  assert.equal(b.version, 0);
  assert.equal(b.reviewSummary.amountAtomic, '1500000');
  assert.equal(b.reviewSummary.reference, inv.reference);
  assert.equal(b.reviewSummary.ataRentLamports, 2039280);
  const tx = getTransactionDecoder().decode(Buffer.from(b.transactionBase64, 'base64'));
  const msg = getCompiledTransactionMessageDecoder().decode(tx.messageBytes);
  assert.equal(msg.version, 0);
  assert.equal(msg.header.numSignerAccounts, 1);
  assert.equal(msg.staticAccounts[0], PAYER);
  assert.ok(msg.staticAccounts.includes(inv.reference));
  assert.deepEqual(Object.values(tx.signatures), [null]);
  assert.equal(d.store.attempts.size, 1);
  assert.deepEqual(d.calls.map((c) => c.network), d.calls.map(() => 'devnet'));
  const byRef = await route(post('/v1/payments/build', { reference: inv.reference, payer: PAYER, inputMint: DEVNET_USDC }), d);
  assert.equal(byRef.status, 200);
  assert.equal((await byRef.json()).reviewSummary.reference, inv.reference);
  const unknownRef = await route(post('/v1/payments/build', { reference: MERCHANT, payer: PAYER, inputMint: DEVNET_USDC }), d);
  assert.equal(unknownRef.status, 404);
});

test('build refuses: swap mint, expired, unknown invoice, failed simulation', async () => {
  const d = deps();
  const { body: inv } = await mkInvoice(d);
  const SOL = 'So11111111111111111111111111111111111111112';
  let r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: SOL }), d);
  assert.equal((await r.json()).code, 'SWAP_DISABLED');
  r = await route(post('/v1/payments/build', { invoiceId: 'f'.repeat(32), payer: PAYER, inputMint: DEVNET_USDC }), d);
  assert.equal(r.status, 404);
  d.simResult = { value: { err: { InstructionError: [2, { Custom: 1 }] }, logs: ['Program log: Error: insufficient funds'] } };
  r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: DEVNET_USDC }), d);
  const j = await r.json();
  assert.equal(j.code, 'SIMULATION_FAILED');
  assert.equal(d.store.attempts.size, 0);
  d.simResult = undefined;
  d.advance(15 * 60 * 1000);
  r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: DEVNET_USDC }), d);
  assert.equal((await r.json()).code, 'INVOICE_EXPIRED');
});

test('existing merchant ATA: no create instruction, review says exists, rent 0', async () => {
  const d = deps({ merchantAtaExists: true });
  const { body: inv } = await mkInvoice(d);
  const b = await (await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: DEVNET_USDC }), d)).json();
  assert.equal(b.reviewSummary.merchantAtaExists, true);
  assert.equal(b.reviewSummary.ataRentLamports, 0);
  assert.equal(b.reviewSummary.instructionCount, 3); // 2 ComputeBudget + transfer (no memo, no ATA create)
  const tx = getTransactionDecoder().decode(Buffer.from(b.transactionBase64, 'base64'));
  const msg = getCompiledTransactionMessageDecoder().decode(tx.messageBytes);
  assert.ok(!msg.staticAccounts.includes('ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL'));
});

test('T002: production build route cannot reopen a paid invoice, even if a legacy deps flag or request field asks', async () => {
  for (const flag of [false, true]) {
    for (const ask of [false, true]) {
      const d = deps({ devnetDuplicateTest: flag });
      const { body: inv } = await mkInvoice(d);
      await d.store.setInvoiceStatus(inv.id, ['OPEN'], 'FINALIZED');
      const r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: DEVNET_USDC, duplicateTest: ask }), d);
      assert.equal(r.status, 409, `flag=${flag} ask=${ask}`);
    }
  }
});

test('T002: production build route rejects diagnostic variant requests on direct and swap paths', async () => {
  for (const walletDiag of [false, true]) {
    for (const inputMint of [DEVNET_USDC, 'So11111111111111111111111111111111111111112']) {
      const d = deps({ walletDiag });
      const { body: inv } = await mkInvoice(d);
      for (const diag of ['noMemoRef', 'noTransfer', 'noRef', 'noMemo']) {
        const r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint, diag }), d);
        assert.equal(r.status, 400, `walletDiag=${walletDiag} mint=${inputMint.slice(0, 4)} diag=${diag}`);
      }
    }
  }
});

// ---------------------------------------------------------------------------------------
// T005: bounded payload, fan-out, request rate, upstream timeouts/retries, sanitized logs
// ---------------------------------------------------------------------------------------
import { RateLimiter, LIMITS, httpRpc, httpJupiter, WALLET_ASSERT_CU_HEADROOM } from '../src/api.ts';

const SECRET_URL = 'https://mainnet.rpc.example/v2/SECRETKEY123?api-key=SECRETKEY123';

async function captureConsole(fn) {
  const lines = [];
  const orig = { error: console.error, warn: console.warn, log: console.log };
  const grab = (...a) => lines.push(a.map((x) => (typeof x === 'string' ? x : JSON.stringify(x))).join(' '));
  console.error = grab; console.warn = grab; console.log = grab;
  try { await fn(); } finally { Object.assign(console, orig); }
  return lines.join('\n');
}

test('T005 payload bound: multi-byte body over byte limit and oversized content-length are 413', async () => {
  const d = deps();
  const big = JSON.stringify({ network: 'devnet', recipient: MERCHANT, amountAtomic: '1', label: 'é'.repeat(3000) });
  assert.ok(big.length < LIMITS.maxBodyBytes && new TextEncoder().encode(big).length > LIMITS.maxBodyBytes);
  let r = await route(post('/v1/invoices', big), d);
  assert.equal(r.status, 413);
  assert.equal((await r.json()).code, 'BODY_TOO_LARGE');
  r = await route(new Request('http://x/v1/invoices', { method: 'POST', body: '{}', headers: { 'content-length': String(LIMITS.maxBodyBytes + 1) } }), d);
  assert.equal(r.status, 413);
  // injected limit
  const tiny = deps({ limits: { maxBodyBytes: 20 } });
  r = await route(post('/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '1500000' }), tiny);
  assert.equal(r.status, 413);
  assert.equal(d.store.invoices.size, 0);
  assert.equal((await mkInvoice(deps())).status, 201);
});

test('T005 rate limit: per-client window, 429 + Retry-After, /health exempt, window resets', async () => {
  const d = deps();
  d.rateLimiter = new RateLimiter({ max: 3, windowMs: 10_000 });
  const as = (ip) => new Request('http://x/v1/invoices/' + '0'.repeat(32), ip ? { headers: { 'cf-connecting-ip': ip } } : {});
  for (let i = 0; i < 3; i++) assert.equal((await route(as('1.1.1.1'), d)).status, 404);
  let r = await route(as('1.1.1.1'), d);
  assert.equal(r.status, 429);
  assert.equal((await r.json()).code, 'RATE_LIMITED');
  assert.equal(r.headers.get('retry-after'), '10');
  assert.equal((await route(as('2.2.2.2'), d)).status, 404, 'other client unaffected');
  assert.equal((await route(get('/health'), d)).status, 200, 'health exempt');
  d.advance(4_000);
  assert.equal(r = await route(as('1.1.1.1'), d), r);
  assert.equal(r.headers.get('retry-after'), '6');
  assert.equal(r.status, 429);
  d.advance(6_000);
  assert.equal((await route(as('1.1.1.1'), d)).status, 404, 'window reset');
  // missing header shares the "unknown" bucket
  const d2 = deps({ rateLimiter: new RateLimiter({ max: 1, windowMs: 1000 }) });
  assert.equal((await route(as(null), d2)).status, 404);
  assert.equal((await route(as(null), d2)).status, 429);
});

test('T005 rate limiter memory is bounded', () => {
  const rl = new RateLimiter({ max: 1, windowMs: 1000, maxKeys: 50 });
  for (let i = 0; i < 500; i++) rl.hit(`ip${i}`, 0);
  assert.ok(rl.size <= 50);
});

function fakeMarket(seen) {
  return {
    async snapshot(mints) {
      seen.push(mints);
      return {
        source: 'coingecko-onchain-simple-token-price', network: 'solana', plan: 'pro', observedAt: new Date(0).toISOString(), stale: false, ageSec: 0,
        attribution: { text: 't', url: 'u' },
        tokens: mints.map((address) => ({ address, priceUsd: '1', marketCapUsd: null, volume24hUsd: null, priceChange24hPct: '0', reserveUsd: '1000000', lastTradeAt: null, lastTradeAgeSec: 1, missing: [] })),
      };
    },
  };
}

test('T005 quote fan-out: /v1/options mints capped with typed error, subset limits market lookups', async () => {
  const seen = [];
  const d = deps({ market: fakeMarket(seen) });
  const { body: inv } = await mkInvoice(d);
  const SOL = 'So11111111111111111111111111111111111111112';
  const many = Array.from({ length: LIMITS.maxOptionMints + 1 }, () => SOL);
  let r = await route(post('/v1/options', { invoiceId: inv.id, mints: many }), d);
  assert.equal(r.status, 400);
  assert.equal((await r.json()).code, 'TOO_MANY_MINTS');
  assert.equal(seen.length, 0, 'no upstream work before the cap check');
  r = await route(post('/v1/options', { invoiceId: inv.id, mints: ['nope'] }), d);
  assert.equal((await r.json()).code, 'BAD_FIELD');
  r = await route(post('/v1/options', { invoiceId: inv.id, mints: SOL }), d);
  assert.equal(r.status, 400);
  r = await route(post('/v1/options', { invoiceId: inv.id, mints: [SOL] }), d);
  assert.equal(r.status, 200);
  assert.equal((await r.json()).options.length, 2); // USDC always + SOL
  assert.equal(seen[0].length, 2);
  // default (no mints) behavior unchanged: all candidates
  r = await route(post('/v1/options', { invoiceId: inv.id }), d);
  assert.equal((await r.json()).options.length, 5);
  // injected cap
  const d2 = deps({ market: fakeMarket([]), limits: { maxOptionMints: 1 } });
  const { body: inv2 } = await mkInvoice(d2);
  r = await route(post('/v1/options', { invoiceId: inv2.id, mints: [SOL, SOL] }), d2);
  assert.equal((await r.json()).code, 'TOO_MANY_MINTS');
});

function seqFetch(steps, seen = []) {
  return async (url, init) => {
    seen.push({ url, init });
    const s = steps.shift();
    if (s === 'hang') return new Promise((_, rej) => init.signal.addEventListener('abort', () => rej(new DOMException('timed out', 'TimeoutError'))));
    if (s === 'throw') throw new Error(`connect ECONNREFUSED ${SECRET_URL}`);
    if (typeof s === 'number') return new Response(s === 200 ? JSON.stringify({ result: 'ok' }) : `echo ${SECRET_URL}`, { status: s });
    throw new Error('no step');
  };
}

test('T005 RPC client: timeout signal, fixed bounded backoff, no retry on 4xx, typed errors', async () => {
  const sleeps = [];
  const sleep = async (ms) => { sleeps.push(ms); };
  const mk = (steps, extra = {}) => httpRpc({ devnet: SECRET_URL, mainnet: SECRET_URL }, { sleep, timeoutMs: 20, retryDelaysMs: [5, 7], ...extra, fetchImpl: seqFetch(steps, extra.seen) });
  const seen = [];
  assert.equal(await mk([503, 429, 200], { seen }).call('devnet', 'getLatestBlockhash', []), 'ok');
  assert.deepEqual(sleeps, [5, 7]);
  assert.ok(seen.every((s) => s.init.signal instanceof AbortSignal));
  // retries exhausted -> typed 502 RPC_HTTP after exactly 3 calls
  sleeps.length = 0;
  let steps = [503, 503, 503, 200];
  await assert.rejects(mk(steps).call('devnet', 'm', []), (e) => e.code === 'RPC_HTTP' && e.status === 502);
  assert.equal(steps.length, 1, 'stopped after 1 + 2 retries');
  // 4xx other than 429: no retry
  sleeps.length = 0;
  steps = [400, 200];
  await assert.rejects(mk(steps).call('devnet', 'm', []), (e) => e.code === 'RPC_HTTP');
  assert.equal(steps.length, 1);
  assert.deepEqual(sleeps, []);
  // timeout -> 504 RPC_TIMEOUT, retried with the same fixed delays
  sleeps.length = 0;
  await assert.rejects(mk(['hang', 'hang', 'hang']).call('devnet', 'm', []), (e) => e.code === 'RPC_TIMEOUT' && e.status === 504);
  assert.deepEqual(sleeps, [5, 7]);
  // network error -> 502 RPC_UNREACHABLE
  await assert.rejects(mk(['throw', 'throw', 'throw']).call('devnet', 'm', []), (e) => e.code === 'RPC_UNREACHABLE' && e.status === 502 && !JSON.stringify(e.detail ?? '').includes('SECRET'));
  // retry count is hard-capped even if configured larger
  sleeps.length = 0;
  steps = Array(20).fill(503);
  await assert.rejects(mk(steps, { retryDelaysMs: [1, 1, 1, 1, 1, 1, 1, 1] }).call('devnet', 'm', []));
  assert.ok(20 - steps.length <= 1 + LIMITS.maxRetries);
  assert.ok(sleeps.length <= LIMITS.maxRetries);
});

test('T005 Jupiter client: timeout, bounded retry, typed errors', async () => {
  const sleeps = [];
  const sleep = async (ms) => { sleeps.push(ms); };
  const steps = [429, 200];
  const j = httpJupiter('https://jup.test/swap/v1', { fetchImpl: seqFetch(steps), sleep, timeoutMs: 20, retryDelaysMs: [3] });
  assert.deepEqual(await j.quote({ a: 'b' }), { result: 'ok' });
  assert.deepEqual(sleeps, [3]);
  const j2 = httpJupiter('https://jup.test/swap/v1', { fetchImpl: seqFetch(['hang', 'hang']), sleep, timeoutMs: 20, retryDelaysMs: [3] });
  await assert.rejects(j2.swapInstructions({}), (e) => e.code === 'JUPITER_TIMEOUT' && e.status === 504);
  const j3 = httpJupiter('https://jup.test/swap/v1', { fetchImpl: seqFetch([400, 200]), sleep, retryDelaysMs: [3] });
  await assert.rejects(j3.quote({}), (e) => e.code === 'JUPITER_HTTP');
});

test('T005 logs are sanitized: RPC URL, key, upstream body, request body never reach console', async () => {
  const sleep = async () => {};
  const out = await captureConsole(async () => {
    for (const steps of [['throw', 'throw', 'throw'], [503, 503, 503], [400], ['hang', 'hang', 'hang']]) {
      const rpc = httpRpc({ devnet: SECRET_URL, mainnet: SECRET_URL }, { sleep, timeoutMs: 10, retryDelaysMs: [1, 1], fetchImpl: seqFetch(steps) });
      await rpc.call('devnet', 'getAccountInfo', [MERCHANT]).catch(() => {});
    }
    const jup = httpJupiter('https://jup.test/swap/v1', { fetchImpl: seqFetch([500, 500]), sleep, retryDelaysMs: [1] });
    await jup.quote({ inputMint: PAYER }).catch(() => {});
    // unknown error inside a route handler whose message embeds the secret
    const d = deps();
    d.store.getInvoice = async () => { throw new Error(`boom ${SECRET_URL} payer=${PAYER}`); };
    const r = await route(post('/v1/payments/build', { invoiceId: 'a'.repeat(32), payer: PAYER, inputMint: DEVNET_USDC }), d);
    assert.equal(r.status, 500);
    assert.ok(!JSON.stringify(await r.json()).includes('SECRET'));
  });
  assert.ok(out.length > 0, 'something is logged');
  for (const bad of ['SECRET', 'rpc.example', 'api-key', 'https://', MERCHANT, PAYER, 'echo ']) {
    assert.ok(!out.includes(bad), `log leaked ${bad}:\n${out}`);
  }
});

// --- T007: create range / expiry / old rows ----------------------------------------------

test('T007 amount range: 9999 and 20000001 refused, 10000 and 20000000 accepted (atomic, inclusive)', async () => {
  const d = deps();
  for (const [atomic, ok] of [['9999', false], ['10000', true], ['10001', true], ['20000000', true], ['20000001', false]]) {
    const { status, body } = await mkInvoice(d, { amountAtomic: atomic });
    if (ok) {
      assert.equal(status, 201, atomic);
      assert.equal(body.amountAtomic, atomic);
      assert.equal(parseTransferRequest(body.qr, 'devnet').amountAtomic, BigInt(atomic));
    } else {
      assert.equal(status, 400, atomic);
      assert.equal(body.code, 'AMOUNT_LIMIT', atomic);
    }
  }
  assert.equal(d.store.invoices.size, 3, 'refused amounts store nothing');
});

test('T007 range detail tells the client the product bounds', async () => {
  const d = deps();
  const low = await mkInvoice(d, { amountAtomic: '9999' });
  assert.deepEqual(low.body.detail, { min: '10000', max: '20000000' });
  const high = await mkInvoice(d, { amountAtomic: '20000001' });
  assert.deepEqual(high.body.detail, { min: '10000', max: '20000000' });
});

test('T007 lower deployment caps are never bypassed by the product range', async () => {
  const d = deps({ maxAmountAtomic: 50_000n });
  assert.equal((await mkInvoice(d, { amountAtomic: '50000' })).status, 201);
  const over = await mkInvoice(d, { amountAtomic: '50001' });
  assert.equal(over.status, 400);
  assert.equal(over.body.code, 'AMOUNT_LIMIT');
  assert.deepEqual(over.body.detail, { min: '10000', max: '50000' });

  const m = deps({ allowedNetworks: ['devnet', 'mainnet'], maxMainnetAmountAtomic: 30_000n });
  assert.equal((await mkInvoice(m, { network: 'mainnet', amountAtomic: '30000' })).status, 201);
  const mainOver = await mkInvoice(m, { network: 'mainnet', amountAtomic: '30001' });
  assert.equal(mainOver.status, 400);
  assert.equal(mainOver.body.code, 'AMOUNT_LIMIT');
  assert.equal(mainOver.body.detail.max, '30000');
  // same amount on devnet is not subject to the mainnet cap
  assert.equal((await mkInvoice(m, { amountAtomic: '30001' })).status, 201);

  // release cap raised to the product maximum: exactly 20 USDC, no more
  const full = deps({ allowedNetworks: ['mainnet'], maxMainnetAmountAtomic: 20_000_000n });
  assert.equal((await mkInvoice(full, { network: 'mainnet', amountAtomic: '20000000' })).status, 201);
  assert.equal((await mkInvoice(full, { network: 'mainnet', amountAtomic: '20000001' })).body.code, 'AMOUNT_LIMIT');
});

test('T007 expiry: default 600 s, bounded expirySeconds, absolute deadline computed by the Worker', async () => {
  const d = deps({ invoiceTtlMs: undefined });
  const def = await mkInvoice(d);
  assert.equal(Date.parse(def.body.expiresAt) - Date.parse(def.body.createdAt), 600_000);

  for (const [secs, ms] of [[60, 60_000], [600, 600_000], [900, 900_000], [86_400, 86_400_000]]) {
    const { status, body } = await mkInvoice(d, { expirySeconds: secs });
    assert.equal(status, 201, String(secs));
    assert.equal(Date.parse(body.expiresAt) - Date.parse(body.createdAt), ms, String(secs));
  }
  for (const bad of [0, 59, 86_401, -1, 1.5, '600', null, Number.NaN, 1e12]) {
    const { status, body } = await mkInvoice(d, { expirySeconds: bad });
    assert.equal(status, 400, String(bad));
    assert.equal(body.code, 'BAD_FIELD', String(bad));
    assert.equal(body.detail, 'expirySeconds', String(bad));
  }
});

test('T007 expiry is honoured: OPEN projects to EXPIRED at the deadline and build refuses', async () => {
  const d = deps();
  const { body } = await mkInvoice(d, { expirySeconds: 60 });
  d.advance(59_999);
  assert.equal((await (await route(get(`/v1/invoices/${body.id}`), d)).json()).status, 'OPEN');
  d.advance(1);
  assert.equal((await (await route(get(`/v1/invoices/${body.id}`), d)).json()).status, 'EXPIRED');
  const r = await route(post('/v1/payments/build', { invoiceId: body.id, payer: PAYER, inputMint: DEVNET_USDC }), d);
  assert.equal((await r.json()).code, 'INVOICE_EXPIRED');
});

test('T007 old rows: invoices stored before the range/expiry change stay readable and buildable', async () => {
  const d = deps();
  // POC-era row: 0.005 USDC (below the new minimum), 15 min lifetime, created 1 min ago
  const createdAt = d.now() - 60_000;
  const old = {
    id: 'ab'.repeat(16), network: 'devnet', reference: '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU', recipient: MERCHANT,
    mint: DEVNET_USDC, amountAtomic: 5000n, label: 'old', memo: null, createdAt, expiresAt: createdAt + 900_000, status: 'OPEN',
  };
  await d.store.insertInvoice(old);
  const got = await route(get(`/v1/invoices/${old.id}`), d);
  assert.equal(got.status, 200);
  const view = await got.json();
  assert.equal(view.amountAtomic, '5000', 'terms are not rewritten to fit the new range');
  assert.equal(Date.parse(view.expiresAt), createdAt + 900_000, 'old deadline is kept');
  assert.equal(parseTransferRequest(view.qr, 'devnet').amountAtomic, 5000n);
  const built = await route(post('/v1/payments/build', { invoiceId: old.id, payer: PAYER, inputMint: DEVNET_USDC }), d);
  assert.equal(built.status, 200, 'an old open invoice can still be paid');
  // new creation still enforces the minimum
  assert.equal((await mkInvoice(d, { amountAtomic: '5000' })).body.code, 'AMOUNT_LIMIT');
});

test('T007 changing deployment TTL default does not move stored invoices', async () => {
  const d = deps({ invoiceTtlMs: 900_000 });
  const { body } = await mkInvoice(d);
  const same = { ...d, invoiceTtlMs: 60_000 };
  const again = await (await route(get(`/v1/invoices/${body.id}`), same)).json();
  assert.equal(again.expiresAt, body.expiresAt);
  assert.equal(again.amountAtomic, body.amountAtomic);
});

// ---------------------------------------------------------------------------------------
// Direct path sets its own ComputeBudget so wallets keep it (no wallet-added fee, no second review)
// ---------------------------------------------------------------------------------------
const CB_PROGRAM = 'ComputeBudget111111111111111111111111111111';
function decodeIxs(b64) {
  const tx = getTransactionDecoder().decode(Buffer.from(b64, 'base64'));
  const msg = getCompiledTransactionMessageDecoder().decode(tx.messageBytes);
  return msg.instructions.map((ix) => ({ program: msg.staticAccounts[ix.programAddressIndex], data: Buffer.from(ix.data ?? []) }));
}
const le = (buf, off, n) => { let v = 0n; for (let i = 0; i < n; i++) v |= BigInt(buf[off + i]) << BigInt(8 * i); return v; };

async function buildDirect(d) {
  const { body: inv } = await mkInvoice(d);
  const r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: DEVNET_USDC }), d);
  return { status: r.status, b: await r.json() };
}

test('direct build: own ComputeBudget (limit then price) first, transfer still last, fee in review', async () => {
  const d = deps();
  const { status, b } = await buildDirect(d);
  assert.equal(status, 200, JSON.stringify(b));
  const ixs = decodeIxs(b.transactionBase64);
  assert.equal(ixs[0].program, CB_PROGRAM); assert.equal(ixs[0].data[0], 2);
  assert.equal(ixs[1].program, CB_PROGRAM); assert.equal(ixs[1].data[0], 3);
  assert.equal(ixs.filter((x) => x.program === CB_PROGRAM).length, 2);
  assert.equal(ixs[ixs.length - 1].program, 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA');
  const limit = le(ixs[0].data, 1, 4);
  const price = le(ixs[1].data, 1, 8);
  assert.equal(limit, BigInt(Math.ceil(19995 * 1.15) + 5000 + WALLET_ASSERT_CU_HEADROOM)); // simulated units + margin, not the 200k default
  const fee = (limit * price + 999_999n) / 1_000_000n;
  assert.equal(b.reviewSummary.computeUnitLimit, Number(limit));
  assert.equal(b.reviewSummary.computeUnitPriceMicroLamports, price.toString());
  assert.equal(b.reviewSummary.priorityFeeLamports, fee.toString());
  assert.ok(fee > 0n && fee <= 5000n, `fee ${fee}`);
});

test('direct build: price follows recent prioritization fees (median), clamped to the fee ceiling', async () => {
  const mk = (fees) => {
    const d = deps();
    const base = d.rpc.call;
    d.rpc.call = async (n, m, p) => (m === 'getRecentPrioritizationFees' ? fees.map((f, i) => ({ slot: i, prioritizationFee: f })) : base(n, m, p));
    return d;
  };
  const priceOf = async (d) => le(decodeIxs((await buildDirect(d)).b.transactionBase64)[1].data, 1, 8);
  assert.equal(await priceOf(mk([100_000, 100_000, 100_000, 100_000, 100_000])), 100_000n);
  const limit = BigInt(Math.ceil(19995 * 1.15) + 5000 + WALLET_ASSERT_CU_HEADROOM);
  const high = await priceOf(mk([900_000_000, 900_000_000, 900_000_000]));
  assert.ok((limit * high) / 1_000_000n <= 5000n, 'fee ceiling holds');
  const low = await priceOf(mk([0, 0, 0, 0]));
  assert.equal(low, 20_000n, 'floor when the network is quiet');
});

test('direct build: RPC fee lookup failure falls back to the floor, never blocks the payment', async () => {
  const d = deps(); // fake RPC throws on getRecentPrioritizationFees
  const { status, b } = await buildDirect(d);
  assert.equal(status, 200);
  assert.equal(le(decodeIxs(b.transactionBase64)[1].data, 1, 8), 20_000n);
});
