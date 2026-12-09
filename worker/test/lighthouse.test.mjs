import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { verifyPaymentTx } from '../src/verify.ts';

// Phantom appends Lighthouse guard asserts after our TransferChecked (real C5 attempt 7, evidence/mainnet).
const fx = JSON.parse(readFileSync(new URL('../../fixtures/verify/t04-devnet-tx.json', import.meta.url)));
const MERCHANT_ATA = '79b6Q6jkefAZq6tiruckAFrNab293UBhgCR3PqF2DoUh';
const LH = 'L2TExMFKdjpN9kozasaurPirfHy9P8sbXoAN1qA3S95';
const OTHER = '9WzDXwBbmkg8ZTbNMqUxvQRAyrZzDsGYdLVL9zYtAWWM';
const terms = { mint: fx.invoice.mint, decimals: 6, amountAtomic: BigInt(fx.invoice.amountAtomic), merchantAta: MERCHANT_ATA, reference: fx.invoice.reference };

function withLighthouse(accountKeysFn) {
  const tx = structuredClone(fx.tx);
  const m = tx.transaction.message;
  m.accountKeys.push(LH);
  const lhIdx = m.accountKeys.length - 1;
  m.header.numReadonlyUnsignedAccounts += 1;
  for (const accs of accountKeysFn(tx)) m.instructions.push({ programIdIndex: lhIdx, accounts: accs, data: '1' });
  return tx;
}

test('trailing Lighthouse asserts on payer accounts are accepted', () => {
  const tx = withLighthouse((t) => {
    const keys = t.transaction.message.accountKeys;
    const payerAta = t.meta.preTokenBalances.find((b) => b.owner === keys[0] && keys[b.accountIndex] !== MERCHANT_ATA);
    return [[0], payerAta ? [payerAta.accountIndex] : [0]];
  });
  const r = verifyPaymentTx(tx, terms);
  assert.equal(r.ok, true, `${r.code} ${r.detail ?? ''}`);
});

test('trailing Lighthouse touching a foreign account -> TRANSFER_NOT_LAST', () => {
  const tx = withLighthouse((t) => {
    t.transaction.message.accountKeys.push(OTHER);
    return [[t.transaction.message.accountKeys.length - 1]];
  });
  assert.equal(verifyPaymentTx(tx, terms).code, 'TRANSFER_NOT_LAST');
});

test('too many Lighthouse asserts -> TRANSFER_NOT_LAST', () => {
  const tx = withLighthouse(() => [[0], [0], [0], [0], [0]]);
  assert.equal(verifyPaymentTx(tx, terms).code, 'TRANSFER_NOT_LAST');
});
