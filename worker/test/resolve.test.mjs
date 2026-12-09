import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { route } from '../src/api.ts';
import { MemoryStore } from '../src/store.ts';
import { encodeTransferRequest, parseTransferRequest } from '../src/solanaPay.ts';
import { getBase58Decoder, getAddressDecoder } from '@solana/kit';

const MERCHANT = '9WzDXwBbmkg8ZTbNMqUxvQRAyrZzDsGYdLVL9zYtAWWM';
const OTHER = 'G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y';
const PAYER = OTHER;
const DEVNET_USDC = '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU';
const MAINNET_USDC = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v';
const BH = getBase58Decoder().decode(new Uint8Array(32).fill(7));

function deps(over = {}) {
  let t = 1_800_000_000_000;
  const d = {
    store: new MemoryStore(),
    rpc: {
      async call(_n, method) {
        if (method === 'getLatestBlockhash') return { value: { blockhash: BH, lastValidBlockHeight: 1000 } };
        if (method === 'getAccountInfo') return { value: null };
        if (method === 'getMinimumBalanceForRentExemption') return 2039280;
        if (method === 'simulateTransaction') return { value: { err: null, unitsConsumed: 19995, logs: [] } };
        throw new Error(method);
      },
    },
    now: () => t,
    advance: (ms) => { t += ms; },
    randomBytes: (n) => new Uint8Array(randomBytes(n)),
    allowedNetworks: ['devnet'],
    maxAmountAtomic: 100_000_000n,
    ...over,
  };
  return d;
}

const post = (path, body) => new Request(`http://x${path}`, { method: 'POST', body: typeof body === 'string' ? body : JSON.stringify(body) });
const get = (path) => new Request(`http://x${path}`);
const newRef = () => getAddressDecoder().decode(new Uint8Array(randomBytes(32)));

function uri(over = {}) {
  return encodeTransferRequest({
    recipient: MERCHANT, mint: DEVNET_USDC, amountAtomic: 1_500_000n, reference: newRef(), label: 'Cafe', message: null, memo: null, ...over,
  }, 'devnet');
}

async function resolve(d, u, network = 'devnet') {
  const r = await route(post('/v1/invoices/resolve', { network, uri: u }), d);
  return { status: r.status, body: await r.json() };
}

test('T011 unknown reference is imported: external origin, exact terms, server TTL, not merchant-verified', async () => {
  const d = deps();
  const u = uri({ amountAtomic: 10_001n, memo: 'order-7' });
  const { status, body } = await resolve(d, u);
  const p = parseTransferRequest(u, 'devnet');
  assert.equal(status, 201);
  assert.match(body.id, /^[0-9a-f]{32}$/);
  assert.equal(body.origin, 'external');
  assert.equal(body.reference, p.reference, 'the original reference is kept');
  assert.equal(body.recipient, MERCHANT);
  assert.equal(body.mint, DEVNET_USDC);
  assert.equal(body.amountAtomic, '10001');
  assert.equal(body.amount, '0.010001');
  assert.equal(body.memo, 'order-7');
  assert.equal(body.status, 'OPEN');
  assert.equal(Date.parse(body.expiresAt) - Date.parse(body.createdAt), 600_000, 'GeckoTap processing deadline, default 600 s');
  assert.equal(parseTransferRequest(body.qr, 'devnet').amountAtomic, 10_001n);
});

test('T011 retry of the same link returns the same invoice and does not extend expiry', async () => {
  const d = deps();
  const u = uri();
  const first = await resolve(d, u);
  d.advance(120_000);
  const again = await resolve(d, u);
  assert.equal(again.status, 200);
  assert.equal(again.body.id, first.body.id);
  assert.equal(again.body.origin, 'external');
  assert.equal(again.body.expiresAt, first.body.expiresAt);
  assert.equal(again.body.createdAt, first.body.createdAt);
  assert.equal(d.store.invoices.size, 1);
  d.advance(600_000);
  const late = await resolve(d, u);
  assert.equal(late.body.status, 'EXPIRED', 'a late retry never reopens or extends the invoice');
  assert.equal(late.body.expiresAt, first.body.expiresAt);
});

test('T011 TTL default change does not move an imported invoice', async () => {
  const d = deps({ invoiceTtlMs: 900_000 });
  const u = uri();
  const first = await resolve(d, u);
  assert.equal(Date.parse(first.body.expiresAt) - Date.parse(first.body.createdAt), 900_000);
  const again = await resolve({ ...d, invoiceTtlMs: 60_000 }, u);
  assert.equal(again.body.expiresAt, first.body.expiresAt);
});

test('T011 known native reference with matching terms: same invoice, native origin, expiry untouched', async () => {
  const d = deps();
  const created = await (await route(post('/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '100000', memo: 'm1' }), d)).json();
  d.advance(30_000);
  const r = await resolve(d, created.qr);
  assert.equal(r.status, 200);
  assert.equal(r.body.id, created.id);
  assert.equal(r.body.origin, 'native');
  assert.equal(r.body.expiresAt, created.expiresAt);
  assert.equal(d.store.invoices.size, 1);
});

test('T011 known reference with different terms: 409, stored terms never substituted', async () => {
  const d = deps();
  const created = await (await route(post('/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '100000', memo: 'm1' }), d)).json();
  const ref = created.reference;
  const variants = {
    amount: uri({ reference: ref, amountAtomic: 100_001n, memo: 'm1' }),
    recipient: uri({ reference: ref, recipient: OTHER, amountAtomic: 100_000n, memo: 'm1' }),
    memo: uri({ reference: ref, amountAtomic: 100_000n, memo: 'other' }),
    memoMissing: uri({ reference: ref, amountAtomic: 100_000n, memo: null }),
  };
  for (const [name, u] of Object.entries(variants)) {
    const r = await resolve(d, u);
    assert.equal(r.status, 409, name);
    assert.equal(r.body.code, 'TERMS_MISMATCH', name);
    assert.equal(r.body.id, undefined, `${name}: no stored terms leak into the error`);
  }
  const stored = d.store.invoices.get(created.id);
  assert.equal(stored.amountAtomic, 100_000n);
  assert.equal(stored.recipient, MERCHANT);
  assert.equal(stored.memo, 'm1');
  assert.equal(d.store.invoices.size, 1);
});

test('T011 same reference on another network is a mismatch, never a second invoice', async () => {
  const d = deps({ allowedNetworks: ['devnet', 'mainnet'] });
  const created = await (await route(post('/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '100000' }), d)).json();
  const mainnetUri = encodeTransferRequest({ recipient: MERCHANT, mint: MAINNET_USDC, amountAtomic: 100_000n, reference: created.reference, label: null, message: null, memo: null }, 'mainnet');
  const r = await resolve(d, mainnetUri, 'mainnet');
  assert.equal(r.status, 409);
  assert.equal(r.body.code, 'TERMS_MISMATCH');
  assert.equal(d.store.invoices.size, 1);
});

test('T011 concurrent resolve of one new link creates exactly one invoice', async () => {
  const d = deps();
  const u = uri();
  const all = await Promise.all(Array.from({ length: 6 }, () => resolve(d, u)));
  assert.equal(new Set(all.map((x) => x.body.id)).size, 1);
  assert.equal(new Set(all.map((x) => x.body.expiresAt)).size, 1);
  assert.ok(all.every((x) => x.status === 200 || x.status === 201));
  assert.equal(all.filter((x) => x.status === 201).length, 1, 'only the winner inserts');
  assert.equal(d.store.invoices.size, 1);
});

test('T011 concurrent resolve racing with different terms: loser gets 409, one stored invoice', async () => {
  const d = deps();
  const ref = newRef();
  const a = uri({ reference: ref, amountAtomic: 200_000n });
  const b = uri({ reference: ref, amountAtomic: 200_001n });
  const [ra, rb] = await Promise.all([resolve(d, a), resolve(d, b)]);
  assert.deepEqual([ra.status, rb.status].sort(), [201, 409]);
  assert.equal(d.store.invoices.size, 1);
});

test('T011 unsupported and malformed requests: 400, nothing created, nothing fetched', async () => {
  const d = deps();
  const realFetch = globalThis.fetch;
  let fetched = 0;
  globalThis.fetch = async () => { fetched++; throw new Error('no network allowed'); };
  try {
    const good = uri();
    const cases = {
      TRANSACTION_REQUEST_UNSUPPORTED: 'solana:https://merchant.example/pay',
      NOT_SOLANA_URL: 'https://example.com/pay',
      MISSING_REFERENCE: `solana:${MERCHANT}?amount=1&spl-token=${DEVNET_USDC}`,
      MISSING_AMOUNT: `solana:${MERCHANT}?spl-token=${DEVNET_USDC}&reference=${newRef()}`,
      MISSING_SPL_TOKEN: `solana:${MERCHANT}?amount=1&reference=${newRef()}`,
      MINT_NOT_ALLOWED: `solana:${MERCHANT}?amount=1&spl-token=${MAINNET_USDC}&reference=${newRef()}`,
      MULTIPLE_REFERENCES: `${good}&reference=${newRef()}`,
      BAD_RECIPIENT: `solana:notakey?amount=1&spl-token=${DEVNET_USDC}&reference=${newRef()}`,
      UNKNOWN_PARAM: `${good}&extra=1`,
      DUPLICATE_PARAM: `${good}&amount=2`,
      BAD_AMOUNT: `solana:${MERCHANT}?amount=0.0000001&spl-token=${DEVNET_USDC}&reference=${newRef()}`,
    };
    for (const [code, u] of Object.entries(cases)) {
      const r = await resolve(d, u);
      assert.equal(r.status, 400, code);
      assert.equal(r.body.code, code, code);
    }
    for (const bad of [undefined, null, 5, {}, '', 'x'.repeat(3000)]) {
      const r = await route(post('/v1/invoices/resolve', { network: 'devnet', uri: bad }), d);
      assert.equal(r.status, 400);
    }
    assert.equal((await route(post('/v1/invoices/resolve', { network: 'mainnet', uri: good }), d)).status, 403, 'disabled network');
    assert.equal((await route(post('/v1/invoices/resolve', { network: 'solana', uri: good }), d)).status, 400);
    assert.equal(d.store.invoices.size, 0);
    assert.equal(d.store.attempts.size, 0);
    assert.equal(fetched, 0);
  } finally {
    globalThis.fetch = realFetch;
  }
});

test('T011 amount range and deployment caps apply to imported requests', async () => {
  const d = deps({ maxAmountAtomic: 5_000_000n });
  for (const [atomic, ok] of [[9_999n, false], [10_000n, true], [5_000_000n, true], [5_000_001n, false], [20_000_001n, false]]) {
    const r = await resolve(d, uri({ amountAtomic: atomic }));
    assert.equal(r.status, ok ? 201 : 400, String(atomic));
    if (!ok) assert.equal(r.body.code, 'AMOUNT_LIMIT', String(atomic));
  }
});

test('T011 label and memo are bounded like created invoices', async () => {
  const d = deps();
  assert.equal((await resolve(d, uri({ label: 'x'.repeat(65) }))).body.detail, 'label');
  assert.equal((await resolve(d, uri({ memo: 'y'.repeat(65) }))).body.detail, 'memo');
  assert.equal(d.store.invoices.size, 0);
});

test('T011 an imported invoice is payable through the normal build route (by reference)', async () => {
  const d = deps();
  const r = await resolve(d, uri({ amountAtomic: 10_001n }));
  const built = await route(post('/v1/payments/build', { reference: r.body.reference, payer: PAYER, inputMint: DEVNET_USDC }), d);
  assert.equal(built.status, 200);
  assert.equal((await built.json()).reviewSummary.amountAtomic, '10001');
});

test('T011 created invoices expose native origin; rows stored before origin existed read as native', async () => {
  const d = deps();
  const created = await (await route(post('/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '100000' }), d)).json();
  assert.equal(created.origin, 'native');
  const createdAt = d.now();
  await d.store.insertInvoice({
    id: 'cd'.repeat(16), network: 'devnet', reference: newRef(), recipient: MERCHANT, mint: DEVNET_USDC, amountAtomic: 20_000n,
    label: null, memo: null, createdAt, expiresAt: createdAt + 600_000, status: 'OPEN',
  });
  const view = await (await route(get(`/v1/invoices/${'cd'.repeat(16)}`), d)).json();
  assert.equal(view.origin, 'native');
});
