// Stage D (T21–T23): CoinGecko onchain market data via the Worker. The API key never leaves the Worker.
// Rules: raw values are passed through as decimal strings (no rounding), missing fields are null and listed,
// every response carries observedAt + attribution, upstream failures are bounded and never replaced by made-up data.
// A cached value may be served after an upstream failure only with stale=true and its real observedAt.
import { ApiError, LIMITS } from './api.ts';

export const ATTRIBUTION = { text: 'Price data by CoinGecko', url: 'https://www.coingecko.com/' } as const;
export const MAX_MARKET_ADDRESSES = 10;
export const CACHE_TTL_MS = 30_000;
export const STALE_MAX_MS = 5 * 60_000;

export interface CoinGecko {
  /** Raw `/onchain/simple/networks/solana/token_price/{addresses}` JSON. Throws MarketUpstreamError. */
  tokenPrices(addresses: string[]): Promise<any>;
  /** Feature 002: raw `/simple/price?ids=usd-coin&vs_currencies=...` JSON. Throws MarketUpstreamError. */
  fiatPrices?(vsCurrencies: string[]): Promise<any>;
  plan: string;
}

export class MarketUpstreamError extends Error {
  reason: 'TIMEOUT' | 'RATE_LIMITED' | 'HTTP' | 'BAD_RESPONSE' | 'NOT_CONFIGURED';
  status: number | null;
  constructor(reason: MarketUpstreamError['reason'], status: number | null = null) { super(reason); this.reason = reason; this.status = status; }
}

export interface HttpCoinGeckoOpts {
  key: string | undefined;
  plan?: 'pro' | 'demo';
  timeoutMs?: number;
  attempts?: number;
  fetchImpl?: typeof fetch;
  sleep?: (ms: number) => Promise<void>;
}

const QUERY = 'include_market_cap=true&include_24hr_vol=true&include_24hr_price_change=true&include_total_reserve_in_usd=true&include_inactive_source=true';

export function httpCoinGecko(o: HttpCoinGeckoOpts): CoinGecko {
  const plan = o.plan ?? 'pro';
  const base = plan === 'pro' ? 'https://pro-api.coingecko.com/api/v3' : 'https://api.coingecko.com/api/v3';
  const header = plan === 'pro' ? 'x-cg-pro-api-key' : 'x-cg-demo-api-key';
  const f = o.fetchImpl ?? fetch;
  const sleep = o.sleep ?? ((ms: number) => new Promise((r) => setTimeout(r, ms)));
  const attempts = Math.min(Math.max(o.attempts ?? 2, 1), 1 + LIMITS.maxRetries);
  const timeoutMs = o.timeoutMs ?? LIMITS.coingeckoTimeoutMs;
  async function getJson(path: string): Promise<any> {
      if (!o.key) throw new MarketUpstreamError('NOT_CONFIGURED');
      let last: MarketUpstreamError = new MarketUpstreamError('HTTP');
      for (let i = 0; i < attempts; i++) {
        const ctl = new AbortController();
        const timer = setTimeout(() => ctl.abort(), timeoutMs);
        try {
          const r = await f(`${base}${path}`, {
            headers: { [header]: o.key, accept: 'application/json' }, signal: ctl.signal,
          });
          if (r.ok) {
            try { return await r.json(); } catch { throw new MarketUpstreamError('BAD_RESPONSE', r.status); }
          }
          console.error('coingecko_http', r.status);
          last = new MarketUpstreamError(r.status === 429 ? 'RATE_LIMITED' : 'HTTP', r.status);
          // 4xx other than 429 will not get better on retry.
          if (r.status !== 429 && r.status < 500) throw last;
          const ra = Number(r.headers.get('retry-after'));
          if (i + 1 < attempts) await sleep(Number.isFinite(ra) && ra > 0 ? Math.min(ra * 1000, 2000) : 500 * (i + 1));
        } catch (e) {
          if (e instanceof MarketUpstreamError) { if (e.reason === 'BAD_RESPONSE' || (e.status !== null && e.status !== 429 && e.status < 500)) throw e; last = e; }
          else { last = new MarketUpstreamError('TIMEOUT'); if (i + 1 < attempts) await sleep(500 * (i + 1)); }
        } finally {
          clearTimeout(timer);
        }
      }
      throw last;
  }
  return {
    plan,
    tokenPrices: (addresses) => getJson(`/onchain/simple/networks/solana/token_price/${addresses.join(',')}?${QUERY}`),
    fiatPrices: (vs) => getJson(`/simple/price?ids=usd-coin&vs_currencies=${vs.map(encodeURIComponent).join(',')}&include_last_updated_at=true&precision=full`),
  };
}

export interface TokenMetrics {
  address: string;
  priceUsd: string | null;
  marketCapUsd: string | null;
  volume24hUsd: string | null;
  priceChange24hPct: string | null;
  reserveUsd: string | null;
  lastTradeAt: string | null;   // ISO
  lastTradeAgeSec: number | null;
  missing: string[];
}

export interface MarketSnapshot {
  source: 'coingecko-onchain-simple-token-price';
  network: 'solana';
  plan: string;
  observedAt: string;  // when the Worker received the upstream response
  stale: boolean;
  ageSec: number;
  tokens: TokenMetrics[];
  attribution: typeof ATTRIBUTION;
}

const DECIMAL = /^-?[0-9]+(\.[0-9]+)?([eE][-+]?[0-9]+)?$/;
const FIELDS: Array<[keyof TokenMetrics, string]> = [
  ['priceUsd', 'token_prices'], ['marketCapUsd', 'market_cap_usd'], ['volume24hUsd', 'h24_volume_usd'],
  ['priceChange24hPct', 'h24_price_change_percentage'], ['reserveUsd', 'total_reserve_in_usd'],
];

/** Pure parse of the upstream JSON. Unknown/invalid values become null and are listed in `missing`. */
export function parseTokenPrices(raw: any, addresses: string[], nowMs: number): TokenMetrics[] {
  const attrs = raw?.data?.attributes;
  if (!attrs || typeof attrs !== 'object') throw new MarketUpstreamError('BAD_RESPONSE');
  return addresses.map((address) => {
    const m: TokenMetrics = {
      address, priceUsd: null, marketCapUsd: null, volume24hUsd: null, priceChange24hPct: null, reserveUsd: null,
      lastTradeAt: null, lastTradeAgeSec: null, missing: [],
    };
    for (const [k, src] of FIELDS) {
      const v = attrs[src]?.[address];
      if (typeof v === 'string' && DECIMAL.test(v)) (m as any)[k] = v;
      else if (typeof v === 'number' && Number.isFinite(v)) (m as any)[k] = String(v);
      else m.missing.push(k);
    }
    const ts = Number(attrs.last_trade_timestamp?.[address]);
    if (Number.isFinite(ts) && ts > 0) {
      m.lastTradeAt = new Date(ts * 1000).toISOString();
      m.lastTradeAgeSec = Math.max(0, Math.floor(nowMs / 1000 - ts));
    } else m.missing.push('lastTradeAt');
    return m;
  });
}

interface CacheEntry { at: number; raw: any; }

/** Per-isolate cache keyed by the sorted address list. */
export class MarketService {
  private cache = new Map<string, CacheEntry>();
  private cg: CoinGecko | undefined;
  private now: () => number;
  constructor(cg: CoinGecko | undefined, now: () => number) { this.cg = cg; this.now = now; }

  async snapshot(addresses: string[]): Promise<MarketSnapshot> {
    if (!this.cg) throw new ApiError(503, 'MARKET_NOT_CONFIGURED');
    const uniq = [...new Set(addresses)].sort();
    if (uniq.length === 0 || uniq.length > MAX_MARKET_ADDRESSES) throw new ApiError(400, 'BAD_FIELD', 'mints');
    const key = uniq.join(',');
    const now = this.now();
    let hit = this.cache.get(key);
    let stale = false;
    if (!hit || now - hit.at > CACHE_TTL_MS) {
      try {
        hit = { at: now, raw: await this.cg.tokenPrices(uniq) };
        parseTokenPrices(hit.raw, uniq, now); // validate shape before caching
        this.cache.set(key, hit);
      } catch (e) {
        const reason = e instanceof MarketUpstreamError ? e.reason : 'HTTP';
        const old = this.cache.get(key);
        if (old && now - old.at <= STALE_MAX_MS && reason !== 'NOT_CONFIGURED') { hit = old; stale = true; }
        else throw new ApiError(reason === 'RATE_LIMITED' ? 429 : 503, 'MARKET_UNAVAILABLE', { reason, status: e instanceof MarketUpstreamError ? e.status : null });
      }
    }
    return {
      source: 'coingecko-onchain-simple-token-price', network: 'solana', plan: this.cg.plan,
      observedAt: new Date(hit.at).toISOString(), stale, ageSec: Math.floor((now - hit.at) / 1000),
      tokens: parseTokenPrices(hit.raw, uniq, now), attribution: ATTRIBUTION,
    };
  }
}
