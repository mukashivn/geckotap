import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { parseTransferRequest, encodeTransferRequest, SolanaPayError, formatAmount, parseAmount } from '../src/solanaPay.ts';

const fx = JSON.parse(readFileSync(new URL('../../fixtures/solana-pay/cases.json', import.meta.url), 'utf8'));

for (const c of fx.valid) {
  test(`valid: ${c.name}`, () => {
    const r = parseTransferRequest(c.url, c.network);
    assert.deepEqual({ ...r, amountAtomic: r.amountAtomic.toString() }, c.expect);
    // round trip: encode -> parse yields same request
    const again = parseTransferRequest(encodeTransferRequest(r, c.network), c.network);
    assert.deepEqual(again, r);
  });
}

for (const c of fx.invalid) {
  test(`invalid: ${c.name} -> ${c.error}`, () => {
    assert.throws(() => parseTransferRequest(c.url, c.network), (e) => e instanceof SolanaPayError && e.code === c.error);
  });
}

test('formatAmount canonical form', () => {
  assert.equal(formatAmount(5_000_000n, 6), '5');
  assert.equal(formatAmount(10_001n, 6), '0.010001');
  assert.equal(formatAmount(12_500_000n, 6), '12.5');
  assert.equal(parseAmount('18446744073709.551615', 6), (1n << 64n) - 1n);
  assert.throws(() => formatAmount(0n, 6));
});
