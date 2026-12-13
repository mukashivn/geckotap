// Stage C: Worker swap branch of /v1/payments/build with mocked Jupiter + RPC built from the REAL captured fixture.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { getAddressEncoder } from '@solana/kit';
import { route, swapCuLimit, pinDexes, SWAP_CU_STEP } from '../src/api.ts';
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
  assert.equal(s.computeUnitLimit, swapCuLimit(94_754));
  assert.equal(s.computeUnitLimit % SWAP_CU_STEP, 0);
  assert.equal(s.merchantAtaExists, true);
  assert.ok(s.sizeBytes <= 1232);
  assert.equal(d.calls.filter((c) => c.method === 'simulateTransaction').length, 2);
  assert.equal(d.calls.find((c) => c.jup === 'quote').q.swapMode, 'ExactOut');
  assert.ok(d.calls.filter((c) => c.network).every((c) => c.network === 'mainnet'));
  assert.equal(d.store.attempts.size, 1);
});

test('build retries simulation on transient BlockhashNotFound (RPC lag), then succeeds; persistent one fails closed', async () => {
  // 2026-12-11 mainnet: fresh blockhash not yet seen by the simulating node -> 422 shown as "server did not respond".
  const d = deps();
  let lag = 2;
  const rpc = d.rpc.call;
  d.rpc = { call: async (n, m, p) => {
    if (m === 'simulateTransaction' && lag > 0) { lag--; d.calls.push({ network: n, method: m, params: p }); return { value: { err: 'BlockhashNotFound', logs: [] } }; }
    return rpc(n, m, p);
  } };
  const inv = await invoice(d);
  const r = await build(d, inv);
  assert.equal(r.status, 200, JSON.stringify(await r.clone().json()));
  assert.equal(d.calls.filter((c) => c.method === 'simulateTransaction').length, 4);

  const stuck = deps();
  const rpc2 = stuck.rpc.call;
  stuck.rpc = { call: async (n, m, p) => (m === 'simulateTransaction' ? { value: { err: 'BlockhashNotFound', logs: [] } } : rpc2(n, m, p)) };
  const r2 = await build(stuck, await invoice(stuck));
  assert.equal(r2.status, 422);
  assert.equal((await r2.json()).code, 'SIMULATION_FAILED');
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

test('optional mainnet invoice cap (MAX_MAINNET_AMOUNT_ATOMIC): above the cap refused', async () => {
  const d = deps({ maxMainnetAmountAtomic: 1_000_000n });
  const r = await route(post('/v1/invoices', { network: 'mainnet', recipient: fx.recipient, amountAtomic: '1000001' }), d);
  assert.equal((await r.json()).code, 'AMOUNT_LIMIT');
  assert.equal((await invoice(d, { amountAtomic: '1000000' })).mint, USDC);
});

test('T018 no-memo swap build and chain verification across supported SOL, USDT, JUP, BONK routes', async () => {
  const { address: solAddress, getTransactionDecoder, getCompiledTransactionMessageDecoder, getBase58Decoder } = await import('@solana/kit');
  const { ata, MEMO_PROGRAM } = await import('../src/directUsdc.ts');
  const { verifyPaymentTx } = await import('../src/verify.ts');
  const ROUTES = [
    { mint: 'So11111111111111111111111111111111111111112', symbol: 'SOL', debit: '1663930' },
    { mint: 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB', symbol: 'USDT', debit: '100500' },
    { mint: 'JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN', symbol: 'JUP', debit: '502000' },
    { mint: 'DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263', symbol: 'BONK', debit: '5400000000' },
  ];
  const b58 = (u8) => getBase58Decoder().decode(u8);
  const merchantAta = await ata(solAddress(fx.recipient), solAddress(USDC));

  for (const rSpec of ROUTES) {
    const payerInputAta = await ata(solAddress(fx.payer), solAddress(rSpec.mint));
    const quote = { ...fx.quote, inputMint: rSpec.mint, inAmount: rSpec.debit, otherAmountThreshold: String((BigInt(rSpec.debit) * 10_050n + 9_999n) / 10_000n) };
    const sw = structuredClone(fx.jup.swapInstruction);
    sw.accounts[3] = { ...sw.accounts[3], pubkey: payerInputAta };
    sw.accounts[7] = { ...sw.accounts[7], pubkey: rSpec.mint };
    const dBytes = Buffer.from(sw.data, 'base64');
    dBytes.writeBigUInt64LE(BigInt(rSpec.debit), dBytes.length - 11);
    dBytes.writeUInt16LE(50, dBytes.length - 3);
    sw.data = dBytes.toString('base64');
    const jup = {
      ...fx.jup,
      setupInstructions: rSpec.symbol === 'SOL' ? fx.jup.setupInstructions : [],
      swapInstruction: sw,
      cleanupInstruction: rSpec.symbol === 'SOL' ? fx.jup.cleanupInstruction : null,
    };

    const d = deps({ quoteOverride: quote, jupOverride: jup });
    // Replace getTokenAccountsByOwner so non-SOL routes have plenty of input token balance.
    const origRpc = d.rpc.call;
    d.rpc = {
      async call(net, method, params) {
        if (method === 'getTokenAccountsByOwner') {
          return { value: [{ account: { data: { parsed: { info: { tokenAmount: { amount: '999999999999' } } } } } }] };
        }
        return origRpc(net, method, params);
      },
    };

    // Invoice created with NO memo (memo: null).
    const invRes = await route(post('/v1/invoices', { network: 'mainnet', recipient: fx.recipient, amountAtomic: fx.amountAtomic }), d);
    const inv = await invRes.json();
    assert.equal(inv.memo, null);

    const buildRes = await build(d, inv, rSpec.mint);
    const built = await buildRes.json();
    assert.equal(buildRes.status, 200, `${rSpec.symbol}: ${JSON.stringify(built)}`);
    assert.equal(built.reviewSummary.memo, null);
    assert.equal(built.reviewSummary.input.symbol, rSpec.symbol);
    assert.equal(built.reviewSummary.input.mint, rSpec.mint);

    // Decode compiled message: verify NO Memo instruction, TransferChecked is LAST, and verifyPaymentTx verifies landed chain state.
    const rawTx = getTransactionDecoder().decode(Buffer.from(built.transactionBase64, 'base64'));
    const msg = getCompiledTransactionMessageDecoder().decode(rawTx.messageBytes);
    assert.ok(!msg.staticAccounts.includes(MEMO_PROGRAM), `${rSpec.symbol} no-memo tx must omit Memo program`);

    const loadedWritable = [];
    const loadedReadonly = [];
    for (const lk of msg.addressTableLookups) {
      const table = fx.lookupTables[lk.lookupTableAddress] ?? [];
      for (const idx of lk.writableIndexes) loadedWritable.push(table[idx]);
      for (const idx of lk.readonlyIndexes) loadedReadonly.push(table[idx]);
    }
    const allKeys = [...msg.staticAccounts, ...loadedWritable, ...loadedReadonly];
    const mAtaIdx = allKeys.indexOf(merchantAta);
    const inAtaIdx = allKeys.indexOf(payerInputAta);
    const rpcMsg = {
      header: msg.header,
      accountKeys: msg.staticAccounts,
      instructions: msg.instructions.map((ix) => ({
        programIdIndex: ix.programAddressIndex,
        accounts: ix.accountIndices,
        data: b58(ix.data),
      })),
    };
    const landed = {
      slot: 99,
      blockTime: 1733651657,
      transaction: { message: rpcMsg },
      meta: {
        err: null,
        fee: 29000,
        loadedAddresses: { writable: loadedWritable, readonly: loadedReadonly },
        preTokenBalances: [
          ...(rSpec.symbol !== 'SOL' && inAtaIdx >= 0 ? [{ accountIndex: inAtaIdx, mint: rSpec.mint, owner: fx.payer, uiTokenAmount: { amount: '999999999999' } }] : []),
          { accountIndex: mAtaIdx, mint: USDC, owner: fx.recipient, uiTokenAmount: { amount: '101000' } },
        ],
        postTokenBalances: [
          ...(rSpec.symbol !== 'SOL' && inAtaIdx >= 0 ? [{ accountIndex: inAtaIdx, mint: rSpec.mint, owner: fx.payer, uiTokenAmount: { amount: String(999999999999n - BigInt(rSpec.debit)) } }] : []),
          { accountIndex: mAtaIdx, mint: USDC, owner: fx.recipient, uiTokenAmount: { amount: String(101000n + BigInt(fx.amountAtomic)) } },
        ],
      },
    };
    const vr = verifyPaymentTx(landed, {
      mint: USDC, decimals: 6, amountAtomic: BigInt(fx.amountAtomic), merchantAta, reference: inv.reference,
    });
    assert.equal(vr.ok, true, `${rSpec.symbol} verify failed: ${vr.code} ${vr.detail ?? ''}`);
    assert.equal(vr.amountAtomic, BigInt(fx.amountAtomic));
    assert.equal(vr.transferIndex, msg.instructions.length - 1);
    if (rSpec.symbol !== 'SOL') {
      assert.equal(vr.debitMint, rSpec.mint);
      assert.equal(vr.debitAtomic, BigInt(rSpec.debit));
    }
  }
});

test('swap CU limit is stepped so small route differences keep the same fee', () => {
  // Observed on mainnet: units 109k..143k between builds. All must give the same limit.
  for (const u of [87_052, 109_208, 125_947, 134_685]) assert.equal(swapCuLimit(u), 200_000);
  assert.equal(swapCuLimit(143_902), 200_000);
  assert.equal(swapCuLimit(160_000), 300_000);
  assert.equal(swapCuLimit(2_000_000), 1_400_000);
});

test('routeDexes validation', () => {
  assert.equal(pinDexes(undefined), undefined);
  assert.deepEqual(pinDexes(['Whirlpool', 'Whirlpool']), ['Whirlpool']);
  for (const bad of [[], 'Whirlpool', [1], ['a;b'], ['x', 'x', 'x', 'x', 'x', 'y']]) assert.throws(() => pinDexes(bad));
});
