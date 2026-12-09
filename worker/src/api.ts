// Phase 0 HTTP API (B2/B3). Devnet-only unless ALLOWED_NETWORKS says otherwise.
//   POST /v1/invoices        {network, recipient, amountAtomic, label?, memo?}
//   GET  /v1/invoices/:id
//   POST /v1/payments/build  {invoiceId, payer, inputMint}   direct-USDC branch only (swap = Stage C)
// The Worker never signs. It returns an unsigned v0 tx that has already been simulated.
import { address, getAddressDecoder } from '@solana/kit';
import { buildDirectUsdcTx, ata } from './directUsdc.ts';
import { buildSwapUsdcTx, decodeLookupTable, preflightBalances, decodeJupiterExactOut, SwapPolicyError, NATIVE_MINT, DIAG_VARIANTS, type DiagVariant } from './swapUsdc.ts';
import { encodeTransferRequest, formatAmount, isPubkey, USDC_MINTS, type Network } from './solanaPay.ts';
import { DuplicateReference, type Invoice, type Receipt, type Store } from './store.ts';
import { verifyPaymentTx, type VerifyCode } from './verify.ts';
import type { MarketService } from './market.ts';
import { paymentOptions } from './options.ts';

export interface Rpc { call<T = any>(network: Network, method: string, params: unknown[]): Promise<T>; }

export interface Deps {
  store: Store;
  rpc: Rpc;
  now: () => number;
  randomBytes: (n: number) => Uint8Array;
  allowedNetworks: Network[];
  maxAmountAtomic: bigint;
  invoiceTtlMs: number;
  devnetDuplicateTest?: boolean;
  /** Stage C: Jupiter V1 client (mainnet only). Absent = swap disabled. */
  jupiter?: Jupiter;
  /** Hard cap for mainnet invoices during the POC (default 1 USDC). */
  maxMainnetAmountAtomic?: bigint;
  computeUnitPriceMicroLamports?: bigint;
  sleep?: (ms: number) => Promise<void>;
  /** TEMPORARY: allow cancel-only wallet-scanner diagnostic builds (local .dev.vars WALLET_DIAG=1). */
  walletDiag?: boolean;
  /** Stage D: CoinGecko market data (key stays in the Worker). */
  market?: MarketService;
}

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

export function httpJupiter(base = 'https://api.jup.ag/swap/v1'): Jupiter {
  const call = async (path: string, init?: RequestInit) => {
    const r = await fetch(`${base}${path}`, init);
    const t = await r.text();
    if (!r.ok) {
      console.error('jupiter_http', path.split('?')[0], r.status, t.slice(0, 160));
      throw new ApiError(502, 'JUPITER_HTTP', { status: r.status });
    }
    return JSON.parse(t);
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

const U64_MAX = 18446744073709551615n;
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
    label: inv.label, memo: inv.memo,
    createdAt: new Date(inv.createdAt).toISOString(), expiresAt: new Date(inv.expiresAt).toISOString(), status,
    qr: encodeTransferRequest(
      { recipient: inv.recipient, mint: inv.mint, amountAtomic: inv.amountAtomic, reference: inv.reference, label: inv.label, message: null, memo: inv.memo },
      inv.network,
    ),
  };
}

export async function createInvoice(body: any, d: Deps) {
  if (typeof body !== 'object' || body === null) throw new ApiError(400, 'BAD_JSON');
  const net = network(body.network, d);
  const recipient = pubkey(body.recipient, 'recipient');
  if (typeof body.amountAtomic !== 'string' || !/^[1-9][0-9]{0,19}$/.test(body.amountAtomic)) throw new ApiError(400, 'BAD_FIELD', 'amountAtomic');
  const amountAtomic = BigInt(body.amountAtomic);
  if (amountAtomic > U64_MAX || amountAtomic > d.maxAmountAtomic) throw new ApiError(400, 'AMOUNT_LIMIT', d.maxAmountAtomic.toString());
  const mainnetCap = d.maxMainnetAmountAtomic ?? 1_000_000n;
  if (net === 'mainnet' && amountAtomic > mainnetCap) throw new ApiError(400, 'AMOUNT_LIMIT', mainnetCap.toString());
  const label = text(body.label, 'label');
  const memo = text(body.memo, 'memo');
  const now = d.now();
  for (let i = 0; i < 3; i++) {
    const inv: Invoice = {
      id: hexId(d), network: net, reference: getAddressDecoder().decode(d.randomBytes(32)),
      recipient, mint: USDC_MINTS[net].mint, amountAtomic, label, memo,
      createdAt: now, expiresAt: now + d.invoiceTtlMs, status: 'OPEN',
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
  // T19 test hook: rebuild for an already-paid invoice so a real duplicate can land on devnet.
  // Only when the operator enables it locally AND the invoice is devnet. Never on mainnet.
  const duplicateTest = body.duplicateTest === true && d.devnetDuplicateTest === true && inv.network === 'devnet';
  if (inv.status !== 'OPEN' && !duplicateTest) throw new ApiError(409, 'INVOICE_NOT_OPEN', inv.status);
  if (d.now() >= inv.expiresAt) throw new ApiError(409, 'INVOICE_EXPIRED');
  if (payer === inv.reference) throw new ApiError(400, 'BAD_FIELD', 'payer');
  if (inputMint !== inv.mint) {
    const diag = typeof body.diag === 'string' && DIAG_VARIANTS.includes(body.diag) ? body.diag as DiagVariant : undefined;
    if (body.diag !== undefined && (!diag || d.walletDiag !== true)) throw new ApiError(403, 'DIAG_DISABLED');
    return buildSwapPayment(inv, payer, inputMint, d, diag);
  }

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

  const built = await buildDirectUsdcTx({
    payer, recipient: inv.recipient, mint: inv.mint, decimals: usdc.decimals, amountAtomic: inv.amountAtomic,
    reference: inv.reference, memo: inv.memo, createMerchantAta: merchantInfo.value === null,
    blockhash: bh.value.blockhash, lastValidBlockHeight: BigInt(bh.value.lastValidBlockHeight),
  });

  // Fail closed: never hand out a tx that does not simulate cleanly.
  const sim = await d.rpc.call(inv.network, 'simulateTransaction', [built.transactionBase64, {
    encoding: 'base64', sigVerify: false, replaceRecentBlockhash: false, commitment: 'confirmed',
  }]);
  if (sim.value.err !== null) {
    throw new ApiError(422, 'SIMULATION_FAILED', { err: sim.value.err, logs: (sim.value.logs ?? []).slice(-6) });
  }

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
      merchantAtaExists: merchantInfo.value !== null, duplicateTest,
      amountAtomic: inv.amountAtomic.toString(), amount: formatAmount(inv.amountAtomic, usdc.decimals),
      reference: inv.reference, memo: inv.memo, createMerchantAta: merchantInfo.value === null, ataRentLamports, baseFeeLamports: 5000,
      unitsConsumed: sim.value.unitsConsumed ?? null, sizeBytes: built.sizeBytes, instructionCount: built.instructionCount,
    },
    expiresAt: new Date(inv.expiresAt).toISOString(),
  };
}

// --- Stage C: pay with another token, merchant still receives exactly A USDC -----------
// Jupiter V1 ExactOut (ADR-009) -> compose -> simulate (wide CU) -> rebuild with tight CU -> simulate again.
// Every step fails closed; nothing is returned unless the final tx simulated with merchant delta == A.
async function buildSwapPayment(inv: Invoice, payer: string, inputMint: string, d: Deps, diagVariant?: DiagVariant) {
  if (!d.jupiter) throw new ApiError(422, 'SWAP_DISABLED');
  if (inv.network !== 'mainnet') throw new ApiError(422, 'SWAP_MAINNET_ONLY', 'Jupiter routes exist on mainnet only');
  const input = SWAP_INPUTS[inputMint];
  if (!input) throw new ApiError(422, 'INPUT_NOT_ALLOWED', inputMint);
  const usdc = USDC_MINTS[inv.network];
  const slippageBps = 50;
  const cuPrice = d.computeUnitPriceMicroLamports ?? 20_000n;

  const quote = await d.jupiter.quote({ inputMint, outputMint: inv.mint, amount: inv.amountAtomic.toString(), swapMode: 'ExactOut', slippageBps: String(slippageBps), maxAccounts: '40' });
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
    quote, jup, lookupTables, computeUnitPriceMicroLamports: cuPrice, diagVariant,
  };
  const simulate = async (b64: string) => (await d.rpc.call(inv.network, 'simulateTransaction', [b64, {
    encoding: 'base64', sigVerify: false, replaceRecentBlockhash: false, commitment: 'confirmed',
    accounts: { encoding: 'jsonParsed', addresses: [merchantAta] },
  }])).value;
  const preMerchant = createMerchantAta ? 0n : BigInt((await d.rpc.call(inv.network, 'getTokenAccountBalance', [merchantAta, { commitment: 'confirmed' }])).value.amount);

  let built;
  let sim;
  try {
    built = await buildSwapUsdcTx({ ...base, computeUnitLimit: 1_400_000 });
    sim = await simulate(built.transactionBase64);
    if (sim.err !== null || !sim.unitsConsumed) throw new ApiError(422, 'SIMULATION_FAILED', { err: sim.err, logs: (sim.logs ?? []).slice(-6) });
    const limit = Math.ceil(sim.unitsConsumed * 1.15) + 5000;
    built = await buildSwapUsdcTx({ ...base, computeUnitLimit: limit });
    sim = await simulate(built.transactionBase64);
    if (sim.err !== null) throw new ApiError(422, 'SIMULATION_FAILED', { err: sim.err, logs: (sim.logs ?? []).slice(-6) });
    const post = BigInt(sim.accounts?.[0]?.data?.parsed?.info?.tokenAmount?.amount ?? 0);
    if (post - preMerchant !== (diagVariant === 'noTransfer' ? 0n : inv.amountAtomic)) throw new ApiError(422, 'SIMULATED_DELTA_MISMATCH', `${post - preMerchant}`);
    const route = decodeJupiterExactOut(jup.swapInstruction);
    const pf = preflightBalances({
      inputMint, maxInAtomic: route.maxIn, payerLamports: BigInt(bal.value), payerInputTokenAtomic: payerInputAtomic,
      computeUnitLimit: limit, computeUnitPriceMicroLamports: cuPrice, signatures: 1,
      permanentRentLamports: BigInt(ataRentLamports + payerUsdcAtaRent), temporaryRentLamports: inputMint === NATIVE_MINT ? BigInt(rent165) : 0n,
    });
    if (!pf.ok) throw new ApiError(422, pf.code, pf.detail);

    if (diagVariant) {
      // Diagnostic only: no attempt row, never a payment.
      return {
        diag: diagVariant, transactionBase64: built.transactionBase64, lastValidBlockHeight: String(bh.value.lastValidBlockHeight),
        maxInAtomic: route.maxIn.toString(), unitsConsumed: sim.unitsConsumed ?? null, instructionCount: built.instructionCount, sizeBytes: built.sizeBytes,
      };
    }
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
        merchantAtaExists: !createMerchantAta, duplicateTest: false, path: 'swap',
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
    if (req.method === 'GET' && p === '/health') return Response.json({ status: 'ok' });
    if (req.method === 'POST' && p === '/v1/invoices') return Response.json(await createInvoice(await json(req), d), { status: 201 });
    if (req.method === 'GET' && p.startsWith('/v1/invoices/')) return Response.json(await getInvoice(p.slice('/v1/invoices/'.length), d));
    if (req.method === 'POST' && p === '/v1/payments/build') return Response.json(await buildPayment(await json(req), d));
    if (req.method === 'POST' && p === '/v1/payments/verify') return Response.json(await verifyPayment(await json(req), d));
    if (req.method === 'GET' && p === '/v1/market') return Response.json(await getMarket(url, d));
    if (req.method === 'POST' && p === '/v1/options') return Response.json(await getOptions(await json(req), d));
    return Response.json({ code: 'NOT_FOUND' }, { status: 404 });
  } catch (e) {
    if (e instanceof ApiError) return Response.json({ code: e.code, detail: e.detail ?? null }, { status: e.status });
    console.error('internal', e instanceof Error ? e.message : 'unknown');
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
  let inv: Invoice | null;
  if (typeof body.invoiceId === 'string') inv = await d.store.getInvoice(body.invoiceId);
  else if (typeof body.reference === 'string' && isPubkey(body.reference)) inv = await d.store.getInvoiceByReference(body.reference);
  else throw new ApiError(400, 'BAD_FIELD', 'invoiceId|reference');
  if (!inv) throw new ApiError(404, 'NOT_FOUND');
  const payer = body.payer === undefined || body.payer === null ? null : pubkey(body.payer, 'payer');
  return paymentOptions(inv, payer, d.market, d);
}

async function json(req: Request): Promise<unknown> {
  const t = await req.text();
  if (t.length > 4096) throw new ApiError(413, 'BODY_TOO_LARGE');
  try { return JSON.parse(t); } catch { throw new ApiError(400, 'BAD_JSON'); }
}

export function httpRpc(urls: Record<Network, string>): Rpc {
  return {
    async call(network, method, params) {
      if (!urls[network]) throw new ApiError(503, 'RPC_NOT_CONFIGURED', network);
      const r = await fetch(urls[network], {
        method: 'POST', headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }),
      });
      if (!r.ok) {
        const body = (await r.text().catch(() => '')).slice(0, 160);
        console.error('rpc_http', network, method, r.status, body);
        throw new ApiError(502, 'RPC_HTTP', { method, status: r.status });
      }
      const j: any = await r.json();
      if (j.error) throw new ApiError(502, 'RPC_ERROR', { method, code: j.error.code });
      return j.result;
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
    duplicate: r.duplicate, late: r.late, verifiedAt: new Date(r.verifiedAt).toISOString(),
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
    const late = v.blockTime !== null && v.blockTime * 1000 > inv.expiresAt;
    const commitment = conf === 'finalized' ? 'finalized' : 'confirmed';
    const out = await d.store.recordReceipt({
      network: inv.network, signature: sig, invoiceId: inv.id, slot: v.slot, amountAtomic: v.amountAtomic,
      recipient: inv.recipient, commitment, late, verifiedAt: d.now(),
    });
    if (out.kind === 'signature_used_elsewhere') rejected.push({ signature: sig, code: 'SIGNATURE_USED_BY_OTHER_INVOICE' });
    else if (out.kind === 'existing' && commitment === 'finalized' && out.receipt.commitment !== 'finalized') {
      await d.store.upgradeReceiptCommitment(inv.network, sig);
    }
  }

  // Credit = first non-duplicate, non-late receipt. Late payments are recorded but need manual reconciliation.
  const receipts = await d.store.listReceipts(inv.id);
  const credit = receipts.find((r) => !r.duplicate && !r.late);
  if (credit) {
    const to = credit.commitment === 'finalized' ? 'FINALIZED' : 'CONFIRMED';
    await d.store.setInvoiceStatus(inv.id, to === 'FINALIZED' ? ['OPEN', 'PENDING', 'CONFIRMED'] : ['OPEN', 'PENDING'], to);
  }
  const fresh = (await d.store.getInvoice(inv.id))!;
  const view = invoiceView(fresh, d);
  return {
    invoiceId: inv.id,
    status: view.status,
    paid: credit !== undefined,
    receipts: receipts.map(receiptView),
    duplicates: receipts.filter((r) => r.duplicate).length,
    requiresReconciliation: receipts.some((r) => r.late || r.duplicate),
    rejected,
    pending,
  };
}
