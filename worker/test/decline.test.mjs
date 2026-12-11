import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { route } from '../src/api.ts';
import { MemoryStore } from '../src/store.ts';

const MERCHANT = '9WzDXwBbmkg8ZTbNMqUxvQRAyrZzDsGYdLVL9zYtAWWM';
const PAYER = 'G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y';
const DEVNET_USDC = '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU';

function deps() {
  let t = 1_800_000_000_000;
  return {
    store: new MemoryStore(),
    rpc: { async call() { throw new Error('rpc down'); } }, // build fails after the decline hint is cleared
    now: () => t,
    advance: (ms) => { t += ms; },
    randomBytes: (n) => new Uint8Array(randomBytes(n)),
    allowedNetworks: ['devnet'],
    maxAmountAtomic: 100_000_000n,
    invoiceTtlMs: 600_000,
  };
}
const post = (path, body) => new Request(`http://x${path}`, { method: 'POST', body: JSON.stringify(body) });
const quiet = async (fn) => { const o = console.log; console.log = () => {}; try { return await fn(); } finally { console.log = o; } };

async function invoice(d) {
  const r = await route(post('/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '100000' }), d);
  return (await r.json()).id;
}

test('payer decline marks an open invoice for the merchant without changing its status', async () => {
  const d = deps();
  const id = await invoice(d);
  const r = await quiet(() => route(post('/v1/payments/decline', { invoiceId: id }), d));
  assert.equal(r.status, 200);
  assert.deepEqual(await r.json(), { invoiceId: id, recorded: true });
  const view = await (await route(new Request(`http://x/v1/invoices/${id}`), d)).json();
  assert.equal(view.status, 'OPEN', 'still payable');
  assert.equal(view.payerDeclinedAt, new Date(d.now()).toISOString());
});

test('a new build clears the decline hint (payer came back)', async () => {
  const d = deps();
  const id = await invoice(d);
  await quiet(() => route(post('/v1/payments/decline', { invoiceId: id }), d));
  await quiet(() => route(post('/v1/payments/build', { invoiceId: id, payer: PAYER, inputMint: DEVNET_USDC }), d));
  const view = await (await route(new Request(`http://x/v1/invoices/${id}`), d)).json();
  assert.equal(view.payerDeclinedAt, null);
});

test('decline is ignored for expired or paid invoices and validated', async () => {
  const d = deps();
  const id = await invoice(d);
  d.advance(600_001);
  let r = await quiet(() => route(post('/v1/payments/decline', { invoiceId: id }), d));
  assert.equal((await r.json()).recorded, false);
  const paid = await invoice(d);
  await d.store.setInvoiceStatus(paid, ['OPEN'], 'FINALIZED');
  r = await quiet(() => route(post('/v1/payments/decline', { invoiceId: paid }), d));
  assert.equal((await r.json()).recorded, false);
  r = await route(post('/v1/payments/decline', { invoiceId: 'nope' }), d);
  assert.equal(r.status, 400);
  r = await route(post('/v1/payments/decline', { invoiceId: '0'.repeat(32) }), d);
  assert.equal(r.status, 404);
});
