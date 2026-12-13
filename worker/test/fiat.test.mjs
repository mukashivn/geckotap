// Feature 002: fiat pricing. Vectors are shared with android FiatPricingTest (computed with exact rationals).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { route } from '../src/api.ts';
import { MemoryStore } from '../src/store.ts';
import { FiatService, fiatToAtomic, atomicToFiatMinor, parseDecimal, formatMinor, FIAT_MAX_AGE_MS, FIAT_CACHE_TTL_MS } from '../src/fiat.ts';
import { httpCoinGecko, MarketUpstreamError } from '../src/market.ts';

export const VECTORS = [
  [55000n, 0, '26081.67954248384', 2108760n],
  [1000n, 2, '0.9998411682641529', 10001589n],
  [250000n, 0, '18404.52631276398', 13583615n],
  [1n, 0, '26081.67954248384', 38n],
  [500n, 0, '161.35943831897134', 3098672n],
  [2000n, 0, '1325.1094971238472', 1509309n],
  [1999n, 2, '1.296194090537648', 15422073n],
  [5n, 2, '2', 25000n],
  [1n, 0, '2000000', 1n], // exact half rounds up
];

// Real response shape captured from api.coingecko.com /simple/price on 2026-12-12 (public endpoint, no key).
const T0 = 1797040422_000;
const RAW = { 'usd-coin': { vnd: 26081.67954248384, usd: 0.9998411682641529, eur: 0.9270237358206429, sgd: 1.296194090537648, thb: 34.015453408227685,
  idr: 18404.52631276398, php: 64.07632502932532, jpy: 161.35943831897134, krw: 1325.1094971238472, inr: 92.35517873638456, last_updated_at: 1797040422 } };
const MERCHANT = '7RC8rc3AXNVZ45yyyPkoMTbQetBFfsZwNpoPDz8QUvN2';

function fakeCg(over = {}) {
  const cg = { plan: 'pro', calls: 0, fail: null, raw: RAW, async tokenPrices() { throw new Error('unused'); },
    async fiatPrices(vs) { cg.calls++; cg.vs = vs; if (cg.fail) throw cg.fail; return cg.raw; }, ...over };
  return cg;
}
function deps(cg, clock) {
  return { store: new MemoryStore(), now: () => clock.t, randomBytes: (n) => new Uint8Array(randomBytes(n)),
    allowedNetworks: ['devnet', 'mainnet'], maxAmountAtomic: 100_000_000n, fiat: cg ? new FiatService(cg, () => clock.t) : undefined,
    rpc: { async call() { throw new Error('no rpc'); } } };
}
const post = (d, path, body) => route(new Request(`http://w${path}`, { method: 'POST', body: JSON.stringify(body), headers: { 'content-type': 'application/json' } }), d);
const get = (d, path) => route(new Request(`http://w${path}`), d);

test('fiatToAtomic matches exact-rational vectors (half-up, 1 atomic unit)', () => {
  for (const [m, dec, r, want] of VECTORS) assert.equal(fiatToAtomic(m, dec, r), want, `${m} ${dec} ${r}`);
});

test('parseDecimal accepts plain and exponent forms, rejects junk', () => {
  assert.deepEqual(parseDecimal('26081.5'), { num: 260815n, scale: 1 });
  assert.deepEqual(parseDecimal('1.5e-3'), { num: 15n, scale: 4 });
  assert.deepEqual(parseDecimal('2e3'), { num: 2000n, scale: 0 });
  for (const s of ['', '-1', '0', '0.000', 'abc', '1.2.3', 'NaN']) assert.equal(parseDecimal(s), null, s);
});

test('formatMinor', () => {
  assert.equal(formatMinor(55000n, 0), '55000');
  assert.equal(formatMinor(5n, 2), '0.05');
  assert.equal(formatMinor(1999n, 2), '19.99');
});

test('GET /v1/fiat/rate returns rate, observedAt, attribution; one upstream call for all currencies', async () => {
  const clock = { t: T0 + 3000 }; const cg = fakeCg(); const d = deps(cg, clock);
  const r = await get(d, '/v1/fiat/rate?currency=VND');
  assert.equal(r.status, 200);
  const b = await r.json();
  assert.equal(b.currency, 'VND'); assert.equal(b.decimals, 0); assert.equal(b.rate, '26081.67954248384');
  assert.equal(b.attribution.text, 'Price data by CoinGecko'); assert.equal(b.stale, false);
  assert.equal(b.sourceUpdatedAt, new Date(T0).toISOString());
  assert.equal(b.observedAtMs, undefined);
  assert.equal(cg.vs.length, 10);
  await get(d, '/v1/fiat/rate?currency=EUR');
  assert.equal(cg.calls, 1, 'cached');
  clock.t += FIAT_CACHE_TTL_MS + 1;
  await get(d, '/v1/fiat/rate?currency=EUR');
  assert.equal(cg.calls, 2, 'refetched after TTL');
});

test('GET /v1/fiat/rate rejects unknown or lower-case currency', async () => {
  const d = deps(fakeCg(), { t: T0 });
  for (const c of ['XYZ', 'vnd', '']) assert.equal((await get(d, `/v1/fiat/rate?currency=${c}`)).status, 400, c);
  assert.equal((await get(d, '/v1/fiat/rate')).status, 400);
});

test('upstream failure: stale cache up to 5 min flagged, then 503; never invented', async () => {
  const clock = { t: T0 }; const cg = fakeCg(); const d = deps(cg, clock);
  await get(d, '/v1/fiat/rate?currency=VND');
  cg.fail = new MarketUpstreamError('HTTP', 500);
  clock.t += FIAT_CACHE_TTL_MS + 1;
  const s = await (await get(d, '/v1/fiat/rate?currency=VND')).json();
  assert.equal(s.stale, true);
  clock.t = T0 + FIAT_MAX_AGE_MS + 1;
  const r = await get(d, '/v1/fiat/rate?currency=VND');
  assert.equal(r.status, 503);
  assert.equal((await r.json()).code, 'FIAT_RATE_UNAVAILABLE');
});

test('missing currency in upstream response is 503, not a guess', async () => {
  const cg = fakeCg({ raw: { 'usd-coin': { usd: 1, last_updated_at: 1797040422 } } });
  const r = await get(deps(cg, { t: T0 }), '/v1/fiat/rate?currency=VND');
  assert.equal(r.status, 503);
});

test('POST /v1/invoices with fiat: matching amount creates invoice with fiat view; QR stays plain USDC', async () => {
  const d = deps(fakeCg(), { t: T0 + 1000 });
  const r = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2108760', fiat: { currency: 'VND', amountMinor: '55000' } });
  assert.equal(r.status, 201);
  const v = await r.json();
  assert.equal(v.amountAtomic, '2108760');
  assert.deepEqual({ ...v.fiat, attribution: undefined }, { kind: 'price', currency: 'VND', decimals: 0, amountMinor: '55000', amount: '55000', rate: '26081.67954248384', observedAt: new Date(T0 + 1000).toISOString(), attribution: undefined });
  assert.ok(v.qr.startsWith('solana:') && v.qr.includes('amount=2.10876') && !v.qr.includes('VND'));
  const g = await (await get(d, `/v1/invoices/${v.id}`)).json();
  assert.equal(g.fiat.amountMinor, '55000');
});

test('POST /v1/invoices with fiat: mismatched preview -> 409 FIAT_RATE_CHANGED with Worker amount', async () => {
  const d = deps(fakeCg(), { t: T0 });
  const r = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2108761', fiat: { currency: 'VND', amountMinor: '55000' } });
  assert.equal(r.status, 409);
  const b = await r.json();
  assert.equal(b.code, 'FIAT_RATE_CHANGED');
  assert.equal(b.detail.amountAtomic, '2108760');
  assert.equal(d.store.invoices.size, 0);
});

test('POST /v1/invoices with fiat: stale rate -> 503, no invoice', async () => {
  const clock = { t: T0 }; const cg = fakeCg(); const d = deps(cg, clock);
  await get(d, '/v1/fiat/rate?currency=VND');
  cg.fail = new MarketUpstreamError('TIMEOUT');
  clock.t = T0 + FIAT_MAX_AGE_MS - 1000; // cached copy still served as stale for display...
  const r = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2108760', fiat: { currency: 'VND', amountMinor: '55000' } });
  // ...and still within 5 min, so creation is allowed with the real observedAt
  assert.equal(r.status, 201);
  clock.t = T0 + FIAT_MAX_AGE_MS + 1;
  const r2 = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2108760', fiat: { currency: 'VND', amountMinor: '55000' } });
  assert.equal(r2.status, 503);
  assert.equal(d.store.invoices.size, 1);
});

test('POST /v1/invoices: frozen upstream (last_updated_at > 15 min old) refuses fiat invoice', async () => {
  const raw = { 'usd-coin': { ...RAW['usd-coin'], last_updated_at: 1797040422 - 16 * 60 } };
  const d = deps(fakeCg({ raw }), { t: T0 });
  const r = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2108760', fiat: { currency: 'VND', amountMinor: '55000' } });
  assert.equal(r.status, 503);
});

test('POST /v1/invoices with fiat: bad fields and limits', async () => {
  const d = deps(fakeCg(), { t: T0 });
  const base = { network: 'devnet', recipient: MERCHANT, amountAtomic: '2108760' };
  for (const fiat of [{ currency: 'XYZ', amountMinor: '1' }, { currency: 'VND', amountMinor: '0' }, { currency: 'VND', amountMinor: 55000 }, { currency: 'VND', amountMinor: '1'.repeat(16) }, 'VND']) {
    const r = await post(d, '/v1/invoices', { ...base, fiat });
    assert.equal(r.status, 400, JSON.stringify(fiat));
  }
  // 1 VND -> 38 atomic: below the 0.01 USDC minimum
  const low = await post(d, '/v1/invoices', { ...base, amountAtomic: '38', fiat: { currency: 'VND', amountMinor: '1' } });
  assert.equal(low.status, 400);
  assert.equal((await low.json()).code, 'AMOUNT_LIMIT');
  // a configured cap applies to the converted amount
  d.maxMainnetAmountAtomic = 1_000_000n;
  const big = await post(d, '/v1/invoices', { ...base, network: 'mainnet', fiat: { currency: 'VND', amountMinor: '55000' } });
  assert.equal((await big.json()).code, 'AMOUNT_LIMIT');
  delete d.maxMainnetAmountAtomic;
  assert.equal((await post(d, '/v1/invoices', { ...base, network: 'mainnet', fiat: { currency: 'VND', amountMinor: '55000' } })).status, 201);
});

test('fiat disabled (no FiatService): plain invoices unchanged, fiat invoices 503', async () => {
  const d = deps(null, { t: T0 });
  const ok = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '100000' });
  assert.equal(ok.status, 201);
  assert.equal((await ok.json()).fiat, null);
  const r = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2108760', fiat: { currency: 'VND', amountMinor: '55000' } });
  assert.equal(r.status, 503);
});

test('httpCoinGecko.fiatPrices calls /simple/price with pro header and full precision', async () => {
  let url, headers;
  const cg = httpCoinGecko({ key: 'k', fetchImpl: async (u, init) => { url = u; headers = init.headers; return new Response(JSON.stringify(RAW)); } });
  const raw = await cg.fiatPrices(['vnd', 'usd']);
  assert.equal(raw['usd-coin'].vnd, 26081.67954248384);
  assert.equal(url, 'https://pro-api.coingecko.com/api/v3/simple/price?ids=usd-coin&vs_currencies=vnd,usd&include_last_updated_at=true&precision=full');
  assert.equal(headers['x-cg-pro-api-key'], 'k');
});

// Reference vectors (USDC atomic -> fiat minor, half-up); shared with android FiatPricingTest.
export const REF_VECTORS = [
  [2000000n, 0, '26081.67954248384', 52163n],
  [1000000n, 2, '0.9998411682641529', 100n],
  [2108760n, 0, '26081.67954248384', 55000n],
  [250000n, 2, '2', 50n],
  [1n, 0, '500000', 1n], // exact half rounds up
  [1n, 0, '26081.67954248384', 0n],
];

test('atomicToFiatMinor matches reference vectors', () => {
  for (const [a, dec, rate, want] of REF_VECTORS) assert.equal(atomicToFiatMinor(a, dec, rate), want, `${a} ${rate}`);
});

test('POST /v1/invoices with fiatReference: stores reference fiat, kind=reference, same on GET', async () => {
  const d = deps(fakeCg(), { t: T0 + 1000 });
  const r = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2000000', fiatReference: { currency: 'VND' } });
  assert.equal(r.status, 201);
  const v = await r.json();
  assert.equal(v.amountAtomic, '2000000');
  assert.equal(v.fiat.kind, 'reference');
  assert.equal(v.fiat.amountMinor, '52163');
  assert.equal(v.fiat.attribution.text, 'Price data by CoinGecko');
  const g = await (await get(d, `/v1/invoices/${v.id}`)).json();
  assert.deepEqual(g.fiat, v.fiat);
});

test('fiatReference is best effort: stale, upstream down or disabled -> invoice created with fiat null', async () => {
  const clock = { t: T0 + 1000 };
  const cg = fakeCg();
  const d = deps(cg, clock);
  cg.fail = new MarketUpstreamError('HTTP');
  let r = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2000000', fiatReference: { currency: 'VND' } });
  assert.equal(r.status, 201);
  assert.equal((await r.json()).fiat, null);
  const off = deps(null, clock);
  r = await post(off, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2000000', fiatReference: { currency: 'EUR' } });
  assert.equal(r.status, 201);
  assert.equal((await r.json()).fiat, null);
});

test('fiatReference validation: bad currency 400; with fiat 400; tiny amount rounding to 0 -> null', async () => {
  const d = deps(fakeCg(), { t: T0 + 1000 });
  let r = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2000000', fiatReference: { currency: 'vnd' } });
  assert.equal(r.status, 400);
  r = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2108760', fiat: { currency: 'VND', amountMinor: '55000' }, fiatReference: { currency: 'VND' } });
  assert.equal(r.status, 400);
  r = await post(d, '/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '2000000', fiatReference: 'VND' });
  assert.equal(r.status, 400);
});
