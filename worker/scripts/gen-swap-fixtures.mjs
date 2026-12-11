// Generates fixtures/swap/cases.json for the Android swap-path verifier tests,
// from the REAL captured Jupiter V1 response (fixtures/swap/sol-usdc-mainnet.json).
// Run (from worker/): node --disable-warning=ExperimentalWarning --experimental-strip-types scripts/gen-swap-fixtures.mjs
import { readFileSync, writeFileSync } from 'node:fs';
import { buildSwapUsdcTx, composeSwapTx, decodeJupiterExactOut, freshWsolSetup } from '../src/swapUsdc.ts';
import { ata } from '../src/directUsdc.ts';
import { address } from '@solana/kit';

const fx = JSON.parse(readFileSync(new URL('../../fixtures/swap/sol-usdc-mainnet.json', import.meta.url), 'utf8'));
const USDC = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v';
const ATTACKER = '9WzDXwBbmkg8ZTbNMqUxvQRAyrZzDsGYdLVL9zYtAWWM';
const SYSTEM = '11111111111111111111111111111111';
const base = {
  payer: fx.payer, recipient: fx.recipient, mint: USDC, decimals: 6, amountAtomic: BigInt(fx.amountAtomic), reference: fx.reference,
  memo: 'geckotap-c3', createMerchantAta: false, blockhash: fx.blockhash, lastValidBlockHeight: BigInt(fx.lastValidBlockHeight),
  quote: fx.quote, jup: fx.jup, lookupTables: fx.lookupTables, computeUnitLimit: 114_000, computeUnitPriceMicroLamports: 20_000n,
};
// Hostile variants start from the same fresh-only wSOL setup the policy builder emits.
const idempotentJup = fx.jup;
fx.jup = await freshWsolSetup({ ...base });
base.jup = fx.jup;
const route = decodeJupiterExactOut(fx.jup.swapInstruction);
const maxIn = route.maxIn;
const sw = fx.jup.swapInstruction;
const swData = Buffer.from(sw.data, 'base64');
const withData = (mut) => { const b = Buffer.from(swData); mut(b); return { ...fx.jup, swapInstruction: { ...sw, data: b.toString('base64') } }; };
const withAcct = (i, pubkey, extra = {}) => ({ ...fx.jup, swapInstruction: { ...sw, accounts: sw.accounts.map((a, k) => (k === i ? { ...a, pubkey, ...extra } : a)) } });
const tx = async (over) => (await composeSwapTx({ ...base, ...over }, maxIn)).transactionBase64;
const payerUsdcAta = await ata(address(fx.payer), address(USDC));
/** Rewrites the final TransferChecked amount (data = 0x0c, u64 LE amount, u8 decimals) in the compiled tx. */
const withTransferAmount = (b64, amount) => {
  const t = Buffer.from(b64, 'base64');
  const want = Buffer.alloc(10); want[0] = 12; want.writeBigUInt64LE(base.amountAtomic, 1); want[9] = 6;
  const at = t.lastIndexOf(want);
  if (at < 0 || t.indexOf(want) !== at) throw new Error('TransferChecked data not unique');
  t.writeBigUInt64LE(amount, at + 1);
  return t.toString('base64');
};

const valid = [
  { name: 'swap SOL->USDC with memo', tx: (await buildSwapUsdcTx(base)).transactionBase64, memo: 'geckotap-c3' },
  { name: 'swap without memo', tx: (await buildSwapUsdcTx({ ...base, memo: null })).transactionBase64, memo: null },
  { name: 'swap + merchant ATA create', tx: (await buildSwapUsdcTx({ ...base, createMerchantAta: true })).transactionBase64, memo: 'geckotap-c3' },
];
const invalid = [
  { name: 'transfer to other recipient', tx: await tx({ recipient: ATTACKER }), code: 'DESTINATION_MISMATCH' },
  { name: 'transfer amount changed', tx: withTransferAmount(await tx({}), base.amountAtomic - 1n), code: 'AMOUNT_MISMATCH' },
  { name: 'jupiter out below amount', tx: await tx({ jup: withData((b) => b.writeBigUInt64LE(base.amountAtomic - 1n, b.length - 19)) }), code: 'SWAP_OUT_BELOW_AMOUNT' },
  { name: 'jupiter platform fee', tx: await tx({ jup: withData((b) => { b[b.length - 1] = 25; }) }), code: 'SWAP_PLATFORM_FEE' },
  { name: 'jupiter slippage raised', tx: await tx({ jup: withData((b) => b.writeUInt16LE(3000, b.length - 3)) }), code: 'SWAP_MAX_IN_MISMATCH' },
  { name: 'jupiter other route kind', tx: await tx({ jup: withData((b) => { b[0] ^= 1; }) }), code: 'SWAP_ROUTE_NOT_ALLOWED' },
  { name: 'swap output to attacker ATA', tx: await tx({ jup: withAcct(6, await ata(address(ATTACKER), address(USDC))) }), code: 'SWAP_ACCOUNTS_MISMATCH' },
  { name: 'extra signer in swap', tx: await tx({ jup: withAcct(11, ATTACKER, { isSigner: true }) }), code: 'SIGNER_POLICY' },
  { name: 'SOL transfer to attacker in setup', tx: await tx({ jup: { ...fx.jup, setupInstructions: fx.jup.setupInstructions.map((ix) => (ix.programId === SYSTEM ? { ...ix, accounts: [ix.accounts[0], { pubkey: ATTACKER, isSigner: false, isWritable: true }] } : ix)) } }), code: 'SETUP_POLICY' },
  { name: 'wSOL close to attacker', tx: await tx({ jup: { ...fx.jup, cleanupInstruction: { ...fx.jup.cleanupInstruction, accounts: [fx.jup.cleanupInstruction.accounts[0], { pubkey: ATTACKER, isSigner: false, isWritable: true }, fx.jup.cleanupInstruction.accounts[2]] } } }), code: 'SETUP_POLICY' },
  { name: 'unknown program injected', tx: await tx({ jup: { ...fx.jup, setupInstructions: [...fx.jup.setupInstructions, { programId: ATTACKER, accounts: [], data: '' }] } }), code: 'PROGRAM_NOT_ALLOWED' },
  { name: 'idempotent wSOL create (could close existing wSOL)', tx: await tx({ jup: idempotentJup }), code: 'SETUP_POLICY' },
  { name: 'native swap without wSOL close', tx: await tx({ jup: { ...fx.jup, cleanupInstruction: null } }), code: 'SETUP_POLICY' },
  { name: 'two jupiter swaps', tx: await tx({ jup: { ...fx.jup, setupInstructions: [...fx.jup.setupInstructions, sw] } }), code: 'SWAP_POLICY' },
];
writeFileSync(new URL('../../fixtures/swap/cases.json', import.meta.url), JSON.stringify({
  note: 'Generated by worker/scripts/gen-swap-fixtures.mjs from a real Jupiter V1 ExactOut response (mainnet, 2026-12-08). Not sendable (fixed blockhash).',
  payer: fx.payer, recipient: fx.recipient, mint: USDC, reference: fx.reference, amountAtomic: fx.amountAtomic,
  inputMint: fx.quote.inputMint, quotedIn: route.quotedIn.toString(), maxIn: maxIn.toString(), payerUsdcAta,
  lookupTables: fx.lookupTables, valid, invalid,
  // Same labels, amounts and accounts as "swap without memo", different route-plan bytes: a different route.
  routeVariant: { name: 'swap without memo, other route plan', tx: await tx({ memo: null, jup: withData((b) => { b[13] ^= 1; }) /* first route-plan step: AMM variant byte (after id u8 + vec len u32) */ }), memo: null },
}, null, 2));
console.log(`valid ${valid.length}, invalid ${invalid.length}`);
