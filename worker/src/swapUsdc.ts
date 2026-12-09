// C2: atomic "pay with any token" Solana Pay transaction (unsigned v0 + ALTs).
// Instruction order (ADR-003/005/009, final transfer LAST):
//   [0] SetComputeUnitLimit (ours)      [1] SetComputeUnitPrice (ours)   <- Jupiter's CB ix are dropped
//   [..] Jupiter setup (create payer ATAs, wrap SOL)                     <- program allowlist
//   [..] Jupiter swap (JUP6, V1 ExactOut: delivers >= A USDC to payer's USDC ATA)
//   [..] Jupiter cleanup (unwrap wSOL)                                   <- program allowlist
//   [..] CreateAssociatedTokenIdempotent(merchant USDC ATA) if missing
//   [..] Memo (optional)
//   [n] TransferChecked(A) payer USDC ATA -> merchant USDC ATA, + reference read-only   <- last
// If the swap delivers less than A, the final TransferChecked fails and the WHOLE tx reverts.
import {
  AccountRole,
  address,
  appendTransactionMessageInstructions,
  compileTransaction,
  compressTransactionMessageUsingAddressLookupTables,
  createNoopSigner,
  createTransactionMessage,
  getBase64EncodedWireTransaction,
  pipe,
  setTransactionMessageFeePayerSigner,
  setTransactionMessageLifetimeUsingBlockhash,
  type Address,
  type Blockhash,
  type Instruction,
} from '@solana/kit';
import {
  getCreateAssociatedTokenIdempotentInstruction,
  getTransferCheckedInstruction,
} from '@solana-program/token';
import { getAddMemoInstruction } from '@solana-program/memo';
import { ata, MEMO_PROGRAM } from './directUsdc.ts';

export const JUPITER_V6 = 'JUP6LkbZbjS1jKKwapdHNy74zcZ3tLUZoi5QNyVTaV4';
export const COMPUTE_BUDGET = 'ComputeBudget111111111111111111111111111111';
export const SYSTEM_PROGRAM = '11111111111111111111111111111111';
export const TOKEN_PROGRAM = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA';
export const ATA_PROGRAM = 'ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL';
export const TOKEN_2022_PROGRAM = 'TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb';
/** Programs allowed in Jupiter setup/cleanup. Anything else = fail closed. */
export const SETUP_CLEANUP_ALLOWLIST = new Set([SYSTEM_PROGRAM, TOKEN_PROGRAM, TOKEN_2022_PROGRAM, ATA_PROGRAM]);
export const MAX_TX_BYTES = 1232;

export interface JupAccountMeta { pubkey: string; isSigner: boolean; isWritable: boolean }
export interface JupIx { programId: string; accounts: JupAccountMeta[]; data: string }
export interface JupSwapInstructions {
  computeBudgetInstructions?: JupIx[];
  setupInstructions?: JupIx[];
  swapInstruction: JupIx;
  cleanupInstruction?: JupIx | null;
  otherInstructions?: JupIx[];
  addressLookupTableAddresses?: string[];
}
export interface JupQuote { inputMint: string; outputMint: string; inAmount: string; outAmount: string; otherAmountThreshold: string; swapMode: string; slippageBps: number }

export interface SwapUsdcParams {
  payer: string;
  recipient: string;
  mint: string; // USDC
  decimals: number;
  amountAtomic: bigint;
  reference: string;
  memo: string | null;
  createMerchantAta: boolean;
  blockhash: string;
  lastValidBlockHeight: bigint;
  quote: JupQuote;
  jup: JupSwapInstructions;
  /** ALT address -> its addresses (fetched on-chain by the caller). */
  lookupTables: Record<string, string[]>;
  computeUnitLimit: number;
  computeUnitPriceMicroLamports: bigint;
  /** Max input the payer may spend (atomic units of inputMint); default = quote.otherAmountThreshold. */
  maxInAtomic?: bigint;
  /** TEST ONLY (C4/T08): transfer a different amount than the quote covers, to prove on-chain atomic revert. */
  testOnlyTransferAmountAtomic?: bigint;
  /**
   * TEMPORARY wallet-scanner diagnostic (Phantom "request blocked"); never paid, never verified as a payment.
   * noMemoRef = full payment without memo + reference. noTransfer = swap only into the payer's own USDC ATA.
   */
  diagVariant?: DiagVariant;
}

/** TEMPORARY wallet-scanner diagnostics. noRef = memo kept, reference dropped; noMemo = reference kept, memo dropped. */
export type DiagVariant = 'noMemoRef' | 'noTransfer' | 'noRef' | 'noMemo';
export const DIAG_VARIANTS: readonly string[] = ['noMemoRef', 'noTransfer', 'noRef', 'noMemo'];

export interface BuiltSwapTx {
  transactionBase64: string;
  sizeBytes: number;
  instructionCount: number;
  payerUsdcAta: string;
  merchantAta: string;
  maxInAtomic: string;
  droppedJupiterComputeBudget: number;
  lookupTablesUsed: string[];
}

export class SwapPolicyError extends Error {
  code: string;
  constructor(code: string, detail?: string) { super(detail ? `${code}: ${detail}` : code); this.code = code; }
}

const b64ToBytes = (s: string) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));

function role(a: JupAccountMeta): AccountRole {
  if (a.isSigner) return a.isWritable ? AccountRole.WRITABLE_SIGNER : AccountRole.READONLY_SIGNER;
  return a.isWritable ? AccountRole.WRITABLE : AccountRole.READONLY;
}

function toIx(j: JupIx): Instruction {
  return { programAddress: address(j.programId), accounts: j.accounts.map((a) => ({ address: address(a.pubkey), role: role(a) })), data: b64ToBytes(j.data) };
}

function u32le(n: number): Uint8Array { const b = new Uint8Array(4); new DataView(b.buffer).setUint32(0, n, true); return b; }
function u64le(n: bigint): Uint8Array { const b = new Uint8Array(8); new DataView(b.buffer).setBigUint64(0, n, true); return b; }

export function setComputeUnitLimitIx(units: number): Instruction {
  return { programAddress: address(COMPUTE_BUDGET), accounts: [], data: Uint8Array.of(2, ...u32le(units)) };
}
export function setComputeUnitPriceIx(microLamports: bigint): Instruction {
  return { programAddress: address(COMPUTE_BUDGET), accounts: [], data: Uint8Array.of(3, ...u64le(microLamports)) };
}

/** Policy on Jupiter's response before anything is composed. Throws SwapPolicyError. */
export function checkJupiter(p: SwapUsdcParams): { maxIn: bigint } {
  const q = p.quote;
  if (q.swapMode !== 'ExactOut') throw new SwapPolicyError('QUOTE_NOT_EXACT_OUT', q.swapMode);
  if (q.outputMint !== p.mint) throw new SwapPolicyError('QUOTE_WRONG_OUTPUT_MINT', q.outputMint);
  if (q.inputMint === p.mint) throw new SwapPolicyError('QUOTE_INPUT_IS_USDC');
  if (BigInt(q.outAmount) < p.amountAtomic) throw new SwapPolicyError('QUOTE_OUT_BELOW_AMOUNT', `${q.outAmount} < ${p.amountAtomic}`);
  const maxIn = p.maxInAtomic ?? BigInt(q.otherAmountThreshold);
  if (BigInt(q.otherAmountThreshold) > maxIn) throw new SwapPolicyError('QUOTE_MAX_IN_ABOVE_LIMIT', `${q.otherAmountThreshold} > ${maxIn}`);

  const j = p.jup;
  if (!j.swapInstruction || j.swapInstruction.programId !== JUPITER_V6) throw new SwapPolicyError('SWAP_PROGRAM_NOT_ALLOWED', j.swapInstruction?.programId);
  for (const ix of [...(j.setupInstructions ?? []), ...(j.cleanupInstruction ? [j.cleanupInstruction] : [])]) {
    if (!SETUP_CLEANUP_ALLOWLIST.has(ix.programId)) throw new SwapPolicyError('SETUP_PROGRAM_NOT_ALLOWED', ix.programId);
  }
  for (const ix of j.computeBudgetInstructions ?? []) if (ix.programId !== COMPUTE_BUDGET) throw new SwapPolicyError('CB_PROGRAM_MISMATCH', ix.programId);
  const others = (j.otherInstructions ?? []).filter((ix) => ix.programId !== COMPUTE_BUDGET);
  if (others.length > 0) throw new SwapPolicyError('UNEXPECTED_OTHER_INSTRUCTIONS', others.map((i) => i.programId).join(','));

  const kept = [...(j.setupInstructions ?? []), j.swapInstruction, ...(j.cleanupInstruction ? [j.cleanupInstruction] : [])];
  for (const ix of kept) {
    for (const a of ix.accounts) {
      if (a.isSigner && a.pubkey !== p.payer) throw new SwapPolicyError('FOREIGN_SIGNER', a.pubkey);
      if (a.pubkey === p.reference) throw new SwapPolicyError('REFERENCE_IN_SWAP');
    }
  }
  const route = decodeJupiterExactOut(j.swapInstruction);
  if (route.outAmount < p.amountAtomic) throw new SwapPolicyError('SWAP_OUT_BELOW_AMOUNT', `${route.outAmount}`);
  if (route.platformFeeBps !== 0) throw new SwapPolicyError('SWAP_PLATFORM_FEE');
  if (route.maxIn > maxIn) throw new SwapPolicyError('SWAP_MAX_IN_ABOVE_LIMIT', `${route.maxIn} > ${maxIn}`);
  const sa = j.swapInstruction.accounts;
  if (sa[2]?.pubkey !== p.payer || sa[8]?.pubkey !== p.mint || sa[7]?.pubkey !== q.inputMint) throw new SwapPolicyError('SWAP_ACCOUNTS_MISMATCH');
  return { maxIn };
}

// Anchor discriminator sha256("global:shared_accounts_exact_out_route")[0..8]. Other Jupiter routes = fail closed.
export const SHARED_ACCOUNTS_EXACT_OUT_ROUTE = Uint8Array.of(0xb0, 0xd1, 0x69, 0xa8, 0x9a, 0x7d, 0x45, 0x3e);

/** Fixed tail of the route args: out_amount u64, quoted_in_amount u64, slippage_bps u16, platform_fee_bps u8. */
export function decodeJupiterExactOut(ix: JupIx): { outAmount: bigint; quotedIn: bigint; slippageBps: number; platformFeeBps: number; maxIn: bigint } {
  const d = b64ToBytes(ix.data);
  if (d.length < 8 + 19 || !SHARED_ACCOUNTS_EXACT_OUT_ROUTE.every((b, i) => d[i] === b)) throw new SwapPolicyError('SWAP_ROUTE_NOT_ALLOWED');
  const v = new DataView(d.buffer, d.byteOffset + d.length - 19, 19);
  const outAmount = v.getBigUint64(0, true);
  const quotedIn = v.getBigUint64(8, true);
  const slippageBps = v.getUint16(16, true);
  const platformFeeBps = v.getUint8(18);
  const maxIn = (quotedIn * BigInt(10_000 + slippageBps) + 9_999n) / 10_000n; // ceil, conservative
  return { outAmount, quotedIn, slippageBps, platformFeeBps, maxIn };
}

export async function buildSwapUsdcTx(p: SwapUsdcParams): Promise<BuiltSwapTx> {
  if (p.amountAtomic <= 0n) throw new SwapPolicyError('BAD_AMOUNT');
  if (!Number.isInteger(p.computeUnitLimit) || p.computeUnitLimit < 1 || p.computeUnitLimit > 1_400_000) throw new SwapPolicyError('BAD_CU_LIMIT');
  const { maxIn } = checkJupiter(p);

  const payer = address(p.payer);
  const recipient = address(p.recipient);
  const mint = address(p.mint);
  const payerSigner = createNoopSigner(payer);
  const payerUsdcAta = await ata(payer, mint);
  const merchantAta = await ata(recipient, mint);
  // Swap must take from the payer's own input ATA and deliver into the payer's USDC ATA (the transfer source).
  // Otherwise a payer with pre-existing USDC could fund the merchant while swap output goes elsewhere.
  const sa = p.jup.swapInstruction.accounts;
  if (sa[6]?.pubkey !== payerUsdcAta) throw new SwapPolicyError('SWAP_DESTINATION_NOT_PAYER_ATA', sa[6]?.pubkey);
  if (sa[3]?.pubkey !== (await ata(payer, address(p.quote.inputMint)))) throw new SwapPolicyError('SWAP_SOURCE_NOT_PAYER_ATA', sa[3]?.pubkey);
  return composeSwapTx(p, maxIn);
}

/** Composition without policy checks. Exported ONLY so fixture generators can build hostile variants. */
export async function composeSwapTx(p: SwapUsdcParams, maxIn: bigint): Promise<BuiltSwapTx> {
  const payer = address(p.payer);
  const recipient = address(p.recipient);
  const mint = address(p.mint);
  const payerSigner = createNoopSigner(payer);
  const payerUsdcAta = await ata(payer, mint);
  const merchantAta = await ata(recipient, mint);

  const j = p.jup;
  const ixs: Instruction[] = [
    setComputeUnitLimitIx(p.computeUnitLimit),
    setComputeUnitPriceIx(p.computeUnitPriceMicroLamports),
    ...(j.setupInstructions ?? []).map(toIx),
    toIx(j.swapInstruction),
    ...(j.cleanupInstruction ? [toIx(j.cleanupInstruction)] : []),
  ];
  if (p.diagVariant !== 'noTransfer') {
    if (p.createMerchantAta) ixs.push(getCreateAssociatedTokenIdempotentInstruction({ payer: payerSigner, ata: merchantAta, owner: recipient, mint }));
    const keepMemo = p.diagVariant !== 'noMemoRef' && p.diagVariant !== 'noMemo';
    const keepRef = p.diagVariant !== 'noMemoRef' && p.diagVariant !== 'noRef';
    if (p.memo !== null && keepMemo) ixs.push(getAddMemoInstruction({ memo: p.memo }, { programAddress: MEMO_PROGRAM }));
    const transfer = getTransferCheckedInstruction({ source: payerUsdcAta, mint, destination: merchantAta, authority: payerSigner, amount: p.testOnlyTransferAmountAtomic ?? p.amountAtomic, decimals: p.decimals });
    ixs.push(!keepRef ? transfer : { ...transfer, accounts: [...transfer.accounts, { address: address(p.reference), role: AccountRole.READONLY }] });
  }

  // Only Jupiter's own ALTs. The reference is never in them, so it stays a static key (verifier rule).
  const altInput: Record<Address, Address[]> = {};
  for (const alt of j.addressLookupTableAddresses ?? []) {
    const content = p.lookupTables[alt];
    if (!content) throw new SwapPolicyError('ALT_NOT_LOADED', alt);
    if (content.includes(p.reference)) throw new SwapPolicyError('REFERENCE_IN_ALT', alt);
    altInput[address(alt)] = content.map((a) => address(a));
  }

  const message = pipe(
    createTransactionMessage({ version: 0 }),
    (m) => setTransactionMessageFeePayerSigner(payerSigner, m),
    (m) => setTransactionMessageLifetimeUsingBlockhash({ blockhash: p.blockhash as Blockhash, lastValidBlockHeight: p.lastValidBlockHeight }, m),
    (m) => appendTransactionMessageInstructions(ixs, m),
    (m) => compressTransactionMessageUsingAddressLookupTables(m, altInput),
  );
  const tx = compileTransaction(message);
  const transactionBase64 = getBase64EncodedWireTransaction(tx);
  const sizeBytes = base64ByteLength(transactionBase64);
  if (sizeBytes > MAX_TX_BYTES) throw new SwapPolicyError('TX_TOO_LARGE', `${sizeBytes} > ${MAX_TX_BYTES}`);
  return {
    transactionBase64, sizeBytes, instructionCount: ixs.length, payerUsdcAta, merchantAta, maxInAtomic: maxIn.toString(),
    droppedJupiterComputeBudget: (j.computeBudgetInstructions ?? []).length, lookupTablesUsed: Object.keys(altInput),
  };
}

function base64ByteLength(b64: string): number {
  const pad = b64.endsWith('==') ? 2 : b64.endsWith('=') ? 1 : 0;
  return (b64.length / 4) * 3 - pad;
}

export const NATIVE_MINT = 'So11111111111111111111111111111111111111112';
/** Unit-test default only. Callers MUST use getMinimumBalanceForRentExemption(165) (mainnet returned 1,488,440 on 2026-12-08). */
export const TOKEN_ACCOUNT_RENT = 2_039_280n;

export interface PreflightInput {
  inputMint: string;
  maxInAtomic: bigint;
  payerLamports: bigint;
  payerInputTokenAtomic: bigint | null; // null = no ATA for a non-SOL input
  computeUnitLimit: number;
  computeUnitPriceMicroLamports: bigint;
  signatures: number;
  /** Rent the payer pays and does NOT get back in this tx (merchant ATA, payer USDC ATA, ...). */
  permanentRentLamports: bigint;
  /** wSOL ATA rent when wrapping SOL (refunded by cleanup, but must be present during the tx). */
  temporaryRentLamports: bigint;
}

/** T10: refuse before the wallet opens if the payer cannot cover max input + fees + rent. */
export function preflightBalances(p: PreflightInput): { ok: true; requiredLamports: bigint; feeLamports: bigint } | { ok: false; code: 'INSUFFICIENT_SOL' | 'INSUFFICIENT_INPUT_TOKEN'; requiredLamports: bigint; detail: string } {
  const feeLamports = 5000n * BigInt(p.signatures) + (BigInt(p.computeUnitLimit) * p.computeUnitPriceMicroLamports + 999_999n) / 1_000_000n;
  const swapSol = p.inputMint === NATIVE_MINT ? p.maxInAtomic : 0n;
  const requiredLamports = swapSol + feeLamports + p.permanentRentLamports + p.temporaryRentLamports;
  if (p.payerLamports < requiredLamports) return { ok: false, code: 'INSUFFICIENT_SOL', requiredLamports, detail: `${p.payerLamports} < ${requiredLamports}` };
  if (p.inputMint !== NATIVE_MINT && (p.payerInputTokenAtomic ?? 0n) < p.maxInAtomic) {
    return { ok: false, code: 'INSUFFICIENT_INPUT_TOKEN', requiredLamports, detail: `${p.payerInputTokenAtomic ?? 'no ATA'} < ${p.maxInAtomic}` };
  }
  return { ok: true, requiredLamports, feeLamports };
}

/** Decodes an on-chain Address Lookup Table account (base64 data) into its address list. */
export function decodeLookupTable(dataBase64: string, encodeBase58: (b: Uint8Array) => string): string[] {
  const d = b64ToBytes(dataBase64);
  const META = 56; // u32 type, u64 deactivation slot, u64 last extended slot, u8 start index, option<pubkey> authority (1+32), u16 padding
  if (d.length < META || (d.length - META) % 32 !== 0) throw new SwapPolicyError('ALT_MALFORMED', String(d.length));
  const out: string[] = [];
  for (let o = META; o < d.length; o += 32) out.push(encodeBase58(d.subarray(o, o + 32)));
  return out;
}
