import { route, httpRpc, httpJupiter, RateLimiter } from './api.ts';
import { D1Store, MemoryStore, type D1Like } from './store.ts';
import { MarketService, httpCoinGecko } from './market.ts';
import { FiatService } from './fiat.ts';
import type { Network } from './solanaPay.ts';

interface Env {
  COINGECKO_API_KEY?: string;
  COINGECKO_PLAN?: string;     // "pro" (default) or "demo"
  SOLANA_MAINNET_RPC_URL: string;
  SOLANA_DEVNET_RPC_URL: string;
  ALLOWED_NETWORKS?: string;   // comma list; default "devnet"
  MAX_AMOUNT_ATOMIC?: string;  // optional cap; unset = none
  MAX_MAINNET_AMOUNT_ATOMIC?: string; // optional mainnet cap; unset = none
  SWAP_ENABLED?: string;             // "1" = Jupiter swap branch on
  CU_PRICE_MICROLAMPORTS?: string;   // default 20000
  DB?: D1Like;
}

// Only used when no D1 binding exists (unit tests of /health etc.).
const fallbackStore = new MemoryStore();
// Per-isolate market cache (30 s TTL). Built lazily so env is available.
let market: MarketService | undefined;
// Feature 002: per-isolate fiat rate cache (60 s TTL), same CoinGecko client.
let fiat: FiatService | undefined;
// Per-isolate request throttle keyed by CF-Connecting-IP (T005). Soft limit: isolates do not share state.
const rateLimiter = new RateLimiter();
// Phone RPC proxy has its own bucket: confirmation polling is chatty (T005 soft brake, per isolate).
const rpcRateLimiter = new RateLimiter({ max: 300 });

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const allowed = (env.ALLOWED_NETWORKS ?? 'devnet').split(',').map((s) => s.trim()).filter((s): s is Network => s === 'devnet' || s === 'mainnet');
    if (!market && env.COINGECKO_API_KEY) {
      const cg = httpCoinGecko({ key: env.COINGECKO_API_KEY, plan: env.COINGECKO_PLAN === 'demo' ? 'demo' : 'pro' });
      market = new MarketService(cg, () => Date.now());
      fiat = new FiatService(cg, () => Date.now());
    }
    return route(request, {
      market,
      fiat,
      rateLimiter,
      rpcRateLimiter,
      store: env.DB ? new D1Store(env.DB) : fallbackStore,
      rpc: httpRpc({ devnet: env.SOLANA_DEVNET_RPC_URL, mainnet: env.SOLANA_MAINNET_RPC_URL }),
      now: () => Date.now(),
      randomBytes: (n) => crypto.getRandomValues(new Uint8Array(n)),
      allowedNetworks: allowed,
      maxAmountAtomic: env.MAX_AMOUNT_ATOMIC ? BigInt(env.MAX_AMOUNT_ATOMIC) : undefined,
      // invoiceTtlMs omitted: default 600 s unless the request sends a bounded expirySeconds.
      jupiter: env.SWAP_ENABLED === '1' ? httpJupiter() : undefined,
      maxMainnetAmountAtomic: env.MAX_MAINNET_AMOUNT_ATOMIC ? BigInt(env.MAX_MAINNET_AMOUNT_ATOMIC) : undefined,
      computeUnitPriceMicroLamports: BigInt(env.CU_PRICE_MICROLAMPORTS ?? '20000'),
    });
  },
};
