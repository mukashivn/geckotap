import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { route } from '../src/api.ts';
import { MemoryStore } from '../src/store.ts';
import { parseTransferRequest } from '../src/solanaPay.ts';
import { getTransactionDecoder, getCompiledTransactionMessageDecoder, getBase58Decoder } from '@solana/kit';

const MERCHANT = '9WzDXwBbmkg8ZTbNMqUxvQRAyrZzDsGYdLVL9zYtAWWM';
const PAYER = 'G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y';
const DEVNET_USDC = '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU';
const BH = getBase58Decoder().decode(new Uint8Array(32).fill(7));

function deps(over = {}) {
  let t = 1_800_000_000_000;
  const calls = [];
  const d = {
    store: new MemoryStore(),
    calls,
    rpc: {
      async call(network, method, params) {
        calls.push({ network, method });
        if (method === 'getLatestBlockhash') return { value: { blockhash: BH, lastValidBlockHeight: 1000 } };
        if (method === 'getAccountInfo') return d.merchantAtaExists ? { value: { lamports: 1 } } : { value: null };
        if (method === 'getMinimumBalanceForRentExemption') return 2039280;
        if (method === 'simulateTransaction') return d.simResult ?? { value: { err: null, unitsConsumed: 19995, logs: [] } };
        throw new Error(method);
      },
    },
    now: () => t,
    advance: (ms) => { t += ms; },
    randomBytes: (n) => new Uint8Array(randomBytes(n)),
    allowedNetworks: ['devnet'],
    maxAmountAtomic: 100_000_000n,
    invoiceTtlMs: 15 * 60 * 1000,
    ...over,
  };
  return d;
}

const post = (path, body) => new Request(`http://x${path}`, { method: 'POST', body: typeof body === 'string' ? body : JSON.stringify(body) });
const get = (path) => new Request(`http://x${path}`);

async function mkInvoice(d, extra = {}) {
  const r = await route(post('/v1/invoices', { network: 'devnet', recipient: MERCHANT, amountAtomic: '1500000', label: 'Gecko Cafe', ...extra }), d);
  return { status: r.status, body: await r.json() };
}

test('create invoice: devnet USDC, random reference, QR round-trips through strict parser', async () => {
  const d = deps();
  const { status, body } = await mkInvoice(d, { memo: 'order-42' });
  assert.equal(status, 201);
  assert.match(body.id, /^[0-9a-f]{32}$/);
  assert.equal(body.mint, DEVNET_USDC);
  assert.equal(body.amount, '1.5');
  assert.equal(body.status, 'OPEN');
  const parsed = parseTransferRequest(body.qr, 'devnet');
  assert.equal(parsed.recipient, MERCHANT);
  assert.equal(parsed.amountAtomic, 1_500_000n);
  assert.equal(parsed.reference, body.reference);
  assert.equal(parsed.memo, 'order-42');
  const again = await mkInvoice(d);
  assert.notEqual(again.body.reference, body.reference);
});

test('create invoice rejects bad input and disabled network', async () => {
  const d = deps();
  for (const [extra, code] of [
    [{ network: 'mainnet' }, 'NETWORK_DISABLED'],
    [{ network: 'testnet' }, 'BAD_FIELD'],
    [{ recipient: 'nope' }, 'BAD_FIELD'],
    [{ amountAtomic: 1500000 }, 'BAD_FIELD'],
    [{ amountAtomic: '0' }, 'BAD_FIELD'],
    [{ amountAtomic: '01' }, 'BAD_FIELD'],
    [{ amountAtomic: '1.5' }, 'BAD_FIELD'],
    [{ amountAtomic: '100000001' }, 'AMOUNT_LIMIT'],
    [{ label: 'a\u202eb' }, 'BAD_FIELD'],
    [{ label: 'x'.repeat(65) }, 'BAD_FIELD'],
  ]) {
    const { status, body } = await mkInvoice(d, extra);
    assert.ok(status >= 400, JSON.stringify(extra));
    assert.equal(body.code, code, JSON.stringify(extra));
  }
  const r = await route(post('/v1/invoices', '{bad'), d);
  assert.equal((await r.json()).code, 'BAD_JSON');
  assert.equal(d.store.invoices.size, 0);
});

test('get invoice: found, unknown, malformed id, expiry is reported', async () => {
  const d = deps();
  const { body } = await mkInvoice(d);
  const r = await route(get(`/v1/invoices/${body.id}`), d);
  assert.equal(r.status, 200);
  assert.deepEqual(await r.json(), body);
  assert.equal((await route(get('/v1/invoices/' + '0'.repeat(32)), d)).status, 404);
  assert.equal((await route(get('/v1/invoices/../../etc'), d)).status, 404);
  d.advance(15 * 60 * 1000);
  assert.equal((await (await route(get(`/v1/invoices/${body.id}`), d)).json()).status, 'EXPIRED');
});

test('build direct USDC payment: unsigned v0, payer sole signer, terms from invoice, attempt stored', async () => {
  const d = deps();
  const { body: inv } = await mkInvoice(d);
  const r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: DEVNET_USDC }), d);
  const b = await r.json();
  assert.equal(r.status, 200, JSON.stringify(b));
  assert.equal(b.version, 0);
  assert.equal(b.reviewSummary.amountAtomic, '1500000');
  assert.equal(b.reviewSummary.reference, inv.reference);
  assert.equal(b.reviewSummary.ataRentLamports, 2039280);
  const tx = getTransactionDecoder().decode(Buffer.from(b.transactionBase64, 'base64'));
  const msg = getCompiledTransactionMessageDecoder().decode(tx.messageBytes);
  assert.equal(msg.version, 0);
  assert.equal(msg.header.numSignerAccounts, 1);
  assert.equal(msg.staticAccounts[0], PAYER);
  assert.ok(msg.staticAccounts.includes(inv.reference));
  assert.deepEqual(Object.values(tx.signatures), [null]);
  assert.equal(d.store.attempts.size, 1);
  assert.deepEqual(d.calls.map((c) => c.network), d.calls.map(() => 'devnet'));
  const byRef = await route(post('/v1/payments/build', { reference: inv.reference, payer: PAYER, inputMint: DEVNET_USDC }), d);
  assert.equal(byRef.status, 200);
  assert.equal((await byRef.json()).reviewSummary.reference, inv.reference);
  const unknownRef = await route(post('/v1/payments/build', { reference: MERCHANT, payer: PAYER, inputMint: DEVNET_USDC }), d);
  assert.equal(unknownRef.status, 404);
});

test('build refuses: swap mint, expired, unknown invoice, failed simulation', async () => {
  const d = deps();
  const { body: inv } = await mkInvoice(d);
  const SOL = 'So11111111111111111111111111111111111111112';
  let r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: SOL }), d);
  assert.equal((await r.json()).code, 'SWAP_DISABLED');
  r = await route(post('/v1/payments/build', { invoiceId: 'f'.repeat(32), payer: PAYER, inputMint: DEVNET_USDC }), d);
  assert.equal(r.status, 404);
  d.simResult = { value: { err: { InstructionError: [2, { Custom: 1 }] }, logs: ['Program log: Error: insufficient funds'] } };
  r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: DEVNET_USDC }), d);
  const j = await r.json();
  assert.equal(j.code, 'SIMULATION_FAILED');
  assert.equal(d.store.attempts.size, 0);
  d.simResult = undefined;
  d.advance(15 * 60 * 1000);
  r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: DEVNET_USDC }), d);
  assert.equal((await r.json()).code, 'INVOICE_EXPIRED');
});

test('existing merchant ATA: no create instruction, review says exists, rent 0', async () => {
  const d = deps({ merchantAtaExists: true });
  const { body: inv } = await mkInvoice(d);
  const b = await (await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: DEVNET_USDC }), d)).json();
  assert.equal(b.reviewSummary.merchantAtaExists, true);
  assert.equal(b.reviewSummary.ataRentLamports, 0);
  assert.equal(b.reviewSummary.instructionCount, 1); // transfer only (no memo, no ATA create)
  const tx = getTransactionDecoder().decode(Buffer.from(b.transactionBase64, 'base64'));
  const msg = getCompiledTransactionMessageDecoder().decode(tx.messageBytes);
  assert.ok(!msg.staticAccounts.includes('ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL'));
});

test('T002: production build route cannot reopen a paid invoice, even if a legacy deps flag or request field asks', async () => {
  for (const flag of [false, true]) {
    for (const ask of [false, true]) {
      const d = deps({ devnetDuplicateTest: flag });
      const { body: inv } = await mkInvoice(d);
      await d.store.setInvoiceStatus(inv.id, ['OPEN'], 'FINALIZED');
      const r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint: DEVNET_USDC, duplicateTest: ask }), d);
      assert.equal(r.status, 409, `flag=${flag} ask=${ask}`);
    }
  }
});

test('T002: production build route rejects diagnostic variant requests on direct and swap paths', async () => {
  for (const walletDiag of [false, true]) {
    for (const inputMint of [DEVNET_USDC, 'So11111111111111111111111111111111111111112']) {
      const d = deps({ walletDiag });
      const { body: inv } = await mkInvoice(d);
      for (const diag of ['noMemoRef', 'noTransfer', 'noRef', 'noMemo']) {
        const r = await route(post('/v1/payments/build', { invoiceId: inv.id, payer: PAYER, inputMint, diag }), d);
        assert.equal(r.status, 400, `walletDiag=${walletDiag} mint=${inputMint.slice(0, 4)} diag=${diag}`);
      }
    }
  }
});
