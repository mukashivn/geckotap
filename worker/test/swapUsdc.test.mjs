// C2: swap->USDC composer, against a REAL captured Jupiter V1 response (fixtures/swap/sol-usdc-mainnet.json).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { getTransactionDecoder, getCompiledTransactionMessageDecoder, getBase58Decoder } from '@solana/kit';
import {
  buildSwapUsdcTx, checkJupiter, preflightBalances, decodeLookupTable, decodeJupiterExactOut, SwapPolicyError,
  JUPITER_V6, COMPUTE_BUDGET, NATIVE_MINT, TOKEN_ACCOUNT_RENT,
} from '../src/swapUsdc.ts';
import { MEMO_PROGRAM } from '../src/directUsdc.ts';

const fx = JSON.parse(readFileSync(new URL('../../fixtures/swap/sol-usdc-mainnet.json', import.meta.url), 'utf8'));
const USDC = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v';
const TOKEN = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA';

const params = (over = {}) => ({
  payer: fx.payer, recipient: fx.recipient, mint: USDC, decimals: 6, amountAtomic: BigInt(fx.amountAtomic), reference: fx.reference,
  memo: 'geckotap-c3', createMerchantAta: false, blockhash: fx.blockhash, lastValidBlockHeight: BigInt(fx.lastValidBlockHeight),
  quote: fx.quote, jup: fx.jup, lookupTables: fx.lookupTables, computeUnitLimit: 120_000, computeUnitPriceMicroLamports: 20_000n, ...over,
});
const refused = async (over, code) => {
  await assert.rejects(buildSwapUsdcTx(params(over)), (e) => e instanceof SwapPolicyError && e.code === code);
};

function decode(b64) {
  const tx = getTransactionDecoder().decode(Buffer.from(b64, 'base64'));
  return { tx, msg: getCompiledTransactionMessageDecoder().decode(tx.messageBytes) };
}

test('real fixture composes: our CB first, Jupiter CB dropped, transfer last with static read-only reference', async () => {
  const b = await buildSwapUsdcTx(params());
  const { tx, msg } = decode(b.transactionBase64);
  assert.equal(b.droppedJupiterComputeBudget, fx.jup.computeBudgetInstructions.length);
  assert.ok(b.sizeBytes <= 1232, `size ${b.sizeBytes}`);
  assert.equal(Object.keys(tx.signatures).length, 1);
  assert.equal(msg.header.numSignerAccounts, 1);
  assert.equal(msg.staticAccounts[0], fx.payer);
  assert.ok(msg.addressTableLookups.length >= 1);

  const prog = (ix) => msg.staticAccounts[ix.programAddressIndex];
  const ixs = msg.instructions;
  assert.equal(prog(ixs[0]), COMPUTE_BUDGET); assert.equal(ixs[0].data[0], 2);
  assert.equal(Buffer.from(ixs[0].data).readUInt32LE(1), 120_000);
  assert.equal(prog(ixs[1]), COMPUTE_BUDGET); assert.equal(ixs[1].data[0], 3);
  assert.equal(ixs.filter((ix) => prog(ix) === COMPUTE_BUDGET).length, 2, 'only our two CB ix');
  assert.equal(ixs.filter((ix) => prog(ix) === JUPITER_V6).length, 1);
  assert.equal(prog(ixs.at(-2)), MEMO_PROGRAM);
  const last = ixs.at(-1);
  assert.equal(prog(last), TOKEN); assert.equal(last.data[0], 12);
  assert.equal(Buffer.from(last.data).readBigUInt64LE(1), BigInt(fx.amountAtomic));
  const refIdx = msg.staticAccounts.indexOf(fx.reference);
  assert.ok(refIdx > 0, 'reference is a static key');
  assert.ok(refIdx >= msg.staticAccounts.length - msg.header.numReadonlyNonSignerAccounts, 'reference read-only');
  assert.equal(last.accountIndices.at(-1), refIdx);
});

test('native SOL: payer wSOL account is created fresh (non-idempotent) so cleanup cannot close an existing one', async () => {
  const b = await buildSwapUsdcTx(params());
  const { msg } = decode(b.transactionBase64);
  const prog = (ix) => msg.staticAccounts[ix.programAddressIndex];
  const ataIxs = msg.instructions.filter((ix) => prog(ix) === 'ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL');
  assert.deepEqual(ataIxs.map((ix) => Array.from(ix.data)), [[0]]);
  await refused({ jup: { ...fx.jup, cleanupInstruction: null } }, 'NATIVE_SETUP_NOT_FRESH');
  await refused({ jup: { ...fx.jup, setupInstructions: fx.jup.setupInstructions.filter((ix) => ix.programId !== 'ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL') } }, 'NATIVE_SETUP_NOT_FRESH');
});

test('merchant ATA missing: CreateATAIdempotent inserted before memo+transfer', async () => {
  const b = await buildSwapUsdcTx(params({ createMerchantAta: true, memo: null }));
  const { msg } = decode(b.transactionBase64);
  const prog = (ix) => msg.staticAccounts[ix.programAddressIndex] ?? 'ALT';
  assert.equal(prog(msg.instructions.at(-2)), 'ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL');
  assert.equal(prog(msg.instructions.at(-1)), TOKEN);
});

test('quote policy (T09): ExactOut only, USDC output, outAmount >= A, threshold within max-in', async () => {
  await refused({ quote: { ...fx.quote, swapMode: 'ExactIn' } }, 'QUOTE_NOT_EXACT_OUT');
  await refused({ quote: { ...fx.quote, outputMint: NATIVE_MINT } }, 'QUOTE_WRONG_OUTPUT_MINT');
  await refused({ quote: { ...fx.quote, outAmount: String(BigInt(fx.amountAtomic) - 1n) } }, 'QUOTE_OUT_BELOW_AMOUNT');
  await refused({ maxInAtomic: BigInt(fx.quote.otherAmountThreshold) - 1n }, 'QUOTE_MAX_IN_ABOVE_LIMIT');
  assert.equal(checkJupiter(params()).maxIn, BigInt(fx.quote.otherAmountThreshold));
});

test('instruction policy (T25 builder side): program allowlist, single signer = payer, reference never inside swap/ALT', async () => {
  const x = '9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin';
  await refused({ jup: { ...fx.jup, swapInstruction: { ...fx.jup.swapInstruction, programId: x } } }, 'SWAP_PROGRAM_NOT_ALLOWED');
  await refused({ jup: { ...fx.jup, setupInstructions: [...fx.jup.setupInstructions, { programId: x, accounts: [], data: '' }] } }, 'SETUP_PROGRAM_NOT_ALLOWED');
  await refused({ jup: { ...fx.jup, cleanupInstruction: { programId: x, accounts: [], data: '' } } }, 'SETUP_PROGRAM_NOT_ALLOWED');
  await refused({ jup: { ...fx.jup, otherInstructions: [{ programId: x, accounts: [], data: '' }] } }, 'UNEXPECTED_OTHER_INSTRUCTIONS');
  const sw = fx.jup.swapInstruction;
  await refused({ jup: { ...fx.jup, swapInstruction: { ...sw, accounts: [...sw.accounts, { pubkey: x, isSigner: true, isWritable: false }] } } }, 'FOREIGN_SIGNER');
  await refused({ jup: { ...fx.jup, swapInstruction: { ...sw, accounts: [...sw.accounts, { pubkey: fx.reference, isSigner: false, isWritable: false }] } } }, 'REFERENCE_IN_SWAP');
  const alt = fx.jup.addressLookupTableAddresses[0];
  await refused({ lookupTables: { ...fx.lookupTables, [alt]: [...fx.lookupTables[alt], fx.reference] } }, 'REFERENCE_IN_ALT');
});

test('size/ALT policy (T12): missing ALT content refused; bloated tx refused', async () => {
  await refused({ lookupTables: {} }, 'ALT_NOT_LOADED');
  const sw = fx.jup.swapInstruction;
  const junk = Array.from({ length: 12 }, () => ({ programId: TOKEN, accounts: [], data: Buffer.alloc(120).toString('base64') }));
  await refused({ jup: { ...fx.jup, setupInstructions: [...fx.jup.setupInstructions, ...junk], swapInstruction: sw } }, 'TX_TOO_LARGE');
  await refused({ computeUnitLimit: 0 }, 'BAD_CU_LIMIT');
});

test('Jupiter route args decoded (shared_accounts_exact_out_route) and bounded', async () => {
  const r = decodeJupiterExactOut(fx.jup.swapInstruction);
  assert.equal(r.outAmount, BigInt(fx.quote.outAmount));
  assert.equal(r.quotedIn, BigInt(fx.quote.inAmount));
  assert.equal(r.slippageBps, fx.quote.slippageBps);
  assert.equal(r.platformFeeBps, 0);
  assert.ok(r.maxIn >= BigInt(fx.quote.otherAmountThreshold) && r.maxIn - BigInt(fx.quote.otherAmountThreshold) <= 1n);
  const sw = fx.jup.swapInstruction;
  const d = Buffer.from(sw.data, 'base64');
  const withOut = (n) => { const x = Buffer.from(d); x.writeBigUInt64LE(n, x.length - 19); return x.toString('base64'); };
  await refused({ jup: { ...fx.jup, swapInstruction: { ...sw, data: withOut(BigInt(fx.amountAtomic) - 1n) } } }, 'SWAP_OUT_BELOW_AMOUNT');
  const fee = Buffer.from(d); fee[fee.length - 1] = 20;
  await refused({ jup: { ...fx.jup, swapInstruction: { ...sw, data: fee.toString('base64') } } }, 'SWAP_PLATFORM_FEE');
  const slip = Buffer.from(d); slip.writeUInt16LE(5000, slip.length - 3);
  await refused({ jup: { ...fx.jup, swapInstruction: { ...sw, data: slip.toString('base64') } } }, 'SWAP_MAX_IN_ABOVE_LIMIT');
  const disc = Buffer.from(d); disc[0] ^= 1;
  await refused({ jup: { ...fx.jup, swapInstruction: { ...sw, data: disc.toString('base64') } } }, 'SWAP_ROUTE_NOT_ALLOWED');
  const accts = sw.accounts.map((a, i) => (i === 8 ? { ...a, pubkey: NATIVE_MINT } : a));
  await refused({ jup: { ...fx.jup, swapInstruction: { ...sw, accounts: accts } } }, 'SWAP_ACCOUNTS_MISMATCH');
  const x = '9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin';
  const dst = sw.accounts.map((a, i) => (i === 6 ? { ...a, pubkey: x } : a));
  await refused({ jup: { ...fx.jup, swapInstruction: { ...sw, accounts: dst } } }, 'SWAP_DESTINATION_NOT_PAYER_ATA');
  const src = sw.accounts.map((a, i) => (i === 3 ? { ...a, pubkey: x } : a));
  await refused({ jup: { ...fx.jup, swapInstruction: { ...sw, accounts: src } } }, 'SWAP_SOURCE_NOT_PAYER_ATA');
});

test('preflight (T10): SOL path needs maxIn + fee + rent; token path needs token balance', () => {
  const base = { inputMint: NATIVE_MINT, maxInAtomic: 1_670_780n, computeUnitLimit: 114_000, computeUnitPriceMicroLamports: 20_000n, signatures: 1, permanentRentLamports: 0n, temporaryRentLamports: TOKEN_ACCOUNT_RENT, payerInputTokenAtomic: null };
  const need = 1_670_780n + 5000n + 2280n + TOKEN_ACCOUNT_RENT;
  const ok = preflightBalances({ ...base, payerLamports: need });
  assert.equal(ok.ok, true); assert.equal(ok.requiredLamports, need);
  assert.equal(preflightBalances({ ...base, payerLamports: need - 1n }).code, 'INSUFFICIENT_SOL');
  const usdt = { ...base, inputMint: 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB', maxInAtomic: 100_547n, temporaryRentLamports: 0n, payerLamports: 1_000_000n };
  assert.equal(preflightBalances({ ...usdt, payerInputTokenAtomic: 100_546n }).code, 'INSUFFICIENT_INPUT_TOKEN');
  assert.equal(preflightBalances({ ...usdt, payerInputTokenAtomic: null }).code, 'INSUFFICIENT_INPUT_TOKEN');
  assert.equal(preflightBalances({ ...usdt, payerInputTokenAtomic: 100_547n }).ok, true);
});

test('ALT decoder: 56-byte header then 32-byte keys', () => {
  const keys = [Buffer.alloc(32, 1), Buffer.alloc(32, 2)];
  const data = Buffer.concat([Buffer.alloc(56), ...keys]).toString('base64');
  const enc = (b) => getBase58Decoder().decode(b);
  assert.deepEqual(decodeLookupTable(data, enc), keys.map((k) => enc(k)));
  assert.throws(() => decodeLookupTable(Buffer.alloc(57).toString('base64'), enc), SwapPolicyError);
});
