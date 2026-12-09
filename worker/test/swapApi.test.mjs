// Stage C: Worker swap branch of /v1/payments/build with mocked Jupiter + RPC built from the REAL captured fixture.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { getAddressEncoder } from '@solana/kit';
import { route } from '../src/api.ts';
import { MemoryStore } from '../src/store.ts';

const fx = JSON.parse(readFileSync(new URL('../../fixtures/swap/sol-usdc-mainnet.json', import.meta.url), 'utf8'));
const SOL = 'So11111111111111111111111111111111111111112';
const USDC = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v';
const enc = getAddressEncoder();
const altData = (keys) => Buffer.concat([Buffer.alloc(56), ...keys.map((k) => Buffer.from(enc.encode(k)))]).toString('base64');

function deps(over = {}) {
  const calls = [];
  const d = {
    store: new MemoryStore(), calls,
    merchantPre: 101000n, payerLamports: 122_048_972, simDelta: null, simErr: null,
    jupiter: {
      quote: async (q) => { calls.push({ jup: 'quote', q }); return d.quoteOverride ?? fx.quote; },
      swapInstructions: async (b) => { calls.push({ jup: 'swap-instructions', userPublicKey: b.userPublicKey }); return d.jupOverride ?? fx.jup; },
    },
    sleep: async () => {},
    rpc: {
      async call(network, method, params) {
        calls.push({ network, method, params });
        if (method === 'getLatestBlockhash') return { value: { blockhash: fx.blockhash, lastValidBlockHeight: fx.lastValidBlockHeight } };
        if (method === 'getMultipleAccounts') return { value: params[0].map((a) => (fx.lookupTables[a] ? { data: [altData(fx.lookupTables[a]), 'base64'] } : null)) };
        if (method === 'getAccountInfo') return { value: { lamports: 1 } };
        if (method === 'getBalance') return { value: d.payerLamports };
        if (method === 'getMinimumBalanceForRentExemption') return 1_488_440;
        if (method === 'getTokenAccountBalance') return { value: { amount: String(d.merchantPre) } };
        if (method === 'getTokenAccountsByOwner') return { value: [] };
        if (method === 'simulateTransaction') {
          const delta = d.simDelta ?? BigInt(fx.amountAtomic);
          return { value: { err: d.simErr, unitsConsumed: 94_754, logs: [], accounts: [{ data: { parsed: { info: { tokenAmount: { amount: String(d.merchantPre + delta) } } } } }] } };
        }
        throw new Error(method);
      },
    },
    now: () => Date.parse(fx.capturedAt), randomBytes: (n) => new Uint8Array(randomBytes(n)),
    allowedNetworks: ['devnet', 'mainnet'], maxAmountAtomic: 100_000_000n, invoiceTtlMs: 15 * 60 * 1000,
    ...over,
  };
  return d;
}
const post = (path, body) => new Request(`http://x${path}`, { method: 'POST', body: JSON.stringify(body) });
async function invoice(d, extra = {}) {
  return (await route(post('/v1/invoices', { network: 'mainnet', recipient: fx.recipient, amountAtomic: fx.amountAtomic, memo: 'geckotap-c3', ...extra }), d)).json();
}
const build = async (d, inv, inputMint = SOL) => route(post('/v1/payments/build', { invoiceId: inv.id, payer: fx.payer, inputMint }), d);

test('swap build: real Jupiter fixture -> simulated twice, tight CU, review shows max input and fees', async () => {
  const d = deps();
  const inv = await invoice(d);
  const r = await build(d, inv);
  const b = await r.json();
  assert.equal(r.status, 200, JSON.stringify(b));
  const s = b.reviewSummary;
  assert.equal(s.path, 'swap');
  assert.equal(s.input.symbol, 'SOL');
  assert.equal(s.input.quotedInAtomic, fx.quote.inAmount);
  assert.ok(BigInt(s.input.maxInAtomic) >= BigInt(fx.quote.otherAmountThreshold));
  assert.equal(s.computeUnitLimit, Math.ceil(94_754 * 1.15) + 5000);
  assert.equal(s.merchantAtaExists, true);
  assert.ok(s.sizeBytes <= 1232);
  assert.equal(d.calls.filter((c) => c.method === 'simulateTransaction').length, 2);
  assert.equal(d.calls.find((c) => c.jup === 'quote').q.swapMode, 'ExactOut');
  assert.ok(d.calls.filter((c) => c.network).every((c) => c.network === 'mainnet'));
  assert.equal(d.store.attempts.size, 1);
});

test('swap build refuses: devnet, disabled, unknown input, sim fail, wrong simulated delta, insufficient SOL, bad quote', async () => {
  let d = deps();
  const dev = await invoice(d, { network: 'devnet', recipient: fx.recipient });
  assert.equal((await (await build(d, dev)).json()).code, 'SWAP_MAINNET_ONLY');

  d = deps({ jupiter: undefined });
  assert.equal((await (await build(d, await invoice(d))).json()).code, 'SWAP_DISABLED');

  d = deps();
  assert.equal((await (await build(d, await invoice(d), '9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin')).json()).code, 'INPUT_NOT_ALLOWED');

  d = deps(); d.simErr = { InstructionError: [8, { Custom: 1 }] };
  assert.equal((await (await build(d, await invoice(d))).json()).code, 'SIMULATION_FAILED');

  d = deps(); d.simDelta = BigInt(fx.amountAtomic) - 1n;
  assert.equal((await (await build(d, await invoice(d))).json()).code, 'SIMULATED_DELTA_MISMATCH');

  d = deps(); d.payerLamports = 1000;
  assert.equal((await (await build(d, await invoice(d))).json()).code, 'INSUFFICIENT_SOL');

  d = deps(); d.quoteOverride = { ...fx.quote, swapMode: 'ExactIn' };
  assert.equal((await (await build(d, await invoice(d))).json()).code, 'QUOTE_NOT_EXACT_OUT');

  d = deps(); d.quoteOverride = { ...fx.quote, outputMint: SOL };
  assert.equal((await (await build(d, await invoice(d))).json()).code, 'QUOTE_WRONG_OUTPUT_MINT');

  d = deps(); d.jupOverride = { ...fx.jup, otherInstructions: [{ programId: SOL, accounts: [], data: '' }] };
  assert.equal((await (await build(d, await invoice(d))).json()).code, 'UNEXPECTED_OTHER_INSTRUCTIONS');
  for (const dd of [d]) assert.equal(dd.store.attempts.size, 0);
});

test('mainnet invoice cap (Phase 0): above 1 USDC refused', async () => {
  const d = deps();
  const r = await route(post('/v1/invoices', { network: 'mainnet', recipient: fx.recipient, amountAtomic: '1000001' }), d);
  assert.equal((await r.json()).code, 'AMOUNT_LIMIT');
  assert.equal((await invoice(d, { amountAtomic: '1000000' })).mint, USDC);
});
