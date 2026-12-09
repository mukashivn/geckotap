// Stage D (T22): payment options for one invoice. Deterministic, rule-based, no calibrated score.
// Input estimates are informational (CoinGecko price ratio); the binding number is the Jupiter
// ExactOut max input shown at build/review time.
import { ApiError, SWAP_INPUTS, type Deps } from './api.ts';
import { NATIVE_MINT } from './swapUsdc.ts';
import { USDC_MINTS } from './solanaPay.ts';
import type { Invoice } from './store.ts';
import type { MarketService, TokenMetrics } from './market.ts';

export const RULES = {
  staleTradeSec: 3600,          // last on-chain trade older than 1 h
  lowReserveUsd: 100_000,       // pool reserve below this = thin liquidity
  volatile24hPct: 10,           // |24h change| above this
  stableDepegPct: 1,            // stablecoin more than 1% off $1
} as const;

const STABLES = new Set([USDC_MINTS.mainnet.mint, 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB']);

export interface OptionRow {
  mint: string; symbol: string; decimals: number;
  path: 'direct' | 'swap';
  eligible: boolean;
  reasons: string[];       // why not eligible (empty when eligible)
  flags: string[];         // warnings from market data (do not block)
  estimatedInput: string | null;   // human units, informational
  payerBalanceAtomic: string | null;
  market: TokenMetrics;
}

function num(s: string | null): number | null { return s === null ? null : Number(s); }

export async function paymentOptions(inv: Invoice, payer: string | null, market: MarketService, d: Deps, swapMints?: string[]) {
  const usdc = USDC_MINTS.mainnet;
  const candidates = [{ mint: usdc.mint, symbol: 'USDC', decimals: usdc.decimals, path: 'direct' as const },
    ...Object.entries(SWAP_INPUTS).filter(([mint]) => !swapMints || swapMints.includes(mint)).map(([mint, v]) => ({ mint, ...v, path: 'swap' as const }))];
  const snap = await market.snapshot(candidates.map((c) => c.mint));
  const byMint = new Map(snap.tokens.map((t) => [t.address, t]));
  const balances = payer ? await payerBalances(inv, payer, candidates.map((c) => c.mint), d) : null;
  const invUsdc = Number(inv.amountAtomic) / 10 ** usdc.decimals;
  const usdcPrice = num(byMint.get(usdc.mint)!.priceUsd);

  const rows: OptionRow[] = candidates.map((c) => {
    const m = byMint.get(c.mint)!;
    const reasons: string[] = [];
    const flags: string[] = [];
    if (c.path === 'swap') {
      if (inv.network !== 'mainnet') reasons.push('SWAP_MAINNET_ONLY');
      if (!d.jupiter) reasons.push('SWAP_DISABLED');
    } else if (inv.network !== 'mainnet') {
      // Direct pay on devnet uses devnet USDC; market data is mainnet USDC (informational only).
      flags.push('MARKET_DATA_MAINNET_ONLY');
    }
    const price = num(m.priceUsd);
    if (price === null || !(price > 0)) reasons.push('NO_PRICE');
    if (m.lastTradeAgeSec !== null && m.lastTradeAgeSec > RULES.staleTradeSec) flags.push('STALE_LAST_TRADE');
    if (m.lastTradeAgeSec === null) flags.push('LAST_TRADE_UNKNOWN');
    const reserve = num(m.reserveUsd);
    if (reserve === null) flags.push('RESERVE_UNKNOWN'); else if (reserve < RULES.lowReserveUsd) flags.push('LOW_RESERVE');
    const ch = num(m.priceChange24hPct);
    if (ch !== null && Math.abs(ch) > RULES.volatile24hPct) flags.push('VOLATILE_24H');
    if (STABLES.has(c.mint) && price !== null && Math.abs(price - 1) * 100 > RULES.stableDepegPct) flags.push('STABLE_DEPEG');
    if (snap.stale) flags.push('MARKET_STALE');

    let estimatedInput: string | null = null;
    if (price !== null && price > 0 && usdcPrice !== null && usdcPrice > 0) {
      estimatedInput = c.path === 'direct' ? (invUsdc).toFixed(c.decimals) : ((invUsdc * usdcPrice) / price).toFixed(c.decimals);
    }
    let payerBalanceAtomic: string | null = null;
    if (balances && !(inv.network !== 'mainnet' && c.path === 'swap')) {
      const b = balances.get(c.mint) ?? 0n;
      payerBalanceAtomic = b.toString();
      if (estimatedInput !== null) {
        const need = BigInt(Math.ceil(Number(estimatedInput) * 10 ** c.decimals));
        if (b < need) reasons.push('INSUFFICIENT_BALANCE_ESTIMATE');
      }
    }
    return { mint: c.mint, symbol: c.symbol, decimals: c.decimals, path: c.path, eligible: reasons.length === 0, reasons, flags, estimatedInput, payerBalanceAtomic, market: m };
  });

  // Deterministic order: eligible first; direct USDC first; fewer flags; higher reserve; symbol.
  rows.sort((a, b) =>
    Number(b.eligible) - Number(a.eligible)
    || Number(b.path === 'direct') - Number(a.path === 'direct')
    || a.flags.length - b.flags.length
    || (num(b.market.reserveUsd) ?? -1) - (num(a.market.reserveUsd) ?? -1)
    || a.symbol.localeCompare(b.symbol));

  return {
    invoiceId: inv.id, network: inv.network, amountAtomic: inv.amountAtomic.toString(), payer,
    rules: RULES, ordering: ['eligible', 'directFirst', 'fewerFlags', 'reserveUsdDesc', 'symbol'],
    note: 'estimatedInput is a CoinGecko price ratio (informational). The binding maximum input comes from the Jupiter quote at build time.',
    market: { source: snap.source, plan: snap.plan, observedAt: snap.observedAt, stale: snap.stale, ageSec: snap.ageSec },
    options: rows, attribution: snap.attribution,
  };
}

async function payerBalances(inv: Invoice, payer: string, mints: string[], d: Deps): Promise<Map<string, bigint>> {
  const out = new Map<string, bigint>();
  if (inv.network !== 'mainnet') {
    // Devnet: only the direct path is payable. Read the invoice's own (devnet) USDC balance and report it
    // under the candidate key (market data uses the mainnet USDC mint). Swap candidates are mainnet-only.
    try {
      const r = await d.rpc.call(inv.network, 'getTokenAccountsByOwner', [payer, { mint: inv.mint }, { encoding: 'jsonParsed', commitment: 'confirmed' }]);
      out.set(USDC_MINTS.mainnet.mint, r.value.reduce((s: bigint, a: any) => s + BigInt(a.account.data.parsed.info.tokenAmount.amount), 0n));
    } catch (e) {
      if (e instanceof ApiError) throw new ApiError(502, 'BALANCE_UNAVAILABLE', e.code);
      throw e;
    }
    return out;
  }
  try {
    const bal = await d.rpc.call('mainnet', 'getBalance', [payer, { commitment: 'confirmed' }]);
    out.set(NATIVE_MINT, BigInt(bal.value));
    for (const mint of mints) {
      if (mint === NATIVE_MINT) continue;
      const r = await d.rpc.call('mainnet', 'getTokenAccountsByOwner', [payer, { mint }, { encoding: 'jsonParsed', commitment: 'confirmed' }]);
      out.set(mint, r.value.reduce((s: bigint, a: any) => s + BigInt(a.account.data.parsed.info.tokenAmount.amount), 0n));
    }
  } catch (e) {
    if (e instanceof ApiError) throw new ApiError(502, 'BALANCE_UNAVAILABLE', e.code);
    throw e;
  }
  return out;
}
