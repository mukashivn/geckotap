// Strict Solana Pay *transfer request* parser/encoder (POC policy, fail closed).
// Spec: solana:<recipient>?amount=&spl-token=&reference=&label=&message=&memo=
// POC policy on top of the spec: amount, spl-token (allowlisted per network) and exactly
// one reference are required; unknown or duplicated params are rejected; transaction
// requests (solana:https://...) are rejected.

export type Network = 'devnet' | 'mainnet';

export const USDC_MINTS: Record<Network, { mint: string; decimals: number }> = {
  devnet: { mint: '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU', decimals: 6 },
  mainnet: { mint: 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v', decimals: 6 },
};

export interface TransferRequest {
  recipient: string;
  mint: string;
  amountAtomic: bigint;
  reference: string;
  label: string | null;
  message: string | null;
  memo: string | null;
}

export class SolanaPayError extends Error {
  code: string;
  constructor(code: string, detail?: string) {
    super(detail ? `${code}: ${detail}` : code);
    this.code = code;
  }
}

const B58 = '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz';
const U64_MAX = (1n << 64n) - 1n;
const KNOWN = new Set(['amount', 'spl-token', 'reference', 'label', 'message', 'memo']);

export function base58Decode(s: string): Uint8Array | null {
  if (!s) return null;
  let n = 0n;
  for (const c of s) {
    const v = B58.indexOf(c);
    if (v < 0) return null;
    n = n * 58n + BigInt(v);
  }
  const bytes: number[] = [];
  while (n > 0n) { bytes.unshift(Number(n & 0xffn)); n >>= 8n; }
  for (const c of s) { if (c === '1') bytes.unshift(0); else break; }
  return Uint8Array.from(bytes);
}

export function isPubkey(s: string): boolean {
  return base58Decode(s)?.length === 32;
}

export function parseAmount(s: string, decimals: number): bigint {
  if (!/^(0|[1-9][0-9]*)(\.[0-9]+)?$/.test(s)) throw new SolanaPayError('BAD_AMOUNT', s);
  const [int, frac = ''] = s.split('.');
  if (frac.length > decimals) throw new SolanaPayError('BAD_AMOUNT', 'too many decimals');
  const atomic = BigInt(int) * 10n ** BigInt(decimals) + BigInt(frac.padEnd(decimals, '0') || '0');
  if (atomic === 0n || atomic > U64_MAX) throw new SolanaPayError('BAD_AMOUNT', 'out of range');
  return atomic;
}

export function formatAmount(atomic: bigint, decimals: number): string {
  if (atomic <= 0n || atomic > U64_MAX) throw new SolanaPayError('BAD_AMOUNT', 'out of range');
  const base = 10n ** BigInt(decimals);
  const frac = (atomic % base).toString().padStart(decimals, '0').replace(/0+$/, '');
  return frac ? `${atomic / base}.${frac}` : `${atomic / base}`;
}

function decode(v: string): string {
  try { return decodeURIComponent(v.replace(/\+/g, ' ')); } catch { throw new SolanaPayError('BAD_ENCODING'); }
}

export function parseTransferRequest(url: string, network: Network): TransferRequest {
  if (!url.startsWith('solana:')) throw new SolanaPayError('NOT_SOLANA_URL');
  const rest = url.slice('solana:'.length);
  const q = rest.indexOf('?');
  const path = q < 0 ? rest : rest.slice(0, q);
  const query = q < 0 ? '' : rest.slice(q + 1);
  const decodedPath = decode(path);
  if (/^https?:/i.test(decodedPath) || /^https?:/i.test(path)) throw new SolanaPayError('TRANSACTION_REQUEST_UNSUPPORTED');
  if (!isPubkey(decodedPath)) throw new SolanaPayError('BAD_RECIPIENT');

  const params = new Map<string, string[]>();
  for (const part of query ? query.split('&') : []) {
    const eq = part.indexOf('=');
    const key = decode(eq < 0 ? part : part.slice(0, eq));
    const value = decode(eq < 0 ? '' : part.slice(eq + 1));
    if (!KNOWN.has(key)) throw new SolanaPayError('UNKNOWN_PARAM', key);
    params.set(key, [...(params.get(key) ?? []), value]);
  }
  for (const [k, v] of params) if (k !== 'reference' && v.length > 1) throw new SolanaPayError('DUPLICATE_PARAM', k);
  const one = (k: string) => params.get(k)?.[0] ?? null;

  const amount = one('amount');
  const mint = one('spl-token');
  const refs = params.get('reference') ?? [];
  // Order of checks mirrors the Kotlin implementation so both return the same code.
  if (amount === null) throw new SolanaPayError('MISSING_AMOUNT');
  if (mint === null) throw new SolanaPayError('MISSING_SPL_TOKEN');
  const usdc = USDC_MINTS[network];
  if (mint !== usdc.mint) throw new SolanaPayError('MINT_NOT_ALLOWED', mint);
  const amountAtomic = parseAmount(amount, usdc.decimals);
  if (refs.length === 0) throw new SolanaPayError('MISSING_REFERENCE');
  if (refs.length > 1) throw new SolanaPayError('MULTIPLE_REFERENCES');
  if (!isPubkey(refs[0])) throw new SolanaPayError('BAD_REFERENCE');

  return { recipient: decodedPath, mint, amountAtomic, reference: refs[0], label: one('label'), message: one('message'), memo: one('memo') };
}

export function encodeTransferRequest(r: TransferRequest, network: Network): string {
  const usdc = USDC_MINTS[network];
  if (r.mint !== usdc.mint) throw new SolanaPayError('MINT_NOT_ALLOWED', r.mint);
  if (!isPubkey(r.recipient)) throw new SolanaPayError('BAD_RECIPIENT');
  if (!isPubkey(r.reference)) throw new SolanaPayError('BAD_REFERENCE');
  const parts = [
    `amount=${formatAmount(r.amountAtomic, usdc.decimals)}`,
    `spl-token=${r.mint}`,
    `reference=${r.reference}`,
  ];
  if (r.label !== null) parts.push(`label=${encodeURIComponent(r.label)}`);
  if (r.message !== null) parts.push(`message=${encodeURIComponent(r.message)}`);
  if (r.memo !== null) parts.push(`memo=${encodeURIComponent(r.memo)}`);
  return `solana:${r.recipient}?${parts.join('&')}`;
}
