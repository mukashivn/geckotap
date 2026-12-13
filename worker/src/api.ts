// Phase 0 HTTP API (B2/B3). Devnet-only unless ALLOWED_NETWORKS says otherwise.
//   POST /v1/invoices        {network, recipient, amountAtomic, label?, memo?}
//   GET  /v1/invoices/:id
//   POST /v1/payments/build  {invoiceId, payer, inputMint}   direct-USDC branch only (swap = Stage C)
// The Worker never signs. It returns an unsigned v0 tx that has already been simulated.
import { address, getAddressDecoder } from '@solana/kit';
import { buildDirectUsdcTx, ata } from './directUsdc.ts';
import { buildSwapUsdcTx, decodeLookupTable, preflightBalances, decodeJupiterExactOut, SwapPolicyError, NATIVE_MINT } from './swapUsdc.ts';
import { encodeTransferRequest, formatAmount, isPubkey, parseTransferRequest, SolanaPayError, USDC_MINTS, type Network } from './solanaPay.ts';
import { DuplicateReference, type Invoice, type Receipt, type Store } from './store.ts';
import { verifyPaymentTx, type VerifyCode } from './verify.ts';
import type { MarketService } from './market.ts';
import { ATTRIBUTION } from './market.ts';
import { FIAT_CURRENCIES, atomicToFiatMinor, currencyOf, fiatToAtomic, formatMinor, quoteView, type FiatService } from './fiat.ts';
import { paymentOptions } from './options.ts';

export interface Rpc {
  call<T = any>(network: Network, method: string, params: unknown[]): Promise<T>;
  /** Phone RPC proxy: forwards one JSON-RPC request and returns the upstream body text unchanged (errors included). */
  raw?(network: Network, body: string): Promise<string>;
}

/** Read/simulate/send methods the phone needs. Anything else is refused so the provider key cannot be used as an open relay. */
export const PROXY_RPC_METHODS = new Set([
  'getBalance', 'getTokenAccountBalance', 'getMultipleAccounts', 'simulateTransaction', 'sendTransaction',
  'getSignatureStatuses', 'getBlockHeight', 'getLatestBlockhash',
]);

export interface Deps {
  store: Store;
  rpc: Rpc;
  now: () => number;
  randomBytes: (n: number) => Uint8Array;
  allowedNetworks: Network[];
  /** Optional deployment cap (env MAX_AMOUNT_ATOMIC). Absent = product range only. */
  maxAmountAtomic?: bigint;
  /** Default invoice lifetime when the request has no `expirySeconds` (T009: 600 s). */
  invoiceTtlMs?: number;
  /** Stage C: Jupiter V1 client (mainnet only). Absent = swap disabled. */
  jupiter?: Jupiter;
  /** Optional mainnet-only cap (env MAX_MAINNET_AMOUNT_ATOMIC). Absent = no extra cap. */
  maxMainnetAmountAtomic?: bigint;
  computeUnitPriceMicroLamports?: bigint;
  sleep?: (ms: number) => Promise<void>;
  /** Stage D: CoinGecko market data (key stays in the Worker). */
  market?: MarketService;
  /** Feature 002: CoinGecko USDC price in fiat currencies (absent = fiat pricing disabled). */
  fiat?: FiatService;
  /** T005: per-isolate request throttle (absent = unlimited, e.g. unit tests). */
  rateLimiter?: RateLimiter;
  /** Separate, larger throttle for /v1/rpc/* (status polling would starve the API bucket). */
  rpcRateLimiter?: RateLimiter;
  limits?: Partial<Limits>;
}

// --- T005: every bound lives here --------------------------------------------------------
export interface Limits {
  /** Max request body, in bytes (not characters). Over = 413 BODY_TOO_LARGE. */
  maxBodyBytes: number;
  /** Max entries in POST /v1/options `mints` (quote fan-out). Over = 400 TOO_MANY_MINTS. */
  maxOptionMints: number;
  /** Per-client requests per window (CF-Connecting-IP). Over = 429 + Retry-After. */
  rateMax: number;
  rateWindowMs: number;
  /** Max distinct clients tracked per isolate; oldest evicted first. */
  rateMaxKeys: number;
  /** Per-attempt upstream timeouts (AbortSignal.timeout). */
  rpcTimeoutMs: number;
  jupiterTimeoutMs: number;
  coingeckoTimeoutMs: number;
  /** Hard cap on retries after the first attempt, whatever a caller configures. */
  maxRetries: number;
  /** Fixed delays between attempts; entry i is used before retry i+1. */
  rpcRetryDelaysMs: number[];
  jupiterRetryDelaysMs: number[];
}

export const LIMITS: Limits = {
  maxBodyBytes: 4096,
  maxOptionMints: 8,
  rateMax: 60,
  rateWindowMs: 60_000,
  rateMaxKeys: 5000,
  rpcTimeoutMs: 8000,
  jupiterTimeoutMs: 8000,
  coingeckoTimeoutMs: 4000,
  maxRetries: 2,
  rpcRetryDelaysMs: [250, 750],
  jupiterRetryDelaysMs: [2100], // keyless Jupiter allows 0.5 RPS
};

const limitsOf = (d: Deps): Limits => ({ ...LIMITS, ...d.limits });

/** Fixed-window counter per client key. In-memory, per isolate: a soft abuse brake, not an auth control. */
export class RateLimiter {
  private hits = new Map<string, { start: number; count: number }>();
  private max: number; private windowMs: number; private maxKeys: number;
  constructor(o: { max?: number; windowMs?: number; maxKeys?: number } = {}) {
    this.max = o.max ?? LIMITS.rateMax; this.windowMs = o.windowMs ?? LIMITS.rateWindowMs; this.maxKeys = o.maxKeys ?? LIMITS.rateMaxKeys;
  }
  get size() { return this.hits.size; }
  hit(key: string, now: number): { ok: boolean; retryAfterSec: number } {
    let e = this.hits.get(key);
    if (e && now - e.start >= this.windowMs) { this.hits.delete(key); e = undefined; }
    if (!e) {
      if (this.hits.size >= this.maxKeys) {
        for (const [k, v] of this.hits) if (now - v.start >= this.windowMs) this.hits.delete(k);
        while (this.hits.size >= this.maxKeys) this.hits.delete(this.hits.keys().next().value as string);
      }
      e = { start: now, count: 0 };
      this.hits.set(key, e);
    }
    if (e.count < this.max) { e.count++; return { ok: true, retryAfterSec: 0 }; }
    return { ok: false, retryAfterSec: Math.max(1, Math.ceil((e.start + this.windowMs - now) / 1000)) };
  }
}

/** Transient upstream failure: worth another attempt if the budget allows. */
class Transient extends Error {
  err: ApiError;
  constructor(err: ApiError) { super(err.code); this.err = err; }
}

interface RetryOpts {
  timeoutMs: number; retryDelaysMs: number[]; sleep: (ms: number) => Promise<void>;
  timeoutErr: () => ApiError; unreachableErr: () => ApiError; log: (event: string) => void;
}

/** Run `attempt` with a per-try abort timeout and at most LIMITS.maxRetries fixed-delay retries. */
async function withRetry<T>(o: RetryOpts, attempt: (signal: AbortSignal) => Promise<T>): Promise<T> {
  const retries = Math.min(o.retryDelaysMs.length, LIMITS.maxRetries);
  for (let i = 0; ; i++) {
    let err: ApiError;
    // Ref'd timer + AbortController (not AbortSignal.timeout, whose timer is unref'd and cannot be tested under a hung fetch).
    const ctl = new AbortController();
    const timer = setTimeout(() => ctl.abort(new DOMException('upstream timeout', 'TimeoutError')), o.timeoutMs);
    try {
      return await attempt(ctl.signal);
    } catch (e) {
      if (e instanceof Transient) err = e.err;
      else if (e instanceof ApiError) throw e;
      else if (e instanceof Error && (e.name === 'TimeoutError' || e.name === 'AbortError')) { o.log('timeout'); err = o.timeoutErr(); }
      else { o.log('unreachable'); err = o.unreachableErr(); } // never log e.message: it can embed the URL/key
    } finally {
      clearTimeout(timer);
    }
    if (i >= retries) throw err;
    await o.sleep(o.retryDelaysMs[i]);
  }
}

const defaultSleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

export interface UpstreamOpts { fetchImpl?: typeof fetch; sleep?: (ms: number) => Promise<void>; timeoutMs?: number; retryDelaysMs?: number[]; }

export interface Jupiter {
  quote(q: Record<string, string>): Promise<any>;
  swapInstructions(body: unknown): Promise<any>;
}

/** POC input allowlist (mainnet). Token-2022 inputs are out of scope for Phase 0. */
export const SWAP_INPUTS: Record<string, { symbol: string; decimals: number }> = {
  [NATIVE_MINT]: { symbol: 'SOL', decimals: 9 },
  Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB: { symbol: 'USDT', decimals: 6 },
  JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN: { symbol: 'JUP', decimals: 6 },
  DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263: { symbol: 'BONK', decimals: 5 },
};

export function httpJupiter(base = 'https://api.jup.ag/swap/v1', o: UpstreamOpts = {}): Jupiter {
  const f = o.fetchImpl ?? fetch;
  const call = (path: string, init?: RequestInit) => {
    const label = path.split('?')[0]; // path only: query strings carry mints/amounts
    return withRetry({
      timeoutMs: o.timeoutMs ?? LIMITS.jupiterTimeoutMs, retryDelaysMs: o.retryDelaysMs ?? LIMITS.jupiterRetryDelaysMs, sleep: o.sleep ?? defaultSleep,
      timeoutErr: () => new ApiError(504, 'JUPITER_TIMEOUT'), unreachableErr: () => new ApiError(502, 'JUPITER_UNREACHABLE'),
      log: (ev) => console.error('jupiter_' + ev, label),
    }, async (signal) => {
      const r = await f(`${base}${path}`, { ...init, signal });
      const t = await r.text();
      if (!r.ok) {
        console.error('jupiter_http', label, r.status);
        const err = new ApiError(502, 'JUPITER_HTTP', { status: r.status });
        throw r.status === 429 || r.status >= 500 ? new Transient(err) : err;
      }
      try { return JSON.parse(t); } catch { throw new ApiError(502, 'JUPITER_BAD_RESPONSE'); }
    });
  };
  return {
    quote: (q) => call(`/quote?${new URLSearchParams(q)}`),
    swapInstructions: (body) => call('/swap-instructions', { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(body) }),
  };
}

export class ApiError extends Error {
  status: number; code: string; detail: unknown;
  constructor(status: number, code: string, detail?: unknown) { super(code); this.status = status; this.code = code; this.detail = detail; }
}

/**
 * Product range for NEW invoices (USDC atomic, 6 decimals). Owner decision 2026-12-13: no business maximum; the upper
 * bound (1,000,000 USDC) is only a sanity guard against absurd or overflowing input. Stored invoices are never rewritten.
 */
export const PRODUCT_MIN_ATOMIC = 10_000n;
export const PRODUCT_MAX_ATOMIC = 1_000_000_000_000n;
export const DEFAULT_EXPIRY_SECONDS = 600;
export const MIN_EXPIRY_SECONDS = 60;
export const MAX_EXPIRY_SECONDS = 86_400;

function expiryMs(v: unknown, d: Deps): number {
  if (v === undefined) return d.invoiceTtlMs ?? DEFAULT_EXPIRY_SECONDS * 1000;
  if (typeof v !== 'number' || !Number.isSafeInteger(v) || v < MIN_EXPIRY_SECONDS || v > MAX_EXPIRY_SECONDS) throw new ApiError(400, 'BAD_FIELD', 'expirySeconds');
  return v * 1000;
}
const TEXT_MAX = 64;
// eslint-disable-next-line no-control-regex
const CONTROL = /[\u0000-\u001f\u007f-\u009f\u200b-\u200f\u202a-\u202e\u2066-\u2069]/;

function text(v: unknown, field: string): string | null {
  if (v === undefined || v === null) return null;
  if (typeof v !== 'string' || v.length === 0 || v.length > TEXT_MAX || CONTROL.test(v)) throw new ApiError(400, 'BAD_FIELD', field);
  return v;
}

function pubkey(v: unknown, field: string): string {
  if (typeof v !== 'string' || !isPubkey(v)) throw new ApiError(400, 'BAD_FIELD', field);
  return v;
}

function network(v: unknown, d: Deps): Network {
  if (v !== 'devnet' && v !== 'mainnet') throw new ApiError(400, 'BAD_FIELD', 'network');
  if (!d.allowedNetworks.includes(v)) throw new ApiError(403, 'NETWORK_DISABLED', v);
  return v;
}

function hexId(d: Deps): string {
  return Array.from(d.randomBytes(16), (b) => b.toString(16).padStart(2, '0')).join('');
}

export function invoiceView(inv: Invoice, d: Deps) {
  const usdc = USDC_MINTS[inv.network];
  const status = inv.status === 'OPEN' && d.now() >= inv.expiresAt ? 'EXPIRED' : inv.status;
  return {
    id: inv.id, network: inv.network, reference: inv.reference, recipient: inv.recipient, mint: inv.mint,
    amountAtomic: inv.amountAtomic.toString(), amount: formatAmount(inv.amountAtomic, usdc.decimals),
    label: inv.label, memo: inv.memo, origin: inv.origin ?? 'native',
    createdAt: new Date(inv.createdAt).toISOString(), expiresAt: new Date(inv.expiresAt).toISOString(), status,
    payerDeclinedAt: status === 'OPEN' && inv.payerDeclinedAt ? new Date(inv.payerDeclinedAt).toISOString() : null,
    fiat: inv.fiat ? {
      kind: inv.fiat.kind ?? 'price',
      currency: inv.fiat.currency, decimals: FIAT_CURRENCIES[inv.fiat.currency] ?? 0,
      amountMinor: inv.fiat.amountMinor.toString(), amount: formatMinor(inv.fiat.amountMinor, FIAT_CURRENCIES[inv.fiat.currency] ?? 0),
      rate: inv.fiat.rate, observedAt: new Date(inv.fiat.observedAt).toISOString(), attribution: ATTRIBUTION,
    } : null,
    qr: encodeTransferRequest(
      { recipient: inv.recipient, mint: inv.mint, amountAtomic: inv.amountAtomic, reference: inv.reference, label: inv.label, message: null, memo: inv.memo },
      inv.network,
    ),
  };
}

/** Product range AND every configured deployment cap apply; the lowest maximum wins (a lower cap is never bypassed). */
function assertAmountInRange(net: Network, amountAtomic: bigint, d: Deps) {
  let max = PRODUCT_MAX_ATOMIC;
  if (d.maxAmountAtomic !== undefined && d.maxAmountAtomic < max) max = d.maxAmountAtomic;
  if (net === 'mainnet' && d.maxMainnetAmountAtomic !== undefined && d.maxMainnetAmountAtomic < max) max = d.maxMainnetAmountAtomic;
  if (amountAtomic < PRODUCT_MIN_ATOMIC || amountAtomic > max) {
    throw new ApiError(400, 'AMOUNT_LIMIT', { min: PRODUCT_MIN_ATOMIC.toString(), max: max.toString() });
  }
}

export async function createInvoice(body: any, d: Deps) {
  if (typeof body !== 'object' || body === null) throw new ApiError(400, 'BAD_JSON');
  const net = network(body.network, d);
  const recipient = pubkey(body.recipient, 'recipient');
  if (typeof body.amountAtomic !== 'string' || !/^[1-9][0-9]{0,19}$/.test(body.amountAtomic)) throw new ApiError(400, 'BAD_FIELD', 'amountAtomic');
  const amountAtomic = BigInt(body.amountAtomic);
  const hasRef = body.fiatReference !== undefined && body.fiatReference !== null;
  if (hasRef && body.fiat !== undefined && body.fiat !== null) throw new ApiError(400, 'BAD_FIELD', 'fiat');
  const fiat = hasRef ? await referenceFiat(body.fiatReference, amountAtomic, d) : await invoiceFiat(body.fiat, amountAtomic, d);
  assertAmountInRange(net, amountAtomic, d);
  const label = text(body.label, 'label');
  const memo = text(body.memo, 'memo');
  const ttlMs = expiryMs(body.expirySeconds, d);
  const now = d.now();
  for (let i = 0; i < 3; i++) {
    const inv: Invoice = {
      id: hexId(d), network: net, reference: getAddressDecoder().decode(d.randomBytes(32)),
      recipient, mint: USDC_MINTS[net].mint, amountAtomic, label, memo,
      createdAt: now, expiresAt: now + ttlMs, status: 'OPEN', fiat,
    };
    try {
      await d.store.insertInvoice(inv);
      return invoiceView(inv, d);
    } catch (e) {
      if (!(e instanceof DuplicateReference)) throw e;
    }
  }
  throw new ApiError(500, 'REFERENCE_COLLISION');
}

const URI_MAX = 1024;

/**
 * Feature 002: the Worker recomputes the USDC amount from its own fresh rate. The client's previewed amount must match
 * exactly; otherwise 409 FIAT_RATE_CHANGED with the new amount so the merchant confirms again (no silent repricing).
 */
async function invoiceFiat(v: unknown, amountAtomic: bigint, d: Deps) {
  if (v === undefined || v === null) return null;
  if (typeof v !== 'object') throw new ApiError(400, 'BAD_FIELD', 'fiat');
  const f = v as { currency?: unknown; amountMinor?: unknown };
  let currency: string;
  try { currency = currencyOf(f.currency); } catch { throw new ApiError(400, 'BAD_FIELD', 'fiat.currency'); }
  if (typeof f.amountMinor !== 'string' || !/^[1-9][0-9]{0,14}$/.test(f.amountMinor)) throw new ApiError(400, 'BAD_FIELD', 'fiat.amountMinor');
  if (!d.fiat) throw new ApiError(503, 'FIAT_RATE_UNAVAILABLE', { reason: 'NOT_CONFIGURED' });
  const q = await d.fiat.freshQuote(currency);
  const amountMinor = BigInt(f.amountMinor);
  const expected = fiatToAtomic(amountMinor, q.decimals, q.rate);
  if (expected !== amountAtomic) {
    throw new ApiError(409, 'FIAT_RATE_CHANGED', { amountAtomic: expected.toString(), rate: q.rate, observedAt: q.observedAt });
  }
  return { currency, amountMinor, rate: q.rate, observedAt: q.observedAtMs, kind: 'price' as const };
}

/**
 * Feature 002 (FR-015): USDC-typed invoice gets a reference fiat value in the merchant's currency so both parties show the
 * same figure. Best effort: no fresh rate (or zero after rounding) = no fiat record; the invoice is still created.
 */
async function referenceFiat(v: unknown, amountAtomic: bigint, d: Deps) {
  if (typeof v !== 'object' || v === null) throw new ApiError(400, 'BAD_FIELD', 'fiatReference');
  let currency: string;
  try { currency = currencyOf((v as { currency?: unknown }).currency); } catch { throw new ApiError(400, 'BAD_FIELD', 'fiatReference.currency'); }
  if (!d.fiat) return null;
  try {
    const q = await d.fiat.freshQuote(currency);
    const amountMinor = atomicToFiatMinor(amountAtomic, q.decimals, q.rate);
    if (amountMinor <= 0n) return null;
    return { currency, amountMinor, rate: q.rate, observedAt: q.observedAtMs, kind: 'reference' as const };
  } catch {
    return null;
  }
}

async function getFiatRate(url: URL, d: Deps) {
  if (!d.fiat) throw new ApiError(503, 'MARKET_NOT_CONFIGURED');
  return quoteView(await d.fiat.quote(currencyOf(url.searchParams.get('currency'))));
}

/** Imported terms must equal the stored invoice exactly (network, recipient, mint, amount, memo). Never substitute either side. */
function sameTerms(inv: Invoice, net: Network, r: { recipient: string; mint: string; amountAtomic: bigint; memo: string | null }): boolean {
  return inv.network === net && inv.recipient === r.recipient && inv.mint === r.mint && inv.amountAtomic === r.amountAtomic && inv.memo === r.memo;
}

/**
 * T013: camera, paste and external links converge here after local parsing. The Worker parses the URI on its own,
 * never fetches it, and never claims the external merchant is verified. Idempotent per reference; retries never extend expiry.
 */
export async function resolveInvoice(body: any, d: Deps): Promise<{ status: number; view: ReturnType<typeof invoiceView> }> {
  if (typeof body !== 'object' || body === null) throw new ApiError(400, 'BAD_JSON');
  const net = network(body.network, d);
  if (typeof body.uri !== 'string' || body.uri.length === 0 || body.uri.length > URI_MAX) throw new ApiError(400, 'BAD_FIELD', 'uri');
  let req;
  try {
    req = parseTransferRequest(body.uri, net);
  } catch (e) {
    if (e instanceof SolanaPayError) throw new ApiError(400, e.code);
    throw e;
  }
  const label = text(req.label, 'label');
  const memo = text(req.memo, 'memo');
  const terms = { recipient: req.recipient, mint: req.mint, amountAtomic: req.amountAtomic, memo };

  const existing = await d.store.getInvoiceByReference(req.reference);
  if (existing) {
    if (!sameTerms(existing, net, terms)) throw new ApiError(409, 'TERMS_MISMATCH');
    return { status: 200, view: invoiceView(existing, d) };
  }

  assertAmountInRange(net, req.amountAtomic, d);
  const now = d.now();
  const inv: Invoice = {
    id: hexId(d), network: net, reference: req.reference, recipient: req.recipient, mint: req.mint, amountAtomic: req.amountAtomic,
    label, memo, createdAt: now, expiresAt: now + expiryMs(undefined, d), status: 'OPEN', origin: 'external',
  };
  try {
    await d.store.insertInvoice(inv);
    return { status: 201, view: invoiceView(inv, d) };
  } catch (e) {
    if (!(e instanceof DuplicateReference)) throw e;
  }
  // Lost a concurrent insert: reread and compare, never overwrite.
  const winner = await d.store.getInvoiceByReference(req.reference);
  if (!winner) throw new ApiError(500, 'REFERENCE_COLLISION');
  if (!sameTerms(winner, net, terms)) throw new ApiError(409, 'TERMS_MISMATCH');
  return { status: 200, view: invoiceView(winner, d) };
}

export async function getInvoice(id: string, d: Deps) {
  if (!/^[0-9a-f]{32}$/.test(id)) throw new ApiError(404, 'NOT_FOUND');
  const inv = await d.store.getInvoice(id);
  if (!inv) throw new ApiError(404, 'NOT_FOUND');
  return invoiceView(inv, d);
}

export async function buildPayment(body: any, d: Deps) {
  if (typeof body !== 'object' || body === null) throw new ApiError(400, 'BAD_JSON');
  // A scanned Solana Pay QR carries only the reference, so accept either key.
  let inv: Invoice | null;
  if (typeof body.invoiceId === 'string') inv = await d.store.getInvoice(body.invoiceId);
  else if (typeof body.reference === 'string' && isPubkey(body.reference)) inv = await d.store.getInvoiceByReference(body.reference);
  else throw new ApiError(400, 'BAD_FIELD', 'invoiceId|reference');
  const payer = pubkey(body.payer, 'payer');
  const inputMint = pubkey(body.inputMint, 'inputMint');
  if (!inv) throw new ApiError(404, 'NOT_FOUND');
  if (!d.allowedNetworks.includes(inv.network)) throw new ApiError(403, 'NETWORK_DISABLED', inv.network);
  if (inv.status !== 'OPEN') throw new ApiError(409, 'INVOICE_NOT_OPEN', inv.status);
  if (d.now() >= inv.expiresAt) throw new ApiError(409, 'INVOICE_EXPIRED');
  if (payer === inv.reference) throw new ApiError(400, 'BAD_FIELD', 'payer');
  // T002: production clients never request test/diagnostic variants; the field is refused outright.
  if (body.diag !== undefined) throw new ApiError(400, 'BAD_FIELD', 'diag');
  // Payer is back: drop an earlier cancel hint so the merchant sees "waiting" again.
  if (inv.payerDeclinedAt) await d.store.setPayerDeclined(inv.id, null);
  if (inputMint !== inv.mint) return buildSwapPayment(inv, payer, inputMint, d, pinDexes(body.routeDexes));

  const usdc = USDC_MINTS[inv.network];
  const payerAta = await ata(address(payer), address(inv.mint));
  const merchantAta = await ata(address(inv.recipient), address(inv.mint));
  const [bh, merchantInfo] = await Promise.all([
    d.rpc.call(inv.network, 'getLatestBlockhash', [{ commitment: 'confirmed' }]),
    d.rpc.call(inv.network, 'getAccountInfo', [merchantAta, { encoding: 'base64', commitment: 'confirmed' }]),
  ]);
  const ataRentLamports = merchantInfo.value === null
    ? await d.rpc.call<number>(inv.network, 'getMinimumBalanceForRentExemption', [165])
    : 0;

  const base = {
    payer, recipient: inv.recipient, mint: inv.mint, decimals: usdc.decimals, amountAtomic: inv.amountAtomic,
    reference: inv.reference, memo: inv.memo, createMerchantAta: merchantInfo.value === null,
    blockhash: bh.value.blockhash, lastValidBlockHeight: BigInt(bh.value.lastValidBlockHeight),
  };
  const simulateDirect = async (b64: string) => simRetryingBlockhashLag(d, () => d.rpc.call(inv.network, 'simulateTransaction', [b64, {
    encoding: 'base64', sigVerify: false, replaceRecentBlockhash: false, commitment: 'confirmed',
  }]));
  const failSim = (s: any): never => { throw new ApiError(422, 'SIMULATION_FAILED', { err: s.err, logs: (s.logs ?? []).slice(-6) }); };

  // Own ComputeBudget so wallets keep our fee instead of adding theirs: size the limit from a simulation, price from recent network fees.
  // Fail closed: never hand out a tx that does not simulate cleanly.
  let sim = await simulateDirect((await buildDirectUsdcTx({ ...base, computeUnitLimit: DIRECT_SIM_CU_LIMIT, computeUnitPriceMicroLamports: 0n })).transactionBase64);
  if (sim.err !== null) failSim(sim);
  const computeUnitLimit = Math.ceil((sim.unitsConsumed ?? 200_000) * 1.15) + 5000 + WALLET_ASSERT_CU_HEADROOM;
  const price = await directUnitPrice(inv.network, [payerAta, merchantAta], computeUnitLimit, d);
  const built = await buildDirectUsdcTx({ ...base, computeUnitLimit, computeUnitPriceMicroLamports: price });
  sim = await simulateDirect(built.transactionBase64);
  if (sim.err !== null) failSim(sim);
  const priorityFeeLamports = (BigInt(computeUnitLimit) * price + 999_999n) / 1_000_000n;

  const attemptId = hexId(d);
  await d.store.insertAttempt({
    id: attemptId, invoiceId: inv.id, payer, inputMint, blockhash: bh.value.blockhash,
    lastValidBlockHeight: BigInt(bh.value.lastValidBlockHeight), status: 'BUILT', signature: null, createdAt: d.now(),
  });

  return {
    attemptId,
    transactionBase64: built.transactionBase64,
    version: 0,
    blockhash: bh.value.blockhash,
    lastValidBlockHeight: String(bh.value.lastValidBlockHeight),
    reviewSummary: {
      network: inv.network, recipient: inv.recipient, invoiceId: inv.id, merchantAta, payerAta, mint: inv.mint,
      merchantAtaExists: merchantInfo.value !== null,
      amountAtomic: inv.amountAtomic.toString(), amount: formatAmount(inv.amountAtomic, usdc.decimals),
      reference: inv.reference, memo: inv.memo, createMerchantAta: merchantInfo.value === null, ataRentLamports, baseFeeLamports: 5000,
      unitsConsumed: sim.unitsConsumed ?? null, sizeBytes: built.sizeBytes, instructionCount: built.instructionCount,
      computeUnitLimit, computeUnitPriceMicroLamports: price.toString(), priorityFeeLamports: priorityFeeLamports.toString(),
    },
    expiresAt: new Date(inv.expiresAt).toISOString(),
  };
}

// --- Direct path priority fee -------------------------------------------------------------------------------------
const DIRECT_SIM_CU_LIMIT = 400_000;
/**
 * Room for the wallet's trailing Lighthouse asserts (Constitution v1.0.1). Phantom (Mainnet, 2026-12-11) appended 2 asserts and,
 * because our tight limit had no room for them, raised the limit 5552 -> 11080: the signed fee no longer matched the review and
 * FR-013 forced a second review. Reserving the room up front lets the wallet keep our ComputeBudget, so the first review holds.
 */
export const WALLET_ASSERT_CU_HEADROOM = 20_000;
const DIRECT_PRICE_FLOOR_MICROLAMPORTS = 20_000n;      // same floor as the swap path
const DIRECT_FEE_CEILING_LAMPORTS = 5_000n;            // priority fee never exceeds the base fee; Android caps at 10_000

/** Median of recent per-CU prices for the accounts we write to, floored and clamped so the whole priority fee stays <= the ceiling. */
async function directUnitPrice(network: Network, accounts: string[], limit: number, d: Deps): Promise<bigint> {
  let observed = 0n;
  try {
    const rows = await d.rpc.call<Array<{ prioritizationFee: number }>>(network, 'getRecentPrioritizationFees', [accounts]);
    const fees = rows.map((r) => BigInt(Math.max(0, Math.floor(Number(r.prioritizationFee))))).sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
    if (fees.length > 0) observed = fees[Math.floor(fees.length / 2)];
  } catch {
    // Fee data is advisory: fall back to the floor, never block a payment on it.
  }
  const ceiling = (DIRECT_FEE_CEILING_LAMPORTS * 1_000_000n) / BigInt(limit);
  const wanted = observed > DIRECT_PRICE_FLOOR_MICROLAMPORTS ? observed : DIRECT_PRICE_FLOOR_MICROLAMPORTS;
  return wanted > ceiling ? ceiling : wanted;
}

// --- Stage C: pay with another token, merchant still receives exactly A USDC -----------
// Jupiter V1 ExactOut (ADR-009) -> compose -> simulate (wide CU) -> rebuild with tight CU -> simulate again.
// Every step fails closed; nothing is returned unless the final tx simulated with merchant delta == A.
/**
 * Optional `routeDexes` on a swap build: the DEX labels of the route the payer just reviewed. The fresh build right before
 * signing asks Jupiter for the same DEXes so the route (and its fee) does not flip between reviews. Labels only narrow the
 * search; the phone still verifies the route fingerprint, max input and fee, and re-reviews on any change.
 */
export function pinDexes(v: unknown): string[] | undefined {
  if (v === undefined || v === null) return undefined;
  if (!Array.isArray(v) || v.length === 0 || v.length > 5) throw new ApiError(400, 'BAD_FIELD', 'routeDexes');
  for (const s of v) if (typeof s !== 'string' || !/^[A-Za-z0-9 .+()_-]{1,40}$/.test(s)) throw new ApiError(400, 'BAD_FIELD', 'routeDexes');
  return [...new Set(v as string[])];
}

/** Swap CU limits are rounded up to this step so small route differences do not change the reviewed fee. */
/**
 * Simulation with the exact blockhash we hand out. A just-fetched blockhash may not have reached the simulating RPC node yet
 * (load-balanced RPC lag): `BlockhashNotFound` is retried a few times, never replaced, so what is simulated is what is signed.
 * Any other error, or lag that persists, is returned for the caller to fail closed.
 */
export const SIM_BLOCKHASH_LAG_RETRIES = 3;
async function simRetryingBlockhashLag(d: Deps, run: () => Promise<any>): Promise<any> {
  let sim = (await run()).value;
  for (let i = 0; i < SIM_BLOCKHASH_LAG_RETRIES && sim?.err === 'BlockhashNotFound'; i++) {
    console.log(`sim_retry BlockhashNotFound attempt=${i + 1}`);
    await (d.sleep ?? ((ms) => new Promise((r) => setTimeout(r, ms))))(400 * (i + 1));
    sim = (await run()).value;
  }
  return sim;
}

export const SWAP_CU_STEP = 100_000;
export function swapCuLimit(unitsConsumed: number): number {
  const need = Math.ceil(unitsConsumed * 1.15) + 5000 + WALLET_ASSERT_CU_HEADROOM;
  return Math.min(1_400_000, Math.ceil(need / SWAP_CU_STEP) * SWAP_CU_STEP);
}

async function buildSwapPayment(inv: Invoice, payer: string, inputMint: string, d: Deps, dexes?: string[]) {
  if (!d.jupiter) throw new ApiError(422, 'SWAP_DISABLED');
  if (inv.network !== 'mainnet') throw new ApiError(422, 'SWAP_MAINNET_ONLY', 'Jupiter routes exist on mainnet only');
  const input = SWAP_INPUTS[inputMint];
  if (!input) throw new ApiError(422, 'INPUT_NOT_ALLOWED', inputMint);
  const usdc = USDC_MINTS[inv.network];
  const slippageBps = 50;
  const cuPrice = d.computeUnitPriceMicroLamports ?? 20_000n;

  const quoteArgs = { inputMint, outputMint: inv.mint, amount: inv.amountAtomic.toString(), swapMode: 'ExactOut', slippageBps: String(slippageBps), maxAccounts: '40' };
  let quote;
  if (dexes) {
    try {
      quote = await d.jupiter.quote({ ...quoteArgs, dexes: dexes.join(',') });
      console.log(`swap_quote pinned dexes=${dexes.join('|')} ok`);
    } catch (e) {
      console.log(`swap_quote pinned dexes=${dexes.join('|')} failed (${(e as Error)?.message?.slice(0, 80)}); unpinned`);
      await (d.sleep ?? ((ms) => new Promise((r) => setTimeout(r, ms))))(2100);
    }
  }
  quote ??= await d.jupiter.quote(quoteArgs);
  console.log(`swap_quote in=${quote.inAmount} threshold=${quote.otherAmountThreshold} route=${(quote.routePlan ?? []).map((r: any) => r.swapInfo?.label).join('>')} hops=${(quote.routePlan ?? []).length}`);
  await (d.sleep ?? ((ms) => new Promise((r) => setTimeout(r, ms))))(2100); // keyless Jupiter: 0.5 RPS
  const jup = await d.jupiter.swapInstructions({ quoteResponse: quote, userPublicKey: payer, wrapAndUnwrapSol: true, dynamicComputeUnitLimit: false, useSharedAccounts: true });

  const alts: string[] = jup.addressLookupTableAddresses ?? [];
  const payerUsdcAta = await ata(address(payer), address(inv.mint));
  const merchantAta = await ata(address(inv.recipient), address(inv.mint));
  const [altInfos, merchantInfo, payerUsdcInfo, bh, bal, rent165] = await Promise.all([
    alts.length ? d.rpc.call(inv.network, 'getMultipleAccounts', [alts, { encoding: 'base64', commitment: 'confirmed' }]) : { value: [] },
    d.rpc.call(inv.network, 'getAccountInfo', [merchantAta, { encoding: 'base64', commitment: 'confirmed' }]),
    d.rpc.call(inv.network, 'getAccountInfo', [payerUsdcAta, { encoding: 'base64', commitment: 'confirmed' }]),
    d.rpc.call(inv.network, 'getLatestBlockhash', [{ commitment: 'confirmed' }]),
    d.rpc.call(inv.network, 'getBalance', [payer, { commitment: 'confirmed' }]),
    d.rpc.call<number>(inv.network, 'getMinimumBalanceForRentExemption', [165]),
  ]);
  const b58 = (b: Uint8Array) => getAddressDecoder().decode(b);
  const lookupTables: Record<string, string[]> = {};
  alts.forEach((a, i) => {
    const v = altInfos.value[i];
    if (!v) throw new ApiError(502, 'ALT_NOT_FOUND', a);
    lookupTables[a] = decodeLookupTable(v.data[0], b58);
  });
  let payerInputAtomic: bigint | null = null;
  if (inputMint !== NATIVE_MINT) {
    const accts = await d.rpc.call(inv.network, 'getTokenAccountsByOwner', [payer, { mint: inputMint }, { encoding: 'jsonParsed', commitment: 'confirmed' }]);
    payerInputAtomic = accts.value.reduce((s: bigint, a: any) => s + BigInt(a.account.data.parsed.info.tokenAmount.amount), 0n);
  }
  const createMerchantAta = merchantInfo.value === null;
  const ataRentLamports = createMerchantAta ? rent165 : 0;
  const payerUsdcAtaRent = payerUsdcInfo.value === null ? rent165 : 0;

  const base = {
    payer, recipient: inv.recipient, mint: inv.mint, decimals: usdc.decimals, amountAtomic: inv.amountAtomic, reference: inv.reference,
    memo: inv.memo, createMerchantAta, blockhash: bh.value.blockhash, lastValidBlockHeight: BigInt(bh.value.lastValidBlockHeight),
    quote, jup, lookupTables, computeUnitPriceMicroLamports: cuPrice,
  };
  const simulate = async (b64: string) => simRetryingBlockhashLag(d, () => d.rpc.call(inv.network, 'simulateTransaction', [b64, {
    encoding: 'base64', sigVerify: false, replaceRecentBlockhash: false, commitment: 'confirmed',
    accounts: { encoding: 'jsonParsed', addresses: [merchantAta] },
  }]));
  const preMerchant = createMerchantAta ? 0n : BigInt((await d.rpc.call(inv.network, 'getTokenAccountBalance', [merchantAta, { commitment: 'confirmed' }])).value.amount);

  let built;
  let sim;
  try {
    built = await buildSwapUsdcTx({ ...base, computeUnitLimit: 1_400_000 });
    sim = await simulate(built.transactionBase64);
    if (sim.err !== null || !sim.unitsConsumed) throw new ApiError(422, 'SIMULATION_FAILED', { err: sim.err, logs: (sim.logs ?? []).slice(-6) });
    const limit = swapCuLimit(sim.unitsConsumed);
    console.log(`swap_cu units=${sim.unitsConsumed} limit=${limit} alts=${alts.length}`);
    built = await buildSwapUsdcTx({ ...base, computeUnitLimit: limit });
    sim = await simulate(built.transactionBase64);
    if (sim.err !== null) throw new ApiError(422, 'SIMULATION_FAILED', { err: sim.err, logs: (sim.logs ?? []).slice(-6) });
    const post = BigInt(sim.accounts?.[0]?.data?.parsed?.info?.tokenAmount?.amount ?? 0);
    if (post - preMerchant !== inv.amountAtomic) throw new ApiError(422, 'SIMULATED_DELTA_MISMATCH', `${post - preMerchant}`);
    const route = decodeJupiterExactOut(jup.swapInstruction);
    const pf = preflightBalances({
      inputMint, maxInAtomic: route.maxIn, payerLamports: BigInt(bal.value), payerInputTokenAtomic: payerInputAtomic,
      computeUnitLimit: limit, computeUnitPriceMicroLamports: cuPrice, signatures: 1,
      permanentRentLamports: BigInt(ataRentLamports + payerUsdcAtaRent), temporaryRentLamports: inputMint === NATIVE_MINT ? BigInt(rent165) : 0n,
    });
    if (!pf.ok) throw new ApiError(422, pf.code, pf.detail);

    const attemptId = hexId(d);
    await d.store.insertAttempt({
      id: attemptId, invoiceId: inv.id, payer, inputMint, blockhash: bh.value.blockhash,
      lastValidBlockHeight: BigInt(bh.value.lastValidBlockHeight), status: 'BUILT', signature: null, createdAt: d.now(),
    });
    return {
      attemptId, transactionBase64: built.transactionBase64, version: 0, blockhash: bh.value.blockhash,
      lastValidBlockHeight: String(bh.value.lastValidBlockHeight),
      reviewSummary: {
        network: inv.network, recipient: inv.recipient, invoiceId: inv.id, merchantAta, payerAta: payerUsdcAta, mint: inv.mint,
        merchantAtaExists: !createMerchantAta, path: 'swap',
        amountAtomic: inv.amountAtomic.toString(), amount: formatAmount(inv.amountAtomic, usdc.decimals),
        reference: inv.reference, memo: inv.memo, createMerchantAta, ataRentLamports, payerUsdcAtaRentLamports: payerUsdcAtaRent, baseFeeLamports: 5000,
        input: { mint: inputMint, symbol: input.symbol, decimals: input.decimals, quotedInAtomic: route.quotedIn.toString(), maxInAtomic: route.maxIn.toString(), slippageBps: route.slippageBps },
        route: (quote.routePlan ?? []).map((r: any) => r.swapInfo?.label).filter(Boolean), priceImpactPct: quote.priceImpactPct ?? null,
        computeUnitLimit: limit, computeUnitPriceMicroLamports: cuPrice.toString(), priorityFeeLamports: ((BigInt(limit) * cuPrice + 999_999n) / 1_000_000n).toString(),
        requiredLamports: pf.requiredLamports.toString(), lookupTables: built.lookupTablesUsed,
        unitsConsumed: sim.unitsConsumed ?? null, sizeBytes: built.sizeBytes, instructionCount: built.instructionCount,
      },
      expiresAt: new Date(inv.expiresAt).toISOString(),
    };
  } catch (e) {
    if (e instanceof SwapPolicyError) throw new ApiError(422, e.code, e.message);
    throw e;
  }
}

export async function route(req: Request, d: Deps): Promise<Response> {
  const url = new URL(req.url);
  const p = url.pathname;
  try {
    const isRpc = p.startsWith('/v1/rpc/');
    const limiter = isRpc ? d.rpcRateLimiter : d.rateLimiter;
    if (limiter && p !== '/health') {
      const key = (req.headers.get('cf-connecting-ip') ?? '').slice(0, 64) || 'unknown';
      const rl = limiter.hit(key, d.now());
      if (!rl.ok) return Response.json({ code: 'RATE_LIMITED', detail: null }, { status: 429, headers: { 'retry-after': String(rl.retryAfterSec) } });
    }
    if (req.method === 'GET' && p === '/health') return Response.json({ status: 'ok' });
    if (req.method === 'POST' && p === '/v1/invoices') return Response.json(await createInvoice(await json(req, d), d), { status: 201 });
    if (req.method === 'POST' && p === '/v1/invoices/resolve') {
      const r = await resolveInvoice(await json(req, d), d);
      return Response.json(r.view, { status: r.status });
    }
    if (req.method === 'GET' && p.startsWith('/v1/invoices/')) return Response.json(await getInvoice(p.slice('/v1/invoices/'.length), d));
    if (req.method === 'POST' && p === '/v1/payments/build') return Response.json(await buildPayment(await json(req, d), d));
    if (req.method === 'POST' && p === '/v1/payments/verify') return Response.json(await verifyPayment(await json(req, d), d));
    if (req.method === 'POST' && p === '/v1/payments/decline') return Response.json(await declinePayment(await json(req, d), d));
    if (req.method === 'GET' && p === '/v1/market') return Response.json(await getMarket(url, d));
    if (req.method === 'GET' && p === '/v1/fiat/rate') return Response.json(await getFiatRate(url, d));
    if (req.method === 'POST' && p === '/v1/options') return Response.json(await getOptions(await json(req, d), d));
    if (req.method === 'POST' && isRpc) return await proxyRpc(p.slice('/v1/rpc/'.length), await json(req, d), d);
    return Response.json({ code: 'NOT_FOUND' }, { status: 404 });
  } catch (e) {
    if (e instanceof ApiError) return Response.json({ code: e.code, detail: e.detail ?? null }, { status: e.status });
    const errName = e instanceof Error ? e.name : 'unknown';
    const errCode = typeof (e as { code?: unknown })?.code === 'string' ? (e as { code: string }).code : '';
    const errFrame = e instanceof Error ? (e.stack?.split('\n')[1]?.trim().replace(/https?:\/\/\S+/g, '<url>') ?? '') : '';
    console.error('internal', errName, errCode, errFrame); // message can embed URLs/keys/addresses: never log it
    return Response.json({ code: 'INTERNAL' }, { status: 500 });
  }
}

// --- Stage D: market data + payment options -------------------------------------------
async function getMarket(url: URL, d: Deps) {
  if (!d.market) throw new ApiError(503, 'MARKET_NOT_CONFIGURED');
  const raw = url.searchParams.get('mints');
  if (!raw) throw new ApiError(400, 'BAD_FIELD', 'mints');
  const mints = raw.split(',');
  if (mints.some((m) => !isPubkey(m))) throw new ApiError(400, 'BAD_FIELD', 'mints');
  return d.market.snapshot(mints);
}

async function getOptions(body: any, d: Deps) {
  if (typeof body !== 'object' || body === null) throw new ApiError(400, 'BAD_JSON');
  if (!d.market) throw new ApiError(503, 'MARKET_NOT_CONFIGURED');
  // Quote fan-out bound: optional `mints` narrows the swap inputs priced/balance-checked; USDC is always included.
  let mints: string[] | undefined;
  if (body.mints !== undefined) {
    if (!Array.isArray(body.mints)) throw new ApiError(400, 'BAD_FIELD', 'mints');
    if (body.mints.length > limitsOf(d).maxOptionMints) throw new ApiError(400, 'TOO_MANY_MINTS', limitsOf(d).maxOptionMints);
    if (body.mints.some((m: unknown) => typeof m !== 'string' || !(m in SWAP_INPUTS))) throw new ApiError(400, 'BAD_FIELD', 'mints');
    mints = [...new Set<string>(body.mints)];
  }
  let inv: Invoice | null;
  if (typeof body.invoiceId === 'string') inv = await d.store.getInvoice(body.invoiceId);
  else if (typeof body.reference === 'string' && isPubkey(body.reference)) inv = await d.store.getInvoiceByReference(body.reference);
  else throw new ApiError(400, 'BAD_FIELD', 'invoiceId|reference');
  if (!inv) throw new ApiError(404, 'NOT_FOUND');
  const payer = body.payer === undefined || body.payer === null ? null : pubkey(body.payer, 'payer');
  return paymentOptions(inv, payer, d.market, d, mints);
}

/** Read at most maxBodyBytes (bytes, not chars); refuse early on Content-Length and abort the stream when exceeded. */
async function json(req: Request, d: Deps): Promise<unknown> {
  const max = limitsOf(d).maxBodyBytes;
  const declared = Number(req.headers.get('content-length'));
  if (Number.isFinite(declared) && declared > max) throw new ApiError(413, 'BODY_TOO_LARGE');
  const chunks: Uint8Array[] = [];
  let total = 0;
  if (req.body) {
    const reader = req.body.getReader();
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > max) { await reader.cancel().catch(() => {}); throw new ApiError(413, 'BODY_TOO_LARGE'); }
      chunks.push(value);
    }
  }
  const buf = new Uint8Array(total);
  let off = 0;
  for (const c of chunks) { buf.set(c, off); off += c.byteLength; }
  try { return JSON.parse(new TextDecoder().decode(buf)); } catch { throw new ApiError(400, 'BAD_JSON'); }
}

/** POST /v1/rpc/:network with a plain JSON-RPC body. Logs network + method + outcome only (never params, URL or body). */
async function proxyRpc(net: string, body: any, d: Deps): Promise<Response> {
  if (net !== 'devnet' && net !== 'mainnet') throw new ApiError(404, 'NOT_FOUND');
  if (!d.allowedNetworks.includes(net)) throw new ApiError(403, 'NETWORK_NOT_ALLOWED', net);
  if (typeof body !== 'object' || body === null || Array.isArray(body)) throw new ApiError(400, 'BAD_JSON');
  if (typeof body.method !== 'string' || !PROXY_RPC_METHODS.has(body.method)) throw new ApiError(400, 'RPC_METHOD_NOT_ALLOWED', typeof body.method === 'string' ? body.method.slice(0, 40) : null);
  if (!Array.isArray(body.params)) throw new ApiError(400, 'BAD_FIELD', 'params');
  if (!d.rpc.raw) throw new ApiError(503, 'RPC_NOT_CONFIGURED', net);
  const started = d.now();
  const text = await d.rpc.raw(net, JSON.stringify({ jsonrpc: '2.0', id: 1, method: body.method, params: body.params }));
  let rpcError: unknown = null;
  try { rpcError = JSON.parse(text)?.error?.code ?? null; } catch { throw new ApiError(502, 'RPC_BAD_RESPONSE', { method: body.method }); }
  console.log('rpc_proxy', net, body.method, rpcError === null ? 'ok' : 'rpc_error ' + String(rpcError), (d.now() - started) + 'ms');
  return new Response(text, { status: 200, headers: { 'content-type': 'application/json' } });
}

/**
 * POST /v1/payments/decline {invoiceId}: the payer stopped before sending. UI hint for the merchant only: status stays OPEN,
 * the reference keeps being verified and a payment that still lands is credited. Unauthenticated like verify (anyone holding
 * the invoice id can set it); worst case the merchant sees "payer cancelled" and taps "Show QR again".
 */
async function declinePayment(body: any, d: Deps) {
  if (typeof body !== 'object' || body === null || typeof body.invoiceId !== 'string' || !/^[0-9a-f]{32}$/.test(body.invoiceId)) throw new ApiError(400, 'BAD_FIELD', 'invoiceId');
  const inv = await d.store.getInvoice(body.invoiceId);
  if (!inv) throw new ApiError(404, 'NOT_FOUND');
  const recorded = inv.status === 'OPEN' && d.now() < inv.expiresAt && await d.store.setPayerDeclined(inv.id, d.now());
  console.log('payer_declined', inv.network, recorded ? 'recorded' : 'ignored ' + inv.status);
  return { invoiceId: inv.id, recorded };
}

export function httpRpc(urls: Record<Network, string>, o: UpstreamOpts = {}): Rpc {
  const f = o.fetchImpl ?? fetch;
  return {
    async raw(network, body) {
      if (!urls[network]) throw new ApiError(503, 'RPC_NOT_CONFIGURED', network);
      const method = (() => { try { return String(JSON.parse(body).method); } catch { return '?'; } })();
      return withRetry({
        timeoutMs: o.timeoutMs ?? LIMITS.rpcTimeoutMs, retryDelaysMs: o.retryDelaysMs ?? LIMITS.rpcRetryDelaysMs, sleep: o.sleep ?? defaultSleep,
        timeoutErr: () => new ApiError(504, 'RPC_TIMEOUT', { method }), unreachableErr: () => new ApiError(502, 'RPC_UNREACHABLE', { method }),
        log: (ev) => console.error('rpc_proxy_' + ev, network, method),
      }, async (signal) => {
        const r = await f(urls[network], { method: 'POST', headers: { 'content-type': 'application/json' }, signal, body });
        if (!r.ok) {
          console.error('rpc_proxy_http', network, method, r.status);
          const err = new ApiError(502, 'RPC_HTTP', { method, status: r.status });
          throw r.status === 429 || r.status >= 500 ? new Transient(err) : err;
        }
        return await r.text();
      });
    },
    async call(network, method, params) {
      if (!urls[network]) throw new ApiError(503, 'RPC_NOT_CONFIGURED', network);
      // Logs carry only network + method name + status: never the URL (embeds API keys), params (addresses) or upstream body.
      return withRetry({
        timeoutMs: o.timeoutMs ?? LIMITS.rpcTimeoutMs, retryDelaysMs: o.retryDelaysMs ?? LIMITS.rpcRetryDelaysMs, sleep: o.sleep ?? defaultSleep,
        timeoutErr: () => new ApiError(504, 'RPC_TIMEOUT', { method }), unreachableErr: () => new ApiError(502, 'RPC_UNREACHABLE', { method }),
        log: (ev) => console.error('rpc_' + ev, network, method),
      }, async (signal) => {
        const r = await f(urls[network], {
          method: 'POST', headers: { 'content-type': 'application/json' }, signal,
          body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }),
        });
        if (!r.ok) {
          console.error('rpc_http', network, method, r.status);
          const err = new ApiError(502, 'RPC_HTTP', { method, status: r.status });
          throw r.status === 429 || r.status >= 500 ? new Transient(err) : err;
        }
        let j: any;
        try { j = await r.json(); } catch (e) {
          if (e instanceof Error && (e.name === 'TimeoutError' || e.name === 'AbortError')) throw e;
          throw new ApiError(502, 'RPC_BAD_RESPONSE', { method });
        }
        if (j.error) throw new ApiError(502, 'RPC_ERROR', { method, code: j.error.code });
        return j.result;
      });
    },
  };
}

// --- B5: reconcile an invoice against the chain ---------------------------------------
// Source of truth = chain via trusted RPC, discovered by the invoice reference (plus an
// optional client-supplied signature that may not be indexed yet). A signature alone never
// marks anything paid: every candidate goes through verifyPaymentTx.

const MAX_CANDIDATES = 20;
const SIG_RE = /^[1-9A-HJ-NP-Za-km-z]{64,88}$/;

function receiptView(r: Receipt) {
  return {
    signature: r.signature, slot: r.slot, amountAtomic: r.amountAtomic.toString(), commitment: r.commitment,
    duplicate: r.duplicate, late: r.late, timingUnknown: r.timingUnknown, verifiedAt: new Date(r.verifiedAt).toISOString(),
    payer: r.payer ?? null,
    debitAtomic: r.debitAtomic != null ? r.debitAtomic.toString() : null,
    debitMint: r.debitMint ?? null,
    chainFeeLamports: r.chainFeeLamports ?? null,
  };
}

export async function verifyPayment(body: any, d: Deps) {
  if (typeof body !== 'object' || body === null || typeof body.invoiceId !== 'string') throw new ApiError(400, 'BAD_FIELD', 'invoiceId');
  if (body.signature !== undefined && (typeof body.signature !== 'string' || !SIG_RE.test(body.signature))) throw new ApiError(400, 'BAD_FIELD', 'signature');
  const inv = await d.store.getInvoice(body.invoiceId);
  if (!inv) throw new ApiError(404, 'NOT_FOUND');
  if (!d.allowedNetworks.includes(inv.network)) throw new ApiError(403, 'NETWORK_DISABLED', inv.network);

  const usdc = USDC_MINTS[inv.network];
  const merchantAta = await ata(address(inv.recipient), address(inv.mint));
  const terms = { mint: inv.mint, decimals: usdc.decimals, amountAtomic: inv.amountAtomic, merchantAta, reference: inv.reference };

  const listed: any[] = await d.rpc.call(inv.network, 'getSignaturesForAddress', [inv.reference, { commitment: 'confirmed', limit: MAX_CANDIDATES }]);
  const candidates = new Map<string, string | null>(); // signature -> confirmationStatus
  for (const s of listed ?? []) candidates.set(s.signature, s.confirmationStatus ?? null);
  if (body.signature && !candidates.has(body.signature)) {
    const st = (await d.rpc.call(inv.network, 'getSignatureStatuses', [[body.signature], { searchTransactionHistory: true }])).value?.[0];
    candidates.set(body.signature, st?.confirmationStatus ?? null);
  }

  const rejected: { signature: string; code: VerifyCode | 'SIGNATURE_USED_BY_OTHER_INVOICE' }[] = [];
  const pending: string[] = [];
  for (const [sig, conf] of candidates) {
    if (conf !== 'confirmed' && conf !== 'finalized') { pending.push(sig); continue; }
    const tx = await d.rpc.call(inv.network, 'getTransaction', [sig, { encoding: 'json', maxSupportedTransactionVersion: 0, commitment: 'confirmed' }]);
    const v = verifyPaymentTx(tx, terms);
    if (!v.ok) {
      if (v.code === 'TX_NOT_FOUND') pending.push(sig); // unknown is not failure
      else rejected.push({ signature: sig, code: v.code });
      continue;
    }
    // Missing block time is not proof of timeliness: keep the receipt, flag it, never invent a timestamp.
    const timingUnknown = v.blockTime === null || v.blockTime === undefined;
    const late = !timingUnknown && v.blockTime! * 1000 > inv.expiresAt;
    const commitment = conf === 'finalized' ? 'finalized' : 'confirmed';
    const out = await d.store.recordReceipt({
      network: inv.network, signature: sig, invoiceId: inv.id, slot: v.slot, amountAtomic: v.amountAtomic,
      recipient: inv.recipient, commitment, late, timingUnknown, verifiedAt: d.now(),
      payer: v.payer, debitAtomic: v.debitAtomic, debitMint: v.debitMint, chainFeeLamports: v.feeLamports,
    });
    if (out.kind === 'signature_used_elsewhere') rejected.push({ signature: sig, code: 'SIGNATURE_USED_BY_OTHER_INVOICE' });
    else if (out.kind === 'existing' && commitment === 'finalized' && out.receipt.commitment !== 'finalized') {
      await d.store.upgradeReceiptCommitment(inv.network, sig);
    }
  }

  // Credit = first non-duplicate receipt with proven on-time landing. Late and unknown-timing receipts are recorded but need manual reconciliation.
  const receipts = await d.store.listReceipts(inv.id);
  const credit = receipts.find((r) => !r.duplicate && !r.late && !r.timingUnknown);
  if (credit) {
    const to = credit.commitment === 'finalized' ? 'FINALIZED' : 'CONFIRMED';
    await d.store.setInvoiceStatus(inv.id, to === 'FINALIZED' ? ['OPEN', 'PENDING', 'CONFIRMED'] : ['OPEN', 'PENDING'], to);
  }
  const fresh = (await d.store.getInvoice(inv.id))!;
  const view = invoiceView(fresh, d);
  return {
    invoiceId: inv.id,
    status: view.status,
    payerDeclinedAt: view.payerDeclinedAt,
    paid: credit !== undefined,
    receipts: receipts.map(receiptView),
    duplicates: receipts.filter((r) => r.duplicate).length,
    requiresReconciliation: receipts.some((r) => r.late || r.duplicate || r.timingUnknown),
    rejected,
    pending,
  };
}
