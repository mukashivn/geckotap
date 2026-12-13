// Feature 002: merchant prices in local fiat; the invoice is fixed in USDC at creation.
// Rate = CoinGecko price of 1 USDC (`usd-coin`) in the fiat currency, via the Worker (key stays server-side).
// Money math is integer only (BigInt). One rounding rule: half-up to 1 USDC atomic unit.
import { ApiError } from './api.ts';
import { ATTRIBUTION, MarketUpstreamError, type CoinGecko } from './market.ts';

/** Supported pricing currencies and their minor-unit decimals. */
export const FIAT_CURRENCIES: Record<string, number> = {
  VND: 0, USD: 2, EUR: 2, SGD: 2, THB: 2, IDR: 0, PHP: 2, JPY: 0, KRW: 0, INR: 2,
};
export const FIAT_CACHE_TTL_MS = 60_000;
/** A fiat-priced invoice needs a rate the Worker received at most this long ago (FR-005). */
export const FIAT_MAX_AGE_MS = 5 * 60_000;
/** CoinGecko's own `last_updated_at` must not be older than this (frozen upstream guard). */
export const FIAT_SOURCE_MAX_AGE_MS = 15 * 60_000;
const USDC_DECIMALS = 6;

const RATE_RE = /^([0-9]+)(?:\.([0-9]+))?(?:[eE]([-+]?[0-9]+))?$/;

/** Decimal string to exact rational `num / 10^scale`. Null when not a positive finite decimal. */
export function parseDecimal(s: string): { num: bigint; scale: number } | null {
  const m = RATE_RE.exec(s.trim());
  if (!m) return null;
  const frac = m[2] ?? '';
  let scale = frac.length - Number(m[3] ?? '0');
  let num = BigInt(m[1] + frac);
  if (scale < 0) { num *= 10n ** BigInt(-scale); scale = 0; }
  if (num <= 0n || scale > 40) return null;
  return { num, scale };
}

/** fiat minor units -> USDC atomic: round_half_up(minor * 10^6 * 10^scale / (10^decimals * num)). */
export function fiatToAtomic(amountMinor: bigint, decimals: number, rate: string): bigint {
  const r = parseDecimal(rate);
  if (!r) throw new Error('bad rate');
  const num = amountMinor * 10n ** BigInt(USDC_DECIMALS + r.scale);
  const den = 10n ** BigInt(decimals) * r.num;
  return (2n * num + den) / (2n * den);
}

/** USDC atomic -> fiat minor units: round_half_up(atomic * 10^decimals * num / (10^6 * 10^scale)). */
export function atomicToFiatMinor(amountAtomic: bigint, decimals: number, rate: string): bigint {
  const r = parseDecimal(rate);
  if (!r) throw new Error('bad rate');
  const num = amountAtomic * 10n ** BigInt(decimals) * r.num;
  const den = 10n ** BigInt(USDC_DECIMALS + r.scale);
  return (2n * num + den) / (2n * den);
}

export function formatMinor(amountMinor: bigint, decimals: number): string {
  if (decimals === 0) return amountMinor.toString();
  const s = amountMinor.toString().padStart(decimals + 1, '0');
  return `${s.slice(0, -decimals)}.${s.slice(-decimals)}`;
}

export interface FiatQuote {
  currency: string;
  decimals: number;
  rate: string;
  observedAt: string;
  observedAtMs: number;
  sourceUpdatedAt: string | null;
  stale: boolean;
  ageSec: number;
  source: 'coingecko-simple-price';
  attribution: typeof ATTRIBUTION;
}

export function currencyOf(v: unknown): string {
  if (typeof v !== 'string' || !(v.toUpperCase() in FIAT_CURRENCIES) || v !== v.toUpperCase()) throw new ApiError(400, 'BAD_FIELD', 'currency');
  return v;
}

interface Entry { at: number; raw: any; }

/** Per-isolate cache of one `/simple/price` response covering every supported currency. */
export class FiatService {
  private cache: Entry | null = null;
  private cg: CoinGecko;
  private now: () => number;
  constructor(cg: CoinGecko, now: () => number) { this.cg = cg; this.now = now; }

  async quote(currency: string): Promise<FiatQuote> {
    const now = this.now();
    let hit = this.cache;
    let stale = false;
    if (!hit || now - hit.at > FIAT_CACHE_TTL_MS) {
      try {
        if (!this.cg.fiatPrices) throw new MarketUpstreamError('NOT_CONFIGURED');
        const raw = await this.cg.fiatPrices(Object.keys(FIAT_CURRENCIES).map((c) => c.toLowerCase()));
        if (typeof raw?.['usd-coin'] !== 'object' || raw['usd-coin'] === null) throw new MarketUpstreamError('BAD_RESPONSE');
        hit = { at: now, raw };
        this.cache = hit;
      } catch (e) {
        const reason = e instanceof MarketUpstreamError ? e.reason : 'HTTP';
        if (hit && now - hit.at <= FIAT_MAX_AGE_MS && reason !== 'NOT_CONFIGURED') stale = true;
        else throw new ApiError(reason === 'RATE_LIMITED' ? 429 : 503, 'FIAT_RATE_UNAVAILABLE', { reason });
      }
    }
    const row = hit.raw['usd-coin'];
    const v = row[currency.toLowerCase()];
    const rate = typeof v === 'number' && Number.isFinite(v) && v > 0 ? String(v) : typeof v === 'string' ? v : null;
    if (rate === null || !parseDecimal(rate)) throw new ApiError(503, 'FIAT_RATE_UNAVAILABLE', { reason: 'MISSING' });
    const ts = Number(row.last_updated_at);
    return {
      currency, decimals: FIAT_CURRENCIES[currency], rate,
      observedAt: new Date(hit.at).toISOString(), observedAtMs: hit.at,
      sourceUpdatedAt: Number.isFinite(ts) && ts > 0 ? new Date(ts * 1000).toISOString() : null,
      stale, ageSec: Math.floor((now - hit.at) / 1000), source: 'coingecko-simple-price', attribution: ATTRIBUTION,
    };
  }

  /** Rate usable for a new invoice: received <= 5 min ago and upstream not frozen. */
  async freshQuote(currency: string): Promise<FiatQuote> {
    const q = await this.quote(currency);
    const now = this.now();
    const srcOk = q.sourceUpdatedAt === null || now - Date.parse(q.sourceUpdatedAt) <= FIAT_SOURCE_MAX_AGE_MS;
    if (now - q.observedAtMs > FIAT_MAX_AGE_MS || !srcOk) throw new ApiError(503, 'FIAT_RATE_UNAVAILABLE', { reason: 'STALE' });
    return q;
  }
}

/** Public JSON for a quote (drops the internal ms field). */
export function quoteView(q: FiatQuote) {
  const { observedAtMs: _, ...rest } = q;
  return rest;
}
