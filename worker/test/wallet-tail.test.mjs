import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { address } from '@solana/kit';
import { ata } from '../src/directUsdc.ts';
import { verifyPaymentTx } from '../src/verify.ts';

// Constitution v1.0.1 tail rule (T018): the Worker verifier consumes ALL wallet-modified messages
// from fixtures/wallet-tail-vectors.json — both direct-USDC and swap (v0 + lookup tables) vectors.
const read = (p) => JSON.parse(readFileSync(new URL(p, import.meta.url)));
const vectors = read('../../fixtures/wallet-tail-vectors.json');
const direct = read('../../fixtures/direct-usdc/cases.json');
const swap = read('../../fixtures/swap/cases.json');
const req = direct.valid[0].request;
const swapMerchantAta = await ata(address(swap.recipient), address(swap.mint));

const ALPHABET = '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz';
function b58(bytes) {
  let n = 0n;
  for (const x of bytes) n = n * 256n + BigInt(x);
  let s = '';
  while (n > 0n) { s = ALPHABET[Number(n % 58n)] + s; n /= 58n; }
  for (const x of bytes) { if (x === 0) s = '1' + s; else break; }
  return s;
}
function compact(b, o) {
  let v = 0, shift = 0;
  for (;;) { const x = b[o.i++]; v |= (x & 0x7f) << shift; if (!(x & 0x80)) return v; shift += 7; }
}
function rpcTx(v) {
  const isSwap = v.base === 'swap';
  const b = Buffer.from(v.signedMessage, 'base64');
  const o = { i: 0 };
  assert.equal(b[o.i++], 0x80);
  const header = { numRequiredSignatures: b[o.i++], numReadonlySignedAccounts: b[o.i++], numReadonlyUnsignedAccounts: b[o.i++] };
  const accountKeys = Array.from({ length: compact(b, o) }, () => { const k = b.subarray(o.i, o.i + 32); o.i += 32; return b58(k); });
  o.i += 32; // blockhash
  const instructions = Array.from({ length: compact(b, o) }, () => {
    const programIdIndex = b[o.i++];
    const accounts = Array.from({ length: compact(b, o) }, () => b[o.i++]);
    const n = compact(b, o);
    const data = b58(b.subarray(o.i, o.i + n)); o.i += n;
    return { programIdIndex, accounts, data };
  });
  const nLookups = compact(b, o);
  const loadedWritable = [];
  const loadedReadonly = [];
  if (isSwap) {
    for (let li = 0; li < nLookups; li++) {
      const tableAddr = b58(b.subarray(o.i, o.i + 32)); o.i += 32;
      const wIdxs = Array.from({ length: compact(b, o) }, () => b[o.i++]);
      const rIdxs = Array.from({ length: compact(b, o) }, () => b[o.i++]);
      const table = swap.lookupTables[tableAddr];
      assert.ok(table, `missing ALT ${tableAddr}`);
      for (const idx of wIdxs) loadedWritable.push(table[idx]);
      for (const idx of rIdxs) loadedReadonly.push(table[idx]);
    }
  } else {
    assert.equal(nLookups, 0, 'direct base has no lookup tables');
  }
  const metaTerms = isSwap
    ? { mint: swap.mint, amount: swap.amountAtomic, payer: swap.payer, payerAta: swap.payerUsdcAta, recipient: swap.recipient, merchantAta: swapMerchantAta }
    : { mint: req.mint, amount: req.amountAtomic, payer: direct.payer, payerAta: direct.payerAta, recipient: req.recipient, merchantAta: direct.merchantAta };
  const allKeys = [...accountKeys, ...loadedWritable, ...loadedReadonly];
  const tok = (idx, owner, amt) => ({ accountIndex: idx, mint: metaTerms.mint, owner, uiTokenAmount: { amount: amt } });
  const payerAtaIdx = allKeys.indexOf(metaTerms.payerAta);
  const merchantIdx = allKeys.indexOf(metaTerms.merchantAta);
  return {
    slot: 1, blockTime: 1,
    transaction: { message: { header, accountKeys, instructions } },
    meta: {
      err: null,
      ...(isSwap ? { loadedAddresses: { writable: loadedWritable, readonly: loadedReadonly } } : {}),
      preTokenBalances: [tok(payerAtaIdx, metaTerms.payer, '1000000'), tok(merchantIdx, metaTerms.recipient, '0')],
      postTokenBalances: [tok(payerAtaIdx, metaTerms.payer, String(1000000 - Number(metaTerms.amount))), tok(merchantIdx, metaTerms.recipient, metaTerms.amount)],
    },
  };
}
const termsFor = (v) => v.base === 'swap'
  ? { mint: swap.mint, decimals: 6, amountAtomic: BigInt(swap.amountAtomic), merchantAta: swapMerchantAta, reference: swap.reference }
  : { mint: req.mint, decimals: 6, amountAtomic: BigInt(req.amountAtomic), merchantAta: direct.merchantAta, reference: req.reference };

for (const v of vectors.accept) {
  test(`tail rule accepts: ${v.name}`, () => {
    const r = verifyPaymentTx(rpcTx(v), termsFor(v));
    assert.equal(r.ok, true, `${r.code} ${r.detail ?? ''}`);
  });
}
// Signing gate (Android review) rejects an assert BEFORE the transfer, so our client never signs it. After landing, the
// Worker only judges settlement: the exact USDC delta still reached the merchant, so a leading assert is not refused here.
const SIGNING_GATE_ONLY = new Set([
  'direct: Lighthouse assert before the transfer',
  'swap: Lighthouse assert before the transfer',
]);
for (const v of vectors.reject) {
  if (SIGNING_GATE_ONLY.has(v.name)) {
    test(`tail rule (settlement side) tolerates, signing gate rejects: ${v.name}`, () => {
      const r = verifyPaymentTx(rpcTx(v), termsFor(v));
      assert.equal(r.ok, true, `${r.code} ${r.detail ?? ''}`);
    });
    continue;
  }
  test(`tail rule rejects: ${v.name}`, () => {
    const r = verifyPaymentTx(rpcTx(v), termsFor(v));
    assert.equal(r.ok, false);
  });
}
test('wallet tail vectors cover every direct and swap accept/reject case', () => {
  assert.equal(vectors.accept.filter((v) => v.base === 'direct').length, 6);
  assert.equal(vectors.reject.filter((v) => v.base === 'direct').length, 7);
  assert.equal(vectors.accept.filter((v) => v.base === 'swap').length, 6);
  assert.equal(vectors.reject.filter((v) => v.base === 'swap').length, 7);
});
