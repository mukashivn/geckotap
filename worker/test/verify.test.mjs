import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { verifyPaymentTx } from '../src/verify.ts';
import { getBase58Decoder, getBase58Encoder } from '@solana/kit';

const fx = JSON.parse(readFileSync(new URL('../../fixtures/verify/t04-devnet-tx.json', import.meta.url)));
const MERCHANT_ATA = '79b6Q6jkefAZq6tiruckAFrNab293UBhgCR3PqF2DoUh';
const terms = {
  mint: fx.invoice.mint, decimals: 6, amountAtomic: BigInt(fx.invoice.amountAtomic),
  merchantAta: MERCHANT_ATA, reference: fx.invoice.reference,
};
const clone = () => structuredClone(fx.tx);
const last = (tx) => tx.transaction.message.instructions.at(-1);
const reencodeAmount = (ix, amount) => {
  const d = new Uint8Array(getBase58Encoder().encode(ix.data));
  new DataView(d.buffer).setBigUint64(1, amount, true);
  ix.data = getBase58Decoder().decode(d);
};
const OTHER = '9WzDXwBbmkg8ZTbNMqUxvQRAyrZzDsGYdLVL9zYtAWWM';

test('real T04 devnet payment verifies', () => {
  const r = verifyPaymentTx(fx.tx, terms);
  assert.equal(r.ok, true, r.code);
  assert.equal(r.amountAtomic, 100000n);
  assert.equal(r.payer, 'G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y');
  assert.equal(r.slot, 530768446);
  assert.equal(r.transferIndex, 4); // after Phantom's 2 ComputeBudget ix, ATA create, memo
});

const forged = [
  ['null tx', () => null, {}, 'TX_NOT_FOUND'],
  ['failed tx', (tx) => { tx.meta.err = { InstructionError: [4, { Custom: 1 }] }; return tx; }, {}, 'TX_FAILED'],
  ['invoice amount differs (pay less)', (tx) => tx, { amountAtomic: 100001n }, 'NO_MATCHING_TRANSFER'],
  ['transfer amount forged', (tx) => { reencodeAmount(last(tx), 99999n); return tx; }, {}, 'NO_MATCHING_TRANSFER'],
  ['wrong mint expected', (tx) => tx, { mint: 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v' }, 'NO_MATCHING_TRANSFER'],
  ['wrong recipient ATA expected', (tx) => tx, { merchantAta: OTHER }, 'NO_MATCHING_TRANSFER'],
  ['decimals differ', (tx) => tx, { decimals: 9 }, 'NO_MATCHING_TRANSFER'],
  ['different invoice reference (replay on another invoice)', (tx) => tx, { reference: OTHER }, 'REFERENCE_NOT_FOUND'],
  ['reference dropped from transfer', (tx) => { last(tx).accounts = last(tx).accounts.slice(0, 4); return tx; }, {}, 'NO_MATCHING_TRANSFER'],
  ['transfer not last', (tx) => { const m = tx.transaction.message; m.instructions.push(m.instructions[3]); return tx; }, {}, 'TRANSFER_NOT_LAST'],
  ['two matching transfers', (tx) => { const m = tx.transaction.message; m.instructions.push(structuredClone(last(tx))); return tx; }, {}, 'MULTIPLE_MATCHING_TRANSFERS'],
  ['balance delta forged', (tx) => {
    const idx = tx.transaction.message.accountKeys.indexOf(MERCHANT_ATA);
    tx.meta.postTokenBalances.find((b) => b.accountIndex === idx).uiTokenAmount.amount = '100999';
    return tx;
  }, {}, 'BALANCE_DELTA_MISMATCH'],
  ['reference loaded via ALT', (tx) => {
    tx.meta.loadedAddresses = { writable: [], readonly: [OTHER] };
    const ix = last(tx);
    ix.accounts = [...ix.accounts.slice(0, 4), tx.transaction.message.accountKeys.length];
    return tx;
  }, { reference: OTHER }, 'REFERENCE_NOT_STATIC'],
  ['reference writable', (tx) => { tx.transaction.message.header.numReadonlyUnsignedAccounts = 0; return tx; }, {}, 'REFERENCE_WRITABLE_OR_SIGNER'],
];

for (const [name, mutate, over, code] of forged) {
  test(`forged: ${name} -> ${code}`, () => {
    const r = verifyPaymentTx(mutate(clone()), { ...terms, ...over });
    assert.equal(r.ok, false, name);
    assert.equal(r.code, code, `${name}: ${r.code} ${r.detail ?? ''}`);
  });
}

test('merchant ATA created in same tx: missing pre balance counts as 0', () => {
  const tx = clone();
  const idx = tx.transaction.message.accountKeys.indexOf(MERCHANT_ATA);
  tx.meta.preTokenBalances = tx.meta.preTokenBalances.filter((b) => b.accountIndex !== idx);
  tx.meta.postTokenBalances.find((b) => b.accountIndex === idx).uiTokenAmount.amount = '100000';
  assert.equal(verifyPaymentTx(tx, terms).ok, true);
});

test('T027 receipt enrichment extracts actual payer, debit and chain fee, null when unknown', () => {
  const r = verifyPaymentTx(fx.tx, terms);
  assert.equal(r.ok, true);
  assert.equal(r.payer, 'G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y');
  assert.equal(r.feeLamports, 80000);
  assert.equal(r.debitMint, fx.invoice.mint);
  assert.equal(r.debitAtomic, 100000n);

  // Missing fee and payer pre-balance must stay null, never invented.
  const txUnknown = clone();
  delete txUnknown.meta.fee;
  txUnknown.meta.preTokenBalances = txUnknown.meta.preTokenBalances.filter((b) => b.owner !== r.payer);
  const r2 = verifyPaymentTx(txUnknown, terms);
  assert.equal(r2.ok, true);
  assert.equal(r2.feeLamports, null);
  assert.equal(r2.debitAtomic, null);
  assert.equal(r2.debitMint, null);
});
