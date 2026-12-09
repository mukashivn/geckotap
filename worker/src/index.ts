import { route, httpRpc, httpJupiter } from './api.ts';
import { D1Store, MemoryStore, type D1Like } from './store.ts';
import { MarketService, httpCoinGecko } from './market.ts';
import type { Network } from './solanaPay.ts';

interface Env {
  COINGECKO_API_KEY?: string;
  COINGECKO_PLAN?: string;     // "pro" (default) or "demo"
  SOLANA_MAINNET_RPC_URL: string;
  SOLANA_DEVNET_RPC_URL: string;
  ALLOWED_NETWORKS?: string;   // comma list; default "devnet"
  MAX_AMOUNT_ATOMIC?: string;  // default 100 USDC
  POC_DEVNET_DUPLICATE_TEST?: string; // "1" = allow T19 duplicate rebuild on devnet (local .dev.vars only)
  WALLET_DIAG?: string; // "1" = TEMPORARY cancel-only wallet-scanner diagnostic builds (local .dev.vars only)
  MAX_MAINNET_AMOUNT_ATOMIC?: string; // default 1 USDC (Phase 0 cap)
  SWAP_ENABLED?: string;             // "1" = Jupiter swap branch on
  CU_PRICE_MICROLAMPORTS?: string;   // default 20000
  DB?: D1Like;
}

// Only used when no D1 binding exists (unit tests of /health etc.).
const fallbackStore = new MemoryStore();
// Per-isolate market cache (30 s TTL). Built lazily so env is available.
let market: MarketService | undefined;

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const allowed = (env.ALLOWED_NETWORKS ?? 'devnet').split(',').map((s) => s.trim()).filter((s): s is Network => s === 'devnet' || s === 'mainnet');
    if (!market && env.COINGECKO_API_KEY) {
      market = new MarketService(httpCoinGecko({ key: env.COINGECKO_API_KEY, plan: env.COINGECKO_PLAN === 'demo' ? 'demo' : 'pro' }), () => Date.now());
    }
    return route(request, {
      market,
      store: env.DB ? new D1Store(env.DB) : fallbackStore,
      rpc: httpRpc({ devnet: env.SOLANA_DEVNET_RPC_URL, mainnet: env.SOLANA_MAINNET_RPC_URL }),
      now: () => Date.now(),
      randomBytes: (n) => crypto.getRandomValues(new Uint8Array(n)),
      allowedNetworks: allowed,
      maxAmountAtomic: BigInt(env.MAX_AMOUNT_ATOMIC ?? '100000000'),
      invoiceTtlMs: 15 * 60 * 1000,
      devnetDuplicateTest: env.POC_DEVNET_DUPLICATE_TEST === '1',
      walletDiag: env.WALLET_DIAG === '1',
      jupiter: env.SWAP_ENABLED === '1' ? httpJupiter() : undefined,
      maxMainnetAmountAtomic: BigInt(env.MAX_MAINNET_AMOUNT_ATOMIC ?? '1000000'),
      computeUnitPriceMicroLamports: BigInt(env.CU_PRICE_MICROLAMPORTS ?? '20000'),
    });
  },
};
