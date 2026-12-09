import { test } from 'node:test';
import assert from 'node:assert/strict';
import { getTransactionDecoder, getCompiledTransactionMessageDecoder } from '@solana/kit';
import { buildDirectUsdcTx } from '../src/directUsdc.ts';

const K = {
  payer: '5tmEfLhD8zAPJk5PQoZvy3CqykcctgySS4hyCdpqhZgr',
  recipient: '83YdPsrC8xBWh62XuMVZbJJVjt5rV46EPpVFUZQHwvYZ',
  reference: '4hYeiRds3pf8qrpL7qDfH97d3HwyXwjHsqT1YojYv2N3',
  mint: '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU',
  blockhash: 'EETubP5AKHgjPAhzPAFcb8BAY1hMH639CWCFTqi3hq1k',
};
const TOKEN = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA';
const ATA_PROGRAM = 'ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL';
const MEMO = 'MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr';

async function decode(memo) {
  const built = await buildDirectUsdcTx({ ...K, decimals: 6, amountAtomic: 5_000_000n, memo, lastValidBlockHeight: 100n });
  const tx = getTransactionDecoder().decode(Buffer.from(built.transactionBase64, 'base64'));
  const msg = getCompiledTransactionMessageDecoder().decode(tx.messageBytes);
  return { built, tx, msg };
}

test('v0 message, payer is the only signer, empty signature slot', async () => {
  const { tx, msg } = await decode('INV-1');
  assert.equal(msg.version, 0);
  assert.equal(msg.header.numSignerAccounts, 1);
  assert.equal(msg.staticAccounts[0], K.payer);
  assert.deepEqual(Object.keys(tx.signatures), [K.payer]);
  assert.equal(tx.signatures[K.payer], null);
});

test('instruction order: create ATA, memo, TransferChecked last with reference', async () => {
  const { built, msg } = await decode('INV-1');
  const prog = (ix) => msg.staticAccounts[ix.programAddressIndex];
  assert.deepEqual(msg.instructions.map(prog), [ATA_PROGRAM, MEMO, TOKEN]);
  const transfer = msg.instructions[2];
  const accs = transfer.accountIndices.map((i) => msg.staticAccounts[i]);
  // TransferChecked: source, mint, destination, authority, then reference
  assert.deepEqual(accs, [built.payerAta, K.mint, built.merchantAta, K.payer, K.reference]);
  assert.equal(transfer.data[0], 12); // TransferChecked discriminator
  assert.equal(Buffer.from(transfer.data.slice(1, 9)).readBigUInt64LE(), 5_000_000n);
  assert.equal(transfer.data[9], 6);
});

test('reference is read-only non-signer', async () => {
  const { msg } = await decode(null);
  const idx = msg.staticAccounts.indexOf(K.reference);
  const n = msg.staticAccounts.length;
  const { numSignerAccounts, numReadonlyNonSignerAccounts } = msg.header;
  assert.ok(idx >= numSignerAccounts, 'not a signer');
  assert.ok(idx >= n - numReadonlyNonSignerAccounts, 'read-only');
  assert.equal(msg.instructions.length, 2, 'no memo when null');
});

test('rejects non-positive amount', async () => {
  await assert.rejects(buildDirectUsdcTx({ ...K, decimals: 6, amountAtomic: 0n, memo: null, lastValidBlockHeight: 1n }));
});
