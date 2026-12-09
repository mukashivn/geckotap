// Generates fixtures/direct-usdc/cases.json for the Android PaymentVerifier tests.
// Run: node --disable-warning=ExperimentalWarning --experimental-strip-types worker/scripts/gen-direct-fixtures.mjs
import { writeFileSync, mkdirSync } from 'node:fs';
import { buildDirectUsdcTx, ata } from '../src/directUsdc.ts';
import {
  address, appendTransactionMessageInstructions, compileTransaction, createNoopSigner, createTransactionMessage,
  getBase64EncodedWireTransaction, getBase58Decoder, pipe, setTransactionMessageFeePayerSigner,
  setTransactionMessageLifetimeUsingBlockhash, AccountRole,
} from '@solana/kit';
import { getTransferSolInstruction } from '@solana-program/system';
import { getTransferCheckedInstruction, getApproveInstruction } from '@solana-program/token';

const PAYER = 'G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y';
const MERCHANT = 'r9UuQ93yGcX9hh5czb84wuCjfB9BUZ9XA7onpjH8ZL5';
const ATTACKER = '9WzDXwBbmkg8ZTbNMqUxvQRAyrZzDsGYdLVL9zYtAWWM';
const MINT = '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU';
const REF = 'BLfsUufPqwHpTP8fkxLXGd8DrAoopAi3BEEQ8G6dubjC';
const BH = getBase58Decoder().decode(new Uint8Array(32).fill(7));
const base = { payer: PAYER, recipient: MERCHANT, mint: MINT, decimals: 6, amountAtomic: 100000n, reference: REF, blockhash: BH, lastValidBlockHeight: 1n };

const good = await buildDirectUsdcTx({ ...base, memo: 'geckotap-b2' });
const goodNoMemo = await buildDirectUsdcTx({ ...base, memo: null });
const toAttacker = await buildDirectUsdcTx({ ...base, recipient: ATTACKER, memo: 'geckotap-b2' });

async function custom(extraFirst, mutateTransfer = (t) => t) {
  const payer = createNoopSigner(address(PAYER));
  const src = await ata(address(PAYER), address(MINT));
  const dst = await ata(address(MERCHANT), address(MINT));
  let t = getTransferCheckedInstruction({ source: src, mint: address(MINT), destination: dst, authority: payer, amount: 100000n, decimals: 6 });
  t = { ...t, accounts: [...t.accounts, { address: address(REF), role: AccountRole.READONLY }] };
  const m = pipe(
    createTransactionMessage({ version: 0 }),
    (x) => setTransactionMessageFeePayerSigner(payer, x),
    (x) => setTransactionMessageLifetimeUsingBlockhash({ blockhash: BH, lastValidBlockHeight: 1n }, x),
    (x) => appendTransactionMessageInstructions([...extraFirst(payer, src), mutateTransfer(t)], x),
  );
  return getBase64EncodedWireTransaction(compileTransaction(m));
}

const drainSol = await custom((payer) => [getTransferSolInstruction({ source: payer, destination: address(ATTACKER), amount: 1_000_000n })]);
const approveDelegate = await custom((payer, src) => [getApproveInstruction({ source: src, delegate: address(ATTACKER), owner: payer, amount: 10n ** 12n })]);
const refWritable = await custom(() => [], (t) => ({ ...t, accounts: t.accounts.map((a) => (a.address === REF ? { ...a, role: AccountRole.WRITABLE } : a)) }));
const noRef = await custom(() => [], (t) => ({ ...t, accounts: t.accounts.filter((a) => a.address !== REF) }));

const req = { recipient: MERCHANT, mint: MINT, amountAtomic: '100000', reference: REF, memo: 'geckotap-b2' };
const cases = {
  payer: PAYER,
  payerAta: String(await ata(address(PAYER), address(MINT))),
  merchantAta: String(await ata(address(MERCHANT), address(MINT))),
  valid: [
    { name: 'worker tx with memo', tx: good.transactionBase64, request: req },
    { name: 'worker tx without memo', tx: goodNoMemo.transactionBase64, request: { ...req, memo: null } },
    { name: 'no ATA create (merchant ATA exists)', tx: await custom(() => []), request: { ...req, memo: null } },
  ],
  invalid: [
    { name: 'amount differs from QR', tx: good.transactionBase64, request: { ...req, amountAtomic: '100001' }, code: 'AMOUNT_MISMATCH' },
    { name: 'recipient differs from QR', tx: toAttacker.transactionBase64, request: req, code: 'DESTINATION_MISMATCH' },
    { name: 'reference differs from QR', tx: good.transactionBase64, request: { ...req, reference: ATTACKER }, code: 'REFERENCE_MISMATCH' },
    { name: 'memo differs from QR', tx: good.transactionBase64, request: { ...req, memo: 'other' }, code: 'MEMO_MISMATCH' },
    { name: 'memo present but QR has none', tx: good.transactionBase64, request: { ...req, memo: null }, code: 'UNEXPECTED_MEMO' },
    { name: 'extra SOL transfer to attacker', tx: drainSol, request: { ...req, memo: null }, code: 'PROGRAM_NOT_ALLOWED' },
    { name: 'token approve to attacker before transfer', tx: approveDelegate, request: { ...req, memo: null }, code: 'UNEXPECTED_TOKEN_INSTRUCTION' },
    { name: 'reference writable', tx: refWritable, request: { ...req, memo: null }, code: 'REFERENCE_MISMATCH' },
    { name: 'reference missing', tx: noRef, request: { ...req, memo: null }, code: 'REFERENCE_MISMATCH' },
    { name: 'different payer', tx: good.transactionBase64, request: req, payer: ATTACKER, code: 'PAYER_MISMATCH' },
  ],
};
mkdirSync(new URL('../../fixtures/direct-usdc/', import.meta.url), { recursive: true });
writeFileSync(new URL('../../fixtures/direct-usdc/cases.json', import.meta.url), JSON.stringify(cases, null, 2) + '\n');
console.log(`valid=${cases.valid.length} invalid=${cases.invalid.length}`);
