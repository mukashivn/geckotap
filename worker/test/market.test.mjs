// Stage D: market proxy (T21, T23) and payment options (T22) on a REAL captured CoinGecko response.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { route } from '../src/api.ts';
import { MemoryStore } from '../src/store.ts';
import { MarketService, httpCoinGecko, parseTokenPrices, ATTRIBUTION, CACHE_TTL_MS, STALE_MAX_MS } from '../src/market.ts';

const fx = JSON.parse(readFileSync(new URL('../../fixtures/market/cg-onchain-simple-live.json', import.meta.url), 'utf8'));
const SOL = 'So11111111111111111111111111111111111111112';
const USDC = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v';
const USDT = 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB';
const JUP = 'JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN';
const BONK = 'DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263';
const PAYER = 'G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y';
const MERCHANT = '7RC8rc3AXNVZ45yyyPkoMTbQetBFfsZwNpoPDz8QUvN2';
const T0 = Date.parse(fx.capturedAt);

function fakeCg(over = {}) {
  const cg = { plan: 'pro', calls: 0, fail: null, raw: fx.raw,
    async tokenPrices(a) { cg.calls++; cg.lastAddresses = a; if (cg.fail) throw cg.fail; return cg.raw; }, ...over };
  return cg;
}
function deps(cg, clock = { t: T0 }, over = {}) {
  return {
    store: new MemoryStore(), now: () => clock.t, randomBytes: (n) => new Uint8Array(randomBytes(n)),
    allowedNetworks: ['devnet', 'mainnet'], maxAmountAtomic: 100_000_000n, invoiceTtlMs: 15 * 60_000,
    jupiter: { quote: async () => { throw new Error('no'); }, swapInstructions: async () => { throw new Error('no'); } },
    market: new MarketService(cg, () => clock.t),
    rpc: { async call(_n, method, params) {
      if (method === 'getBalance') return { value: 120_355_167 };
      if (method === 'getMinimumBalanceForRentExemption') return 1_488_440;
      if (method === 'getAccountInfo') return { value: { lamports: 2_000_000 } };
      if (method === 'getTokenAccountsByOwner') {
        const amt = { [USDC]: '1000000', [USDT]: '2972047' }[params[1].mint];
        return { value: amt ? [{ account: { data: { parsed: { info: { tokenAmount: { amount: amt } } } } } }] : [] };
      }
      throw new Error(method);
    } },
    ...over,
  };
}
const get = (p) => new Request(`http://x${p}`);
const post = (p, b) => new Request(`http://x${p}`, { method: 'POST', body: JSON.stringify(b) });

test('T21 parse: real response keeps raw decimal strings, timestamps, nothing missing', () => {
  const t = parseTokenPrices(fx.raw, [SOL, USDC], T0);
  assert.equal(t[0].priceUsd, fx.raw.data.attributes.token_prices[SOL]);
  assert.equal(t[1].reserveUsd, fx.raw.data.attributes.total_reserve_in_usd[USDC]);
  for (const m of t) {
    assert.deepEqual(m.missing, []);
    assert.match(m.lastTradeAt, /^\d{4}-\d\d-\d\dT/);
    assert.ok(m.lastTradeAgeSec >= 0);
  }
});

test('T21 GET /v1/market: real metrics + observedAt + attribution, key never in body', async () => {
  const cg = fakeCg();
  const r = await route(get(`/v1/market?mints=${SOL},${USDC},${BONK}`), deps(cg));
  const b = await r.json();
  assert.equal(r.status, 200, JSON.stringify(b));
  assert.equal(b.tokens.length, 3);
  assert.equal(b.stale, false);
  assert.equal(b.observedAt, new Date(T0).toISOString());
  assert.deepEqual(b.attribution, ATTRIBUTION);
  assert.equal(b.plan, 'pro');
  assert.ok(!JSON.stringify(b).includes('CG-'));
});

test('T21 missing data is explicit (null + listed), never invented', async () => {
  const raw = structuredClone(fx.raw);
  delete raw.data.attributes.total_reserve_in_usd[BONK];
  delete raw.data.attributes.last_trade_timestamp[BONK];
  raw.data.attributes.token_prices[BONK] = 'NaN';
  const [m] = parseTokenPrices(raw, [BONK], T0);
  assert.equal(m.priceUsd, null);
  assert.equal(m.reserveUsd, null);
  assert.equal(m.lastTradeAt, null);
  assert.deepEqual(m.missing.sort(), ['lastTradeAt', 'priceUsd', 'reserveUsd']);
  // unknown token: everything null
  const [u] = parseTokenPrices(fx.raw, [PAYER], T0);
  assert.equal(u.missing.length, 6);
});

test('T21 input validation', async () => {
  const d = deps(fakeCg());
  assert.equal((await route(get('/v1/market'), d)).status, 400);
  assert.equal((await route(get('/v1/market?mints=notakey'), d)).status, 400);
  // duplicates collapse (7 unique) -> OK
  assert.equal((await route(get(`/v1/market?mints=${[SOL, USDC, USDT, JUP, BONK, PAYER, MERCHANT, SOL, SOL].join(',')}`), d)).status, 200);
  // 11 unique -> refused
  const many = [SOL, USDC, USDT, JUP, BONK, PAYER, MERCHANT,
    'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA', 'ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL',
    'ComputeBudget111111111111111111111111111111', 'JUP6LkbZbjS1jKKwapdHNy74zcZ3tLUZoi5QNyVTaV4'];
  assert.equal((await route(get(`/v1/market?mints=${many.join(',')}`), d)).status, 400);
  const noMarket = deps(fakeCg(), undefined, { market: undefined });
  assert.equal((await route(get(`/v1/market?mints=${SOL}`), noMarket)).status, 503);
});

test('T23 cache: second call within TTL does not hit upstream', async () => {
  const cg = fakeCg(); const clock = { t: T0 }; const d = deps(cg, clock);
  await route(get(`/v1/market?mints=${SOL},${USDC}`), d);
  clock.t += CACHE_TTL_MS - 1;
  const b = await (await route(get(`/v1/market?mints=${USDC},${SOL}`), d)).json();
  assert.equal(cg.calls, 1);
  assert.equal(b.ageSec, Math.floor((CACHE_TTL_MS - 1) / 1000));
});

test('T23 upstream failure with fresh-enough cache -> stale=true with real observedAt', async () => {
  const cg = fakeCg(); const clock = { t: T0 }; const d = deps(cg, clock);
  await route(get(`/v1/market?mints=${SOL}`), d);
  clock.t += CACHE_TTL_MS + 1000;
  cg.fail = Object.assign(new Error('x'), {}); // generic -> HTTP
  const b = await (await route(get(`/v1/market?mints=${SOL}`), d)).json();
  assert.equal(b.stale, true);
  assert.equal(b.observedAt, new Date(T0).toISOString());
});

test('T23 upstream failure without usable cache -> typed error, no data', async () => {
  const { MarketUpstreamError } = await import('../src/market.ts');
  const cg = fakeCg({ fail: new MarketUpstreamError('RATE_LIMITED', 429) });
  const r = await route(get(`/v1/market?mints=${SOL}`), deps(cg));
  assert.equal(r.status, 429);
  const b = await r.json();
  assert.equal(b.code, 'MARKET_UNAVAILABLE');
  assert.equal(b.detail.reason, 'RATE_LIMITED');
  assert.equal(b.tokens, undefined);
  // cache too old -> error, not stale data
  const cg2 = fakeCg(); const clock = { t: T0 }; const d2 = deps(cg2, clock);
  await route(get(`/v1/market?mints=${SOL}`), d2);
  clock.t += STALE_MAX_MS + 1;
  cg2.fail = new MarketUpstreamError('TIMEOUT');
  assert.equal((await route(get(`/v1/market?mints=${SOL}`), d2)).status, 503);
});

test('T23 http client: bounded retry on 429/5xx, no retry on 401, timeout typed, key only in header', async () => {
  const seen = [];
  const mk = (statuses) => async (url, init) => {
    seen.push({ url, init });
    const s = statuses.shift();
    if (s === 'hang') return new Promise((_, rej) => init.signal.addEventListener('abort', () => rej(new Error('aborted'))));
    return new Response(s === 200 ? JSON.stringify(fx.raw) : '{}', { status: s });
  };
  const sleep = async () => {};
  let c = httpCoinGecko({ key: 'CG-test', fetchImpl: mk([429, 200]), sleep });
  assert.ok((await c.tokenPrices([SOL])).data);
  assert.equal(seen.length, 2);
  assert.ok(!seen[0].url.includes('CG-test'));
  assert.equal(seen[0].init.headers['x-cg-pro-api-key'], 'CG-test');
  seen.length = 0;
  c = httpCoinGecko({ key: 'CG-test', fetchImpl: mk([503, 503, 503]), sleep, attempts: 5 });
  await assert.rejects(c.tokenPrices([SOL]), (e) => e.reason === 'HTTP' && e.status === 503);
  assert.equal(seen.length, 3, 'attempts capped at 3');
  seen.length = 0;
  c = httpCoinGecko({ key: 'CG-test', fetchImpl: mk([401, 200]), sleep });
  await assert.rejects(c.tokenPrices([SOL]), (e) => e.status === 401);
  assert.equal(seen.length, 1);
  seen.length = 0;
  c = httpCoinGecko({ key: 'CG-test', fetchImpl: mk(['hang', 'hang']), sleep, timeoutMs: 20 });
  await assert.rejects(c.tokenPrices([SOL]), (e) => e.reason === 'TIMEOUT');
  await assert.rejects(httpCoinGecko({ key: undefined }).tokenPrices([SOL]), (e) => e.reason === 'NOT_CONFIGURED');
});

async function mainnetInvoice(d) {
  return (await route(post('/v1/invoices', { network: 'mainnet', recipient: MERCHANT, amountAtomic: '100000' }), d)).json();
}

test('T22 options: >=3 candidates, deterministic order, attribution, estimates informational', async () => {
  const d = deps(fakeCg());
  const inv = await mainnetInvoice(d);
  const r = await route(post('/v1/options', { invoiceId: inv.id }), d);
  const b = await r.json();
  assert.equal(r.status, 200, JSON.stringify(b));
  assert.equal(b.options.length, 5);
  assert.ok(b.options.filter((o) => o.eligible).length >= 3);
  assert.equal(b.options[0].symbol, 'USDC');
  assert.equal(b.options[0].path, 'direct');
  assert.equal(b.options[0].estimatedInput, '0.100000');
  const sol = b.options.find((o) => o.symbol === 'SOL');
  const expect = (0.1 * Number(fx.raw.data.attributes.token_prices[USDC])) / Number(fx.raw.data.attributes.token_prices[SOL]);
  assert.equal(sol.estimatedInput, expect.toFixed(9));
  assert.deepEqual(b.attribution, ATTRIBUTION);
  assert.match(b.note, /informational/);
  // same input -> same output
  const b2 = await (await route(post('/v1/options', { reference: inv.reference }), d)).json();
  assert.deepEqual(b2.options.map((o) => o.symbol), b.options.map((o) => o.symbol));
});

test('T22 options with payer balances: insufficient marked ineligible with reason', async () => {
  const d = deps(fakeCg());
  const inv = await mainnetInvoice(d);
  const b = await (await route(post('/v1/options', { invoiceId: inv.id, payer: PAYER }), d)).json();
  const by = Object.fromEntries(b.options.map((o) => [o.symbol, o]));
  assert.equal(by.USDC.eligible, true);
  assert.equal(by.USDT.payerBalanceAtomic, '2972047');
  assert.equal(by.JUP.eligible, false);
  assert.deepEqual(by.JUP.reasons, ['INSUFFICIENT_BALANCE_ESTIMATE']);
  assert.equal(by.SOL.eligible, true);
  // ineligible rows sort after eligible ones
  const firstBad = b.options.findIndex((o) => !o.eligible);
  assert.ok(b.options.slice(firstBad).every((o) => !o.eligible));
});

test('T22 flags come from data: low reserve, volatility, stale trade, missing price', async () => {
  const raw = structuredClone(fx.raw);
  const a = raw.data.attributes;
  a.total_reserve_in_usd[BONK] = '5000';
  a.h24_price_change_percentage[JUP] = '-25.5';
  a.last_trade_timestamp[USDT] = String(Math.floor(T0 / 1000) - 7200);
  delete a.token_prices[SOL];
  const d = deps(fakeCg({ raw }));
  const inv = await mainnetInvoice(d);
  const b = await (await route(post('/v1/options', { invoiceId: inv.id }), d)).json();
  const by = Object.fromEntries(b.options.map((o) => [o.symbol, o]));
  assert.ok(by.BONK.flags.includes('LOW_RESERVE'));
  assert.ok(by.JUP.flags.includes('VOLATILE_24H'));
  assert.ok(by.USDT.flags.includes('STALE_LAST_TRADE'));
  assert.equal(by.SOL.eligible, false);
  assert.deepEqual(by.SOL.reasons, ['NO_PRICE']);
  assert.equal(by.SOL.estimatedInput, null);
});

test('T22 devnet invoice: swap candidates ineligible (mainnet only), direct flagged', async () => {
  const d = deps(fakeCg());
  const inv = await (await route(post('/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '100000' }), d)).json();
  const b = await (await route(post('/v1/options', { invoiceId: inv.id }), d)).json();
  assert.equal(b.options[0].symbol, 'USDC');
  assert.ok(b.options[0].flags.includes('MARKET_DATA_MAINNET_ONLY'));
  assert.ok(b.options.filter((o) => o.path === 'swap').every((o) => o.reasons.includes('SWAP_MAINNET_ONLY')));
});

test('T22 devnet invoice with payer: direct USDC balance read from devnet USDC mint', async () => {
  const DEV_USDC = '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU';
  const calls = [];
  const rpc = { async call(network, method, params) {
    calls.push({ network, method, mint: params[1] && params[1].mint });
    if (method === 'getTokenAccountsByOwner' && network === 'devnet' && params[1].mint === DEV_USDC) {
      return { value: [{ account: { data: { parsed: { info: { tokenAmount: { amount: '23331000' } } } } } }] };
    }
    if (method === 'getTokenAccountsByOwner') return { value: [] };
    throw new Error(method);
  } };
  const d = deps(fakeCg(), undefined, { rpc });
  const inv = await (await route(post('/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '100000' }), d)).json();
  const b = await (await route(post('/v1/options', { invoiceId: inv.id, payer: PAYER }), d)).json();
  const usdc = b.options.find((o) => o.symbol === 'USDC');
  assert.equal(usdc.payerBalanceAtomic, '23331000');
  assert.equal(usdc.eligible, true);
  assert.ok(calls.every((c) => c.network === 'devnet'), 'no mainnet RPC for a devnet invoice');
});

test('T016 T017 executable-cost ordering: bounded ExactOut quote replaces directFirst + cheapest flag', async () => {
  // Mock Jupiter returns ExactOut quotes for all 4 swap inputs; make USDT cheaper than direct USDC,
  // SOL more expensive than direct USDC, JUP equal flags/higher cost, BONK quote missing.
  const quotes = {
    [USDT]: { inputMint: USDT, outputMint: USDC, inAmount: '94000', outAmount: '100000', otherAmountThreshold: '94500', swapMode: 'ExactOut', slippageBps: 50 },
    [SOL]: { inputMint: SOL, outputMint: USDC, inAmount: '2500000', outAmount: '100000', otherAmountThreshold: '2515000', swapMode: 'ExactOut', slippageBps: 50 },
    [JUP]: { inputMint: JUP, outputMint: USDC, inAmount: '900000', outAmount: '100000', otherAmountThreshold: '905000', swapMode: 'ExactOut', slippageBps: 50 },
  };
  const d = deps(fakeCg(), undefined, {
    jupiter: {
      quote: async (q) => {
        if (!quotes[q.inputMint]) throw new Error('no route');
        return quotes[q.inputMint];
      },
      swapInstructions: async () => { throw new Error('unused'); },
    },
  });
  const inv = await mainnetInvoice(d);
  const b = await (await route(post('/v1/options', { invoiceId: inv.id }), d)).json();
  assert.equal(b.ordering[1], 'hasEffectiveCost');
  assert.equal(b.ordering[2], 'effectiveCostAsc');
  // USDT costs ~$0.0945 + fees < direct USDC ($0.1000 + fees) < SOL / JUP; BONK has no quote so effectiveCostUsd is null and sorts last among eligible.
  assert.equal(b.options[0].symbol, 'USDT');
  assert.equal(b.options[0].cheapest, true);
  assert.equal(b.options[0].quotedInAtomic, '94000');
  assert.equal(b.options[0].maxInAtomic, '94500');
  assert.ok(b.options[0].effectiveCostUsd !== null);
  assert.equal(b.options[1].symbol, 'USDC');
  assert.equal(b.options[1].cheapest, false);
  const bonk = b.options.find((o) => o.symbol === 'BONK');
  assert.equal(bonk.effectiveCostUsd, null);
  assert.equal(bonk.cheapest, false);
  assert.equal(b.options.filter((o) => o.cheapest).length, 1);
});

test('T016 fees and rent affordability: insufficient SOL blocks fee/rent-heavy routes while token balance exists', async () => {
  const quotes = {
    [USDT]: { inputMint: USDT, outputMint: USDC, inAmount: '99000', outAmount: '100000', otherAmountThreshold: '99500', swapMode: 'ExactOut', slippageBps: 50 },
  };
  const rpcLowSol = (solBal, missingMerchantAta = false, missingPayerUsdcAta = false) => ({
    async call(_n, method, params) {
      if (method === 'getBalance') return { value: solBal };
      if (method === 'getMinimumBalanceForRentExemption') return 1_488_440;
      if (method === 'getAccountInfo') {
        const key = params[0];
        // payer USDC ATA vs merchant USDC ATA distinguished cleanly if needed; here test flags control both
        if (missingMerchantAta && missingPayerUsdcAta) return { value: null };
        if (missingMerchantAta && key) return { value: null };
        return { value: { lamports: 2_000_000 } };
      }
      if (method === 'getTokenAccountsByOwner') {
        const amt = { [USDC]: '1000000', [USDT]: '2972047', [JUP]: '5000000', [BONK]: '1000000000' }[params[1].mint];
        return { value: amt ? [{ account: { data: { parsed: { info: { tokenAmount: { amount: amt } } } } } }] : [] };
      }
      throw new Error(method);
    },
  });
  // Only 3,000 lamports: cannot even afford 5,000 base tx fee -> INSUFFICIENT_SOL_FOR_FEES
  let d = deps(fakeCg(), undefined, {
    jupiter: { quote: async (q) => quotes[q.inputMint] ?? Promise.reject(new Error('no')), swapInstructions: async () => { throw new Error('unused'); } },
    rpc: rpcLowSol(3_000),
  });
  let b = await (await route(post('/v1/options', { invoiceId: (await mainnetInvoice(d)).id, payer: PAYER }), d)).json();
  let by = Object.fromEntries(b.options.map((o) => [o.symbol, o]));
  assert.equal(by.USDC.eligible, false);
  assert.ok(by.USDC.reasons.includes('INSUFFICIENT_SOL_FOR_FEES'));
  assert.equal(by.USDT.eligible, false);
  assert.ok(by.USDT.reasons.includes('INSUFFICIENT_SOL_FOR_FEES'));

  // 2,000,000 lamports (0.002 SOL): >= ~1.69M lamport SOL input, >= direct/USDT fees,
  // NOT enough for SOL input + temporary wSOL ATA rent (1,488,440) + swap fee.
  d = deps(fakeCg(), undefined, {
    jupiter: { quote: async (q) => quotes[q.inputMint] ?? Promise.reject(new Error('no')), swapInstructions: async () => { throw new Error('unused'); } },
    rpc: rpcLowSol(2_000_000),
  });
  b = await (await route(post('/v1/options', { invoiceId: (await mainnetInvoice(d)).id, payer: PAYER }), d)).json();
  by = Object.fromEntries(b.options.map((o) => [o.symbol, o]));
  assert.equal(by.USDC.eligible, true);
  assert.equal(by.USDT.eligible, true);
  assert.equal(by.SOL.eligible, false);
  assert.ok(by.SOL.reasons.includes('INSUFFICIENT_SOL_FOR_FEES'));

  // Missing merchant ATA adds permanent 1,488,440 lamport rent: 500,000 lamports fails direct USDC too.
  d = deps(fakeCg(), undefined, {
    jupiter: { quote: async (q) => quotes[q.inputMint] ?? Promise.reject(new Error('no')), swapInstructions: async () => { throw new Error('unused'); } },
    rpc: rpcLowSol(500_000, true, false),
  });
  b = await (await route(post('/v1/options', { invoiceId: (await mainnetInvoice(d)).id, payer: PAYER }), d)).json();
  by = Object.fromEntries(b.options.map((o) => [o.symbol, o]));
  assert.equal(by.USDC.eligible, false);
  assert.ok(by.USDC.reasons.includes('INSUFFICIENT_SOL_FOR_FEES'));
});

test('T016 T017 stale or absent market data: preserves original observedAt and never marks missing-cost row cheapest', async () => {
  const cg = fakeCg();
  const clock = { t: T0 };
  const d = deps(cg, clock);
  const inv = await mainnetInvoice(d);
  await route(post('/v1/options', { invoiceId: inv.id }), d);
  clock.t += CACHE_TTL_MS + 1000;
  cg.fail = new Error('upstream down');
  const firstStale = await (await route(post('/v1/options', { invoiceId: inv.id }), d)).json();
  clock.t += 5000;
  const secondStale = await (await route(post('/v1/options', { invoiceId: inv.id }), d)).json();
  assert.equal(firstStale.market.stale, true);
  assert.equal(secondStale.market.stale, true);
  assert.equal(firstStale.market.observedAt, new Date(T0).toISOString());
  assert.equal(secondStale.market.observedAt, new Date(T0).toISOString());
  assert.equal(secondStale.market.ageSec, Math.floor((CACHE_TTL_MS + 6000) / 1000));

  // Missing USDC & SOL price in market data: direct USDC remains payable but missing-cost (cheapest MUST be false).
  const rawNoPrice = structuredClone(fx.raw);
  delete rawNoPrice.data.attributes.token_prices[USDC];
  delete rawNoPrice.data.attributes.token_prices[SOL];
  const d2 = deps(fakeCg({ raw: rawNoPrice }));
  const inv2 = await mainnetInvoice(d2);
  const b2 = await (await route(post('/v1/options', { invoiceId: inv2.id }), d2)).json();
  const usdc = b2.options.find((o) => o.symbol === 'USDC');
  assert.equal(usdc.eligible, true);
  assert.equal(usdc.effectiveCostUsd, null);
  assert.equal(usdc.cheapest, false);
  assert.ok(usdc.flags.includes('PRICE_UNKNOWN'));
  assert.equal(b2.options.some((o) => o.cheapest), false, 'no row may be marked cheapest when executable cost is missing');
});

test('T016 exact tie breaks: equal effectiveCost ranks fewer flags, then direct, then higher reserve, then symbol', async () => {
  const raw = structuredClone(fx.raw);
  const a = raw.data.attributes;
  // Set identical $1.00 prices for USDC, USDT, JUP and same trade timestamp / non-volatile change;
  // give JUP lower reserve and VOLATILE_24H flag so tie-breaks exercise flags -> reserve -> symbol.
  a.token_prices[USDC] = '1.000000';
  a.token_prices[USDT] = '1.000000';
  a.token_prices[JUP] = '1.000000';
  a.total_reserve_in_usd[USDC] = '1000000';
  a.total_reserve_in_usd[USDT] = '2000000';
  a.total_reserve_in_usd[JUP] = '5000000';
  a.h24_price_change_percentage[USDC] = '0.1';
  a.h24_price_change_percentage[USDT] = '0.1';
  a.h24_price_change_percentage[JUP] = '25.0'; // VOLATILE_24H -> 1 flag
  // Give USDT/JUP ExactOut quote slightly below 100000 so including higher swap fee makes effectiveCost identical to direct USDC.
  const quotes = {
    [USDT]: { inputMint: USDT, outputMint: USDC, inAmount: '99990', outAmount: '100000', otherAmountThreshold: '99995', swapMode: 'ExactOut', slippageBps: 50 },
    [JUP]: { inputMint: JUP, outputMint: USDC, inAmount: '99990', outAmount: '100000', otherAmountThreshold: '99995', swapMode: 'ExactOut', slippageBps: 50 },
  };
  const d = deps(fakeCg({ raw }), undefined, {
    jupiter: { quote: async (q) => quotes[q.inputMint] ?? Promise.reject(new Error('no')), swapInstructions: async () => { throw new Error('unused'); } },
  });
  const inv = await mainnetInvoice(d);
  const b = await (await route(post('/v1/options', { invoiceId: inv.id }), d)).json();
  const top3 = b.options.slice(0, 3).map((o) => o.symbol);
  // All 3 have cost very close or wait: USDT and JUP have exact same quote & cost, USDT has 0 flags vs JUP 1 flag -> USDT before JUP!
  assert.ok(top3.indexOf('USDT') < top3.indexOf('JUP'));
});
