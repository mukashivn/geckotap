// Stage D (T017): payment options for one invoice. Deterministic, rule-based, fixed-point cost ranking.
// On Mainnet with Jupiter configured, ranks options using bounded ExactOut quotes + SOL fees/rent;
// when a quote or price is missing, cost is explicitly null and never labeled cheapest.
import { address } from '@solana/kit';
import { ApiError, SWAP_INPUTS, type Deps } from './api.ts';
import { ata } from './directUsdc.ts';
import { NATIVE_MINT } from './swapUsdc.ts';
import { USDC_MINTS } from './solanaPay.ts';
import type { Invoice } from './store.ts';
import type { MarketService, TokenMetrics } from './market.ts';

export const RULES = {
  staleTradeSec: 3600,          // last on-chain trade older than 1 h
  lowReserveUsd: 100_000,       // pool reserve below this = thin liquidity
  volatile24hPct: 10,           // |24h change| above this
  stableDepegPct: 1,            // stablecoin more than 1% off $1
  slippageBps: 50,
} as const;

const STABLES = new Set([USDC_MINTS.mainnet.mint, 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB']);
const PRICE_SCALE_DIGITS = 12; // 10^-12 USD (pico-USD) precision per whole token
const SOL_LAMPORTS_PER_SOL = 1_000_000_000n;
const DIRECT_EST_CU = 50_000n;
const SWAP_EST_CU = 250_000n;

export interface OptionRow {
  mint: string;
  symbol: string;
  decimals: number;
  path: 'direct' | 'swap';
  eligible: boolean;
  reasons: string[];       // why not eligible (empty when eligible)
  flags: string[];         // warnings from market data (do not block)
  estimatedInput: string | null;
  quotedInAtomic: string | null;
  maxInAtomic: string | null;
  effectiveCostUsd: string | null;
  cheapest: boolean;
  payerBalanceAtomic: string | null;
  market: TokenMetrics;
}

interface ExactOutQuote {
  quotedInAtomic: bigint;
  maxInAtomic: bigint;
}

interface PayerChainState {
  balances: Map<string, bigint>;
  merchantAtaMissing: boolean;
  payerUsdcAtaMissing: boolean;
  rent165Lamports: bigint;
}

function num(s: string | null): number | null { return s === null ? null : Number(s); }

/** Parse a decimal or scientific-notation string into unsigned scaled integer * 10^scaleDigits. */
function parseDecimalScaled(s: string | null, scaleDigits: number): bigint | null {
  if (s === null) return null;
  const trimmed = s.trim();
  const m = /^([0-9]+)(?:\.([0-9]+))?(?:[eE]([+-]?[0-9]+))?$/.exec(trimmed);
  if (!m) return null;
  const whole = m[1];
  const frac = m[2] ?? '';
  const exp = m[3] ? Number(m[3]) : 0;
  if (!Number.isSafeInteger(exp)) return null;
  const digits = (whole + frac).replace(/^0+/, '') || '0';
  if (digits === '0') return 0n;
  const shift = scaleDigits + exp - frac.length;
  if (shift >= 0) return BigInt(digits) * 10n ** BigInt(shift);
  const cut = digits.length + shift;
  if (cut <= 0) return 0n;
  return BigInt(digits.slice(0, cut));
}

function formatFixed(atomic: bigint, decimals: number): string {
  const neg = atomic < 0n ? '-' : '';
  const abs = atomic < 0n ? -atomic : atomic;
  const s = abs.toString().padStart(decimals + 1, '0');
  if (decimals === 0) return neg + s;
  const cut = s.length - decimals;
  return `${neg}${s.slice(0, cut)}.${s.slice(cut)}`;
}

async function fetchExactOutQuote(inv: Invoice, inputMint: string, d: Deps): Promise<ExactOutQuote | null> {
  if (inv.network !== 'mainnet' || !d.jupiter) return null;
  try {
    const q = await d.jupiter.quote({
      inputMint,
      outputMint: inv.mint,
      amount: inv.amountAtomic.toString(),
      swapMode: 'ExactOut',
      slippageBps: String(RULES.slippageBps),
      maxAccounts: '40',
    });
    if (!q || q.swapMode !== 'ExactOut' || q.inputMint !== inputMint || q.outputMint !== inv.mint) return null;
    if (!/^[1-9][0-9]*$/.test(String(q.inAmount ?? '')) || !/^[1-9][0-9]*$/.test(String(q.otherAmountThreshold ?? ''))) return null;
    if (!/^[0-9]+$/.test(String(q.outAmount ?? ''))) return null;
    const quotedInAtomic = BigInt(q.inAmount);
    const maxInAtomic = BigInt(q.otherAmountThreshold);
    const outAmount = BigInt(q.outAmount);
    if (outAmount < inv.amountAtomic || maxInAtomic < quotedInAtomic) return null;
    return { quotedInAtomic, maxInAtomic };
  } catch {
    return null;
  }
}

export async function paymentOptions(inv: Invoice, payer: string | null, market: MarketService, d: Deps, swapMints?: string[]) {
  const usdc = USDC_MINTS.mainnet;
  const candidates = [
    { mint: usdc.mint, symbol: 'USDC', decimals: usdc.decimals, path: 'direct' as const },
    ...Object.entries(SWAP_INPUTS)
      .filter(([mint]) => !swapMints || swapMints.includes(mint))
      .map(([mint, v]) => ({ mint, ...v, path: 'swap' as const })),
  ];
  const allMints = candidates.map((c) => c.mint);
  const marketMints = allMints.includes(NATIVE_MINT) ? allMints : [...allMints, NATIVE_MINT];
  const [snap, chainState, quoteEntries] = await Promise.all([
    market.snapshot(marketMints),
    payer ? payerChainState(inv, payer, allMints, d) : Promise.resolve(null),
    Promise.all(candidates.map(async (c) => [c.mint, c.path === 'swap' ? await fetchExactOutQuote(inv, c.mint, d) : null] as const)),
  ]);
  const byMint = new Map(snap.tokens.map((t) => [t.address, t]));
  const quoteByMint = new Map(quoteEntries);
  const invUsdc = Number(inv.amountAtomic) / 10 ** usdc.decimals;
  const usdcPrice = num(byMint.get(usdc.mint)!.priceUsd);
  const usdcPriceScaled = parseDecimalScaled(byMint.get(usdc.mint)!.priceUsd, PRICE_SCALE_DIGITS);
  const solPriceScaled = parseDecimalScaled(byMint.get(NATIVE_MINT)?.priceUsd ?? null, PRICE_SCALE_DIGITS);
  const cuPrice = d.computeUnitPriceMicroLamports ?? 20_000n;

  type InternalRow = OptionRow & { _costPico: bigint | null };
  const rows: InternalRow[] = candidates.map((c) => {
    const m = byMint.get(c.mint)!;
    const reasons: string[] = [];
    const flags: string[] = [];
    if (c.path === 'swap') {
      if (inv.network !== 'mainnet') reasons.push('SWAP_MAINNET_ONLY');
      if (!d.jupiter) reasons.push('SWAP_DISABLED');
    } else if (inv.network !== 'mainnet') {
      flags.push('MARKET_DATA_MAINNET_ONLY');
    }

    const price = num(m.priceUsd);
    const priceScaled = parseDecimalScaled(m.priceUsd, PRICE_SCALE_DIGITS);
    if (price === null || !(price > 0) || priceScaled === null || priceScaled <= 0n) {
      if (c.path === 'swap') reasons.push('NO_PRICE');
      else flags.push('PRICE_UNKNOWN');
    }
    if (m.lastTradeAgeSec !== null && m.lastTradeAgeSec > RULES.staleTradeSec) flags.push('STALE_LAST_TRADE');
    if (m.lastTradeAgeSec === null) flags.push('LAST_TRADE_UNKNOWN');
    const reserve = num(m.reserveUsd);
    if (reserve === null) flags.push('RESERVE_UNKNOWN');
    else if (reserve < RULES.lowReserveUsd) flags.push('LOW_RESERVE');
    const ch = num(m.priceChange24hPct);
    if (ch !== null && Math.abs(ch) > RULES.volatile24hPct) flags.push('VOLATILE_24H');
    if (STABLES.has(c.mint) && price !== null && Math.abs(price - 1) * 100 > RULES.stableDepegPct) flags.push('STABLE_DEPEG');
    if (snap.stale) flags.push('MARKET_STALE');
    if (solPriceScaled === null || solPriceScaled <= 0n) flags.push('FEE_ESTIMATE_UNAVAILABLE');

    const quote = quoteByMint.get(c.mint) ?? null;
    let estimatedInput: string | null = null;
    let quotedInAtomic: string | null = null;
    let maxInAtomic: string | null = null;
    let effectiveCostPico: bigint | null = null;

    const estCu = c.path === 'direct' ? DIRECT_EST_CU : SWAP_EST_CU;
    const feeLamports = 5_000n + (estCu * cuPrice + 999_999n) / 1_000_000n;
    const permRentLamports = chainState
      ? (chainState.merchantAtaMissing ? chainState.rent165Lamports : 0n)
        + (c.path === 'swap' && chainState.payerUsdcAtaMissing ? chainState.rent165Lamports : 0n)
      : 0n;
    const tempRentLamports = chainState && c.path === 'swap' && c.mint === NATIVE_MINT
      ? chainState.rent165Lamports
      : 0n;

    if (c.path === 'direct') {
      quotedInAtomic = inv.amountAtomic.toString();
      maxInAtomic = inv.amountAtomic.toString();
      estimatedInput = formatFixed(inv.amountAtomic, c.decimals);
      if (priceScaled !== null && priceScaled > 0n && solPriceScaled !== null && solPriceScaled > 0n) {
        const tokenCostPico = (inv.amountAtomic * priceScaled) / (10n ** BigInt(c.decimals));
        const feeCostPico = ((feeLamports + permRentLamports) * solPriceScaled) / SOL_LAMPORTS_PER_SOL;
        effectiveCostPico = tokenCostPico + feeCostPico;
      }
    } else if (quote !== null) {
      quotedInAtomic = quote.quotedInAtomic.toString();
      maxInAtomic = quote.maxInAtomic.toString();
      estimatedInput = formatFixed(quote.quotedInAtomic, c.decimals);
      if (priceScaled !== null && priceScaled > 0n && solPriceScaled !== null && solPriceScaled > 0n) {
        const tokenCostPico = (quote.maxInAtomic * priceScaled) / (10n ** BigInt(c.decimals));
        const feeCostPico = ((feeLamports + permRentLamports) * solPriceScaled) / SOL_LAMPORTS_PER_SOL;
        effectiveCostPico = tokenCostPico + feeCostPico;
      }
    } else if (price !== null && price > 0 && usdcPrice !== null && usdcPrice > 0) {
      estimatedInput = ((invUsdc * usdcPrice) / price).toFixed(c.decimals);
    }

    let payerBalanceAtomic: string | null = null;
    if (chainState && !(inv.network !== 'mainnet' && c.path === 'swap')) {
      const b = chainState.balances.get(c.mint) ?? 0n;
      payerBalanceAtomic = b.toString();

      let needInput: bigint | null = null;
      if (c.path === 'direct') needInput = inv.amountAtomic;
      else if (quote !== null) needInput = quote.maxInAtomic;
      else if (estimatedInput !== null) needInput = parseDecimalScaled(estimatedInput, c.decimals);

      if (needInput !== null && b < needInput) {
        reasons.push('INSUFFICIENT_BALANCE_ESTIMATE');
      }

      if (inv.network === 'mainnet') {
        const solBal = chainState.balances.get(NATIVE_MINT) ?? 0n;
        const solReserve = feeLamports + permRentLamports + tempRentLamports;
        if (c.mint === NATIVE_MINT) {
          if (needInput !== null && solBal >= needInput && solBal < needInput + solReserve) {
            reasons.push('INSUFFICIENT_SOL_FOR_FEES');
          }
        } else if (solBal < solReserve) {
          reasons.push('INSUFFICIENT_SOL_FOR_FEES');
        }
      }
    }

    const effectiveCostUsd = effectiveCostPico === null
      ? null
      : formatFixed((effectiveCostPico + 500_000n) / 1_000_000n, 6);

    return {
      mint: c.mint,
      symbol: c.symbol,
      decimals: c.decimals,
      path: c.path,
      eligible: reasons.length === 0,
      reasons,
      flags,
      estimatedInput,
      quotedInAtomic,
      maxInAtomic,
      effectiveCostUsd,
      cheapest: false,
      payerBalanceAtomic,
      market: m,
      _costPico: effectiveCostPico,
    };
  });

  rows.sort((a, b) =>
    Number(b.eligible) - Number(a.eligible)
    || Number(b._costPico !== null) - Number(a._costPico !== null)
    || cmpBigIntNullLast(a._costPico, b._costPico)
    || a.flags.length - b.flags.length
    || Number(b.path === 'direct') - Number(a.path === 'direct')
    || ((num(b.market.reserveUsd) ?? -1) - (num(a.market.reserveUsd) ?? -1))
    || a.symbol.localeCompare(b.symbol)
  );

  const cheapestRow = rows.find((r) => r.eligible && r._costPico !== null);
  if (cheapestRow) cheapestRow.cheapest = true;

  const publicRows: OptionRow[] = rows.map(({ _costPico: _omit, ...rest }) => rest);

  return {
    invoiceId: inv.id,
    network: inv.network,
    amountAtomic: inv.amountAtomic.toString(),
    payer,
    rules: RULES,
    ordering: ['eligible', 'hasEffectiveCost', 'effectiveCostAsc', 'fewerFlags', 'directTieBreak', 'reserveUsdDesc', 'symbol'],
    note: 'Effective cost combines bounded ExactOut max input (when quoted) with estimated transaction fee and account rent; CoinGecko price ratios are informational fallback estimates only.',
    market: { source: snap.source, plan: snap.plan, observedAt: snap.observedAt, stale: snap.stale, ageSec: snap.ageSec },
    options: publicRows,
    attribution: snap.attribution,
  };
}

function cmpBigIntNullLast(a: bigint | null, b: bigint | null): number {
  if (a === null && b === null) return 0;
  if (a === null) return 1;
  if (b === null) return -1;
  return a < b ? -1 : a > b ? 1 : 0;
}

async function payerChainState(inv: Invoice, payer: string, mints: string[], d: Deps): Promise<PayerChainState> {
  const balances = new Map<string, bigint>();
  if (inv.network !== 'mainnet') {
    try {
      const r = await d.rpc.call(inv.network, 'getTokenAccountsByOwner', [payer, { mint: inv.mint }, { encoding: 'jsonParsed', commitment: 'confirmed' }]);
      balances.set(USDC_MINTS.mainnet.mint, r.value.reduce((s: bigint, a: any) => s + BigInt(a.account.data.parsed.info.tokenAmount.amount), 0n));
    } catch (e) {
      if (e instanceof ApiError) throw new ApiError(502, 'BALANCE_UNAVAILABLE', e.code);
      throw e;
    }
    return { balances, merchantAtaMissing: false, payerUsdcAtaMissing: false, rent165Lamports: 0n };
  }
  try {
    const merchantAta = await ata(address(inv.recipient), address(inv.mint));
    const payerUsdcAta = await ata(address(payer), address(inv.mint));
    const [bal, merchantInfo, payerUsdcInfo, rent165] = await Promise.all([
      d.rpc.call('mainnet', 'getBalance', [payer, { commitment: 'confirmed' }]),
      d.rpc.call('mainnet', 'getAccountInfo', [merchantAta, { encoding: 'base64', commitment: 'confirmed' }]),
      d.rpc.call('mainnet', 'getAccountInfo', [payerUsdcAta, { encoding: 'base64', commitment: 'confirmed' }]),
      d.rpc.call<number>('mainnet', 'getMinimumBalanceForRentExemption', [165]),
    ]);
    balances.set(NATIVE_MINT, BigInt(bal.value));
    for (const mint of mints) {
      if (mint === NATIVE_MINT) continue;
      const r = await d.rpc.call('mainnet', 'getTokenAccountsByOwner', [payer, { mint }, { encoding: 'jsonParsed', commitment: 'confirmed' }]);
      balances.set(mint, r.value.reduce((s: bigint, a: any) => s + BigInt(a.account.data.parsed.info.tokenAmount.amount), 0n));
    }
    return {
      balances,
      merchantAtaMissing: merchantInfo.value === null,
      payerUsdcAtaMissing: payerUsdcInfo.value === null,
      rent165Lamports: BigInt(rent165),
    };
  } catch (e) {
    if (e instanceof ApiError) throw new ApiError(502, 'BALANCE_UNAVAILABLE', e.code);
    throw e;
  }
}
