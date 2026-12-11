// B5: independent on-chain verification of a Solana Pay direct-USDC payment.
// Pure function over a `getTransaction(encoding:"json", maxSupportedTransactionVersion:0)` result,
// so it can be tested against real devnet fixtures and forged variants.
// Policy (ADR-003/004, 03_ARCHITECTURE security rules):
//   - tx succeeded (meta.err null)
//   - exactly one top-level TransferChecked matching mint/decimals/destination ATA/amount/reference
//   - that transfer is the LAST top-level instruction (only wallet-added Lighthouse asserts on payer-owned accounts may follow)
//   - reference is a STATIC, read-only, non-signer account key of that instruction
//   - merchant ATA token balance delta (post - pre, same mint) == amount exactly
import { base58Decode } from './solanaPay.ts';

export const TOKEN_PROGRAM = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA';
/** Lighthouse assertion program: wallets (Phantom) append trailing guard asserts when signing. */
export const LIGHTHOUSE_PROGRAM = 'L2TExMFKdjpN9kozasaurPirfHy9P8sbXoAN1qA3S95';
const MAX_LIGHTHOUSE = 4;

export interface VerifyTerms {
  mint: string;
  decimals: number;
  amountAtomic: bigint;
  merchantAta: string;
  reference: string;
}

export type VerifyResult =
  | {
      ok: true;
      slot: number;
      blockTime: number | null;
      amountAtomic: bigint;
      payer: string;
      transferIndex: number;
      feeLamports: number | null;
      debitMint: string | null;
      debitAtomic: bigint | null;
    }
  | { ok: false; code: VerifyCode; detail?: string };

export type VerifyCode =
  | 'TX_NOT_FOUND' | 'TX_FAILED' | 'MALFORMED' | 'REFERENCE_NOT_FOUND' | 'REFERENCE_NOT_STATIC' | 'REFERENCE_WRITABLE_OR_SIGNER'
  | 'NO_MATCHING_TRANSFER' | 'MULTIPLE_MATCHING_TRANSFERS' | 'TRANSFER_NOT_LAST' | 'BALANCE_DELTA_MISMATCH';

const fail = (code: VerifyCode, detail?: string): VerifyResult => ({ ok: false, code, detail });

function u64le(b: Uint8Array, off: number): bigint {
  let v = 0n;
  for (let i = 7; i >= 0; i--) v = (v << 8n) | BigInt(b[off + i]);
  return v;
}

export function verifyPaymentTx(tx: any, t: VerifyTerms): VerifyResult {
  if (!tx) return fail('TX_NOT_FOUND');
  const meta = tx.meta;
  const msg = tx.transaction?.message;
  if (!meta || !msg || !Array.isArray(msg.accountKeys) || !Array.isArray(msg.instructions)) return fail('MALFORMED');
  if (meta.err !== null) return fail('TX_FAILED', JSON.stringify(meta.err));

  const staticKeys: string[] = msg.accountKeys;
  const loaded = meta.loadedAddresses ?? { writable: [], readonly: [] };
  const keys = [...staticKeys, ...(loaded.writable ?? []), ...(loaded.readonly ?? [])];
  const h = msg.header;
  const nStatic = staticKeys.length;
  const isSigner = (i: number) => i < h.numRequiredSignatures;
  const isWritable = (i: number) => {
    if (i >= nStatic) return i < nStatic + (loaded.writable ?? []).length;
    if (i < h.numRequiredSignatures) return i < h.numRequiredSignatures - h.numReadonlySignedAccounts;
    return i < nStatic - h.numReadonlyUnsignedAccounts;
  };

  const refIdx = keys.indexOf(t.reference);
  if (refIdx < 0) return fail('REFERENCE_NOT_FOUND');

  const matches: number[] = [];
  let refProblem: VerifyCode | null = null;
  msg.instructions.forEach((ix: any, n: number) => {
    if (keys[ix.programIdIndex] !== TOKEN_PROGRAM) return;
    const data = base58Decode(ix.data ?? '');
    if (!data || data.length !== 10 || data[0] !== 12) return; // TransferChecked
    const a: number[] = ix.accounts;
    if (a.length < 4) return;
    if (keys[a[1]] !== t.mint || keys[a[2]] !== t.merchantAta) return;
    if (u64le(data, 1) !== t.amountAtomic || data[9] !== t.decimals) return;
    const extras = a.slice(4);
    if (!extras.some((i) => keys[i] === t.reference)) return;
    const ri = extras.find((i) => keys[i] === t.reference)!;
    if (ri >= nStatic) refProblem = 'REFERENCE_NOT_STATIC';
    else if (isWritable(ri) || isSigner(ri)) refProblem = 'REFERENCE_WRITABLE_OR_SIGNER';
    matches.push(n);
  });
  if (refProblem) return fail(refProblem);
  if (matches.length === 0) return fail('NO_MATCHING_TRANSFER');
  if (matches.length > 1) return fail('MULTIPLE_MATCHING_TRANSFERS', String(matches.length));
  // Transfer must be the last instruction, except for a trailing block of wallet-added Lighthouse
  // asserts that only touch the fee payer (signer) or accounts owned by it (pre token balance owner).
  const ixs = msg.instructions;
  let lh = 0;
  while (lh < ixs.length && keys[ixs[ixs.length - 1 - lh].programIdIndex] === LIGHTHOUSE_PROGRAM) lh++;
  const payer = staticKeys[0];
  const payerOwned = new Set([payer, ...[...(meta.preTokenBalances ?? []), ...(meta.postTokenBalances ?? [])]
    .filter((b: any) => b.owner === payer).map((b: any) => keys[b.accountIndex])]);
  const lhOk = lh <= MAX_LIGHTHOUSE && ixs.slice(ixs.length - lh).every((ix: any) => ix.accounts.length > 0 && ix.accounts.every((i: number) => payerOwned.has(keys[i])));
  if (matches[0] !== ixs.length - 1 - (lhOk ? lh : 0)) return fail('TRANSFER_NOT_LAST', `index ${matches[0]}`);

  const merchantIdx = keys.indexOf(t.merchantAta);
  const bal = (arr: any[] | undefined) => {
    const b = (arr ?? []).find((x) => x.accountIndex === merchantIdx && x.mint === t.mint);
    return b ? BigInt(b.uiTokenAmount.amount) : 0n; // missing pre = ATA created in this tx
  };
  const delta = bal(meta.postTokenBalances) - bal(meta.preTokenBalances);
  if (delta !== t.amountAtomic) return fail('BALANCE_DELTA_MISMATCH', `${delta} != ${t.amountAtomic}`);

  const feeLamports = typeof meta.fee === 'number' && Number.isFinite(meta.fee) && meta.fee >= 0 ? Math.trunc(meta.fee) : null;
  const { debitMint, debitAtomic } = extractPayerTokenDebit(meta, keys, payer, t.mint);

  return {
    ok: true,
    slot: tx.slot,
    blockTime: tx.blockTime ?? null,
    amountAtomic: delta,
    payer,
    transferIndex: matches[0],
    feeLamports,
    debitMint,
    debitAtomic,
  };
}

/** Extracts actual payer SPL token debit from pre/post token balances when both sides exist; never invents missing figures. */
function extractPayerTokenDebit(meta: any, _keys: string[], payer: string, expectedMint: string): { debitMint: string | null; debitAtomic: bigint | null } {
  const preArr: any[] = meta.preTokenBalances ?? [];
  const postArr: any[] = meta.postTokenBalances ?? [];
  if (preArr.length === 0 || postArr.length === 0) return { debitMint: null, debitAtomic: null };

  const preByIdx = new Map<string, bigint>();
  const postByIdx = new Map<string, bigint>();
  const mintsSeen = new Set<string>();
  for (const b of preArr) {
    if (b?.owner !== payer || !b?.mint) continue;
    const key = `${b.accountIndex}:${b.mint}`;
    preByIdx.set(key, (preByIdx.get(key) ?? 0n) + BigInt(b.uiTokenAmount.amount));
    mintsSeen.add(b.mint);
  }
  for (const b of postArr) {
    if (b?.owner !== payer || !b?.mint) continue;
    const key = `${b.accountIndex}:${b.mint}`;
    postByIdx.set(key, (postByIdx.get(key) ?? 0n) + BigInt(b.uiTokenAmount.amount));
  }
  // Compute net debit (pre - post) per mint owned by payer across matched pre/post entries.
  const mintDebit = new Map<string, bigint>();
  for (const [key, pre] of preByIdx) {
    const post = postByIdx.get(key);
    if (post === undefined) continue; // missing post entry is not proof of full drain without knowing account close
    const mint = key.slice(key.indexOf(':') + 1);
    const diff = pre - post;
    if (diff > 0n) mintDebit.set(mint, (mintDebit.get(mint) ?? 0n) + diff);
  }
  for (const [mint, amt] of mintDebit) {
    if (mint !== expectedMint && amt > 0n) return { debitMint: mint, debitAtomic: amt };
  }
  const directDebit = mintDebit.get(expectedMint);
  if (directDebit !== undefined && directDebit > 0n) return { debitMint: expectedMint, debitAtomic: directDebit };
  return { debitMint: null, debitAtomic: null };
}
