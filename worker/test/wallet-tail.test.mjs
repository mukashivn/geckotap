import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { verifyPaymentTx } from '../src/verify.ts';

// Constitution v1.0.1 tail rule: the Worker verifier consumes the same wallet-modified messages as the Android
// review (fixtures/wallet-tail-vectors.json). Direct-USDC base only: the swap base needs address lookup tables (T018).
const read = (p) => JSON.parse(readFileSync(new URL(p, import.meta.url)));
const vectors = read('../../fixtures/wallet-tail-vectors.json');
const direct = read('../../fixtures/direct-usdc/cases.json');
const req = direct.valid[0].request;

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
function rpcTx(messageB64) {
  const b = Buffer.from(messageB64, 'base64');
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
  assert.equal(compact(b, o), 0, 'direct base has no lookup tables');
  const amount = req.amountAtomic;
  const tok = (idx, owner, amt) => ({ accountIndex: idx, mint: req.mint, owner, uiTokenAmount: { amount: amt } });
  const payerAtaIdx = accountKeys.indexOf(direct.payerAta);
  const merchantIdx = accountKeys.indexOf(direct.merchantAta);
  return {
    slot: 1, blockTime: 1,
    transaction: { message: { header, accountKeys, instructions } },
    meta: {
      err: null,
      preTokenBalances: [tok(payerAtaIdx, direct.payer, '1000000'), tok(merchantIdx, req.recipient, '0')],
      postTokenBalances: [tok(payerAtaIdx, direct.payer, String(1000000 - Number(amount))), tok(merchantIdx, req.recipient, amount)],
    },
  };
}
const terms = { mint: req.mint, decimals: 6, amountAtomic: BigInt(req.amountAtomic), merchantAta: direct.merchantAta, reference: req.reference };
const directOnly = (list) => list.filter((v) => v.base === 'direct');

for (const v of directOnly(vectors.accept)) {
  test(`tail rule accepts: ${v.name}`, () => {
    const r = verifyPaymentTx(rpcTx(v.signedMessage), terms);
    assert.equal(r.ok, true, `${r.code} ${r.detail ?? ''}`);
  });
}
// Signing gate (Android review) rejects an assert BEFORE the transfer, so our client never signs it. After landing, the
// Worker only judges settlement: the exact USDC delta still reached the merchant, so a leading assert is not refused here.
const SIGNING_GATE_ONLY = new Set(['direct: Lighthouse assert before the transfer']);
for (const v of directOnly(vectors.reject)) {
  if (SIGNING_GATE_ONLY.has(v.name)) {
    test(`tail rule (settlement side) tolerates, signing gate rejects: ${v.name}`, () => {
      const r = verifyPaymentTx(rpcTx(v.signedMessage), terms);
      assert.equal(r.ok, true, `${r.code} ${r.detail ?? ''}`);
    });
    continue;
  }
  test(`tail rule rejects: ${v.name}`, () => {
    const r = verifyPaymentTx(rpcTx(v.signedMessage), terms);
    assert.equal(r.ok, false);
  });
}
test('wallet tail vectors cover every direct accept and reject case', () => {
  assert.equal(directOnly(vectors.accept).length, 6);
  assert.equal(directOnly(vectors.reject).length, 7);
});
