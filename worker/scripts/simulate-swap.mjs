// C1-C3: compose + SIMULATE an atomic "any token -> exact USDC" Solana Pay tx on MAINNET.
// Never signs, never sends. Reads SOLANA_MAINNET_RPC_URL from env (never printed).
// Run (from worker/):
//   set -a; . ./.dev.vars; set +a
//   node --disable-warning=ExperimentalWarning --experimental-strip-types scripts/simulate-swap.mjs \
//     --payer <pubkey> --recipient <pubkey> [--input SOL|USDT|<mint>] [--amount 0.1] [--memo text]
//     [--cu-price 20000] [--slippage 50] [--max-in <atomic>] [--out ../evidence/mainnet]
// Two passes: simulate with CU limit 1.4M, then rebuild with limit = ceil(used*1.15)+5000 and simulate again.
import { mkdir, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { generateKeyPairSigner, address, getBase58Encoder, getBase58Decoder } from '@solana/kit';
import { buildSwapUsdcTx, decodeLookupTable, SwapPolicyError, preflightBalances, NATIVE_MINT, TOKEN_ACCOUNT_RENT } from '../src/swapUsdc.ts';
import { ata } from '../src/directUsdc.ts';
import { USDC_MINTS, parseAmount } from '../src/solanaPay.ts';

const RPC = process.env.SOLANA_MAINNET_RPC_URL;
if (!RPC) { console.error('SOLANA_MAINNET_RPC_URL not set'); process.exit(2); }
const JUP = 'https://api.jup.ag/swap/v1';
const ALIASES = { SOL: 'So11111111111111111111111111111111111111112', USDT: 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB' };
const args = Object.fromEntries(process.argv.slice(2).reduce((a, v, i, arr) => (v.startsWith('--') ? [...a, [v.slice(2), arr[i + 1]]] : a), []));
if (!args.payer || !args.recipient) { console.error('usage: --payer <pubkey> --recipient <pubkey> [--input SOL] [--amount 0.1]'); process.exit(2); }

const usdc = USDC_MINTS.mainnet;
const inputMint = ALIASES[args.input ?? 'SOL'] ?? args.input;
const amountAtomic = parseAmount(args.amount ?? '0.1', usdc.decimals);
const slippageBps = Number(args.slippage ?? 50);
const cuPrice = BigInt(args['cu-price'] ?? 20000);
const outDir = args.out ?? '../evidence/mainnet';
const b58 = (b) => getBase58Decoder().decode(b);
const short = (s) => `${s.slice(0, 4)}…${s.slice(-4)}`;

async function rpc(method, params) {
  const r = await fetch(RPC, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }) });
  if (!r.ok) throw new Error(`${method}: HTTP ${r.status}`);
  const j = await r.json();
  if (j.error) throw new Error(`${method}: ${JSON.stringify(j.error)}`);
  return j.result;
}
async function jup(path, init) {
  const r = await fetch(`${JUP}${path}`, init);
  const t = await r.text();
  if (!r.ok) throw new Error(`jupiter ${path.split('?')[0]}: HTTP ${r.status} ${t.slice(0, 300)}`);
  return JSON.parse(t);
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const reference = args.reference ?? (await generateKeyPairSigner()).address;
if (args.recipient === 'random') args.recipient = (await generateKeyPairSigner()).address; // T11: merchant without USDC ATA
const payerUsdcAta = await ata(address(args.payer), address(usdc.mint));
const merchantAta = await ata(address(args.recipient), address(usdc.mint));

// C1a: Jupiter V1 ExactOut quote + raw instructions (keyless, 0.5 RPS).
const q = new URLSearchParams({ inputMint, outputMint: usdc.mint, amount: amountAtomic.toString(), swapMode: 'ExactOut', slippageBps: String(slippageBps), maxAccounts: '40' });
const quote = await jup(`/quote?${q}`);
await sleep(2100);
const jupIx = await jup('/swap-instructions', {
  method: 'POST', headers: { 'content-type': 'application/json' },
  body: JSON.stringify({ quoteResponse: quote, userPublicKey: args.payer, wrapAndUnwrapSol: true, dynamicComputeUnitLimit: false, useSharedAccounts: true }),
});

const alts = jupIx.addressLookupTableAddresses ?? [];
const [altInfos, merchInfo, payerUsdcInfo, bh, solBal] = await Promise.all([
  alts.length ? rpc('getMultipleAccounts', [alts, { encoding: 'base64', commitment: 'confirmed' }]) : { value: [] },
  rpc('getAccountInfo', [merchantAta, { encoding: 'base64', commitment: 'confirmed' }]),
  rpc('getAccountInfo', [payerUsdcAta, { encoding: 'base64', commitment: 'confirmed' }]),
  rpc('getLatestBlockhash', [{ commitment: 'confirmed' }]),
  rpc('getBalance', [args.payer, { commitment: 'confirmed' }]),
]);
const lookupTables = Object.fromEntries(alts.map((a, i) => {
  const v = altInfos.value[i];
  if (!v) throw new Error(`ALT ${a} not found`);
  return [a, decodeLookupTable(v.data[0], b58)];
}));
const rent165 = await rpc('getMinimumBalanceForRentExemption', [165]);
const rentAta = merchInfo.value === null ? rent165 : 0;

const base = {
  payer: args.payer, recipient: args.recipient, mint: usdc.mint, decimals: usdc.decimals, amountAtomic, reference,
  memo: args.memo ?? null, createMerchantAta: merchInfo.value === null,
  blockhash: bh.value.blockhash, lastValidBlockHeight: BigInt(bh.value.lastValidBlockHeight),
  quote, jup: jupIx, lookupTables, computeUnitPriceMicroLamports: cuPrice,
  maxInAtomic: args['max-in'] ? BigInt(args['max-in']) : undefined,
};

const watch = [payerUsdcAta, merchantAta];
async function simulate(built) {
  const sim = await rpc('simulateTransaction', [built.transactionBase64, {
    encoding: 'base64', sigVerify: false, replaceRecentBlockhash: true, commitment: 'confirmed',
    accounts: { encoding: 'jsonParsed', addresses: watch },
  }]);
  return sim.value;
}
const amt = (a) => (a ? BigInt(a.data?.parsed?.info?.tokenAmount?.amount ?? 0) : 0n);
const preTok = async (acct, info) => (info.value === null ? 0n : BigInt((await rpc('getTokenAccountBalance', [acct, { commitment: 'confirmed' }])).value.amount));

const summary = {
  test: 'C3 mainnet simulate (swap -> exact USDC, atomic)', at: new Date().toISOString(), network: 'mainnet',
  payer: short(args.payer), recipient: short(args.recipient), reference: short(reference),
  inputMint, amountAtomic: amountAtomic.toString(), slippageBps, cuPriceMicroLamports: cuPrice.toString(),
  quote: {
    swapMode: quote.swapMode, inAmount: quote.inAmount, outAmount: quote.outAmount, otherAmountThreshold: quote.otherAmountThreshold,
    priceImpactPct: quote.priceImpactPct, route: (quote.routePlan ?? []).map((r) => r.swapInfo?.label),
  },
  jupiter: {
    computeBudget: (jupIx.computeBudgetInstructions ?? []).length, setup: (jupIx.setupInstructions ?? []).map((i) => short(i.programId)),
    swapAccounts: jupIx.swapInstruction?.accounts?.length, cleanup: !!jupIx.cleanupInstruction, other: (jupIx.otherInstructions ?? []).length, alts: alts.length,
  },
  pre: { payerLamports: solBal.value, payerUsdcAtaExists: payerUsdcInfo.value !== null, merchantAtaExists: merchInfo.value !== null, ataRentLamportsIfCreated: rentAta },
  passes: [],
};

try {
  const [preP, preM] = [await preTok(payerUsdcAta, payerUsdcInfo), await preTok(merchantAta, merchInfo)];
  let limit = 1_400_000;
  for (const pass of [1, 2]) {
    const built = await buildSwapUsdcTx({ ...base, computeUnitLimit: limit });
    const sim = await simulate(built);
    const [pAfter, mAfter] = sim.accounts ?? [];
    const rec = {
      pass, computeUnitLimit: limit, sizeBytes: built.sizeBytes, instructionCount: built.instructionCount, altsUsed: built.lookupTablesUsed.length,
      droppedJupiterCB: built.droppedJupiterComputeBudget, maxInAtomic: built.maxInAtomic,
      err: sim.err, unitsConsumed: sim.unitsConsumed,
      priorityFeeLamports: ((BigInt(limit) * cuPrice + 999_999n) / 1_000_000n).toString(),
      logsTail: (sim.logs ?? []).slice(-6),
    };
    if (sim.err === null) {
      rec.merchantDeltaAtomic = (amt(mAfter) - preM).toString();
      rec.payerUsdcDeltaAtomic = (amt(pAfter) - preP).toString();
      rec.merchantDeltaMatches = amt(mAfter) - preM === amountAtomic;
    }
    summary.passes.push(rec);
    if (sim.err !== null || !sim.unitsConsumed) break;
    limit = Math.ceil(sim.unitsConsumed * 1.15) + 5000;
  }
} catch (e) {
  summary.policyError = e instanceof SwapPolicyError ? e.code : String(e.message ?? e).slice(0, 300);
}

// T10 preflight on the real balances for this quote.
const okPass = summary.passes.find((p) => p.err === null && p.pass === 2);
const cuLimit = okPass?.computeUnitLimit ?? 1_400_000;
const wsolTemp = inputMint === NATIVE_MINT ? BigInt(rent165) : 0n;
let payerInputTokenAtomic = null;
if (inputMint !== NATIVE_MINT) {
  const accts = await rpc('getTokenAccountsByOwner', [args.payer, { mint: inputMint }, { encoding: 'jsonParsed', commitment: 'confirmed' }]);
  payerInputTokenAtomic = accts.value.reduce((s, a) => s + BigInt(a.account.data.parsed.info.tokenAmount.amount), 0n);
  summary.pre.payerInputTokenAtomic = payerInputTokenAtomic.toString();
}
summary.preflight = preflightBalances({
  inputMint, maxInAtomic: BigInt(quote.otherAmountThreshold), payerLamports: BigInt(solBal.value), payerInputTokenAtomic,
  computeUnitLimit: cuLimit, computeUnitPriceMicroLamports: cuPrice, signatures: 1,
  permanentRentLamports: BigInt(rentAta) + (payerUsdcInfo.value === null ? BigInt(rent165) : 0n), temporaryRentLamports: wsolTemp,
});

// Optional fixture dump for unit tests (public data only: Jupiter response + ALT contents).
if (args.fixture) {
  await writeFile(args.fixture, JSON.stringify({ capturedAt: summary.at, payer: args.payer, recipient: args.recipient, reference, amountAtomic: amountAtomic.toString(), blockhash: bh.value.blockhash, lastValidBlockHeight: bh.value.lastValidBlockHeight, quote, jup: jupIx, lookupTables, merchantAtaExists: merchInfo.value !== null }, null, 2));
  console.log(`fixture ${args.fixture}`);
}

// C4 failure simulations (same Jupiter data; nothing signed or sent).
if (args.c4 !== undefined && okPass) {
  const c4 = {};
  const run = async (label, over, simOpts) => {
    try {
      const built = await buildSwapUsdcTx({ ...base, computeUnitLimit: cuLimit, ...over });
      const sim = simOpts ? await rpc('simulateTransaction', [built.transactionBase64, { encoding: 'base64', sigVerify: false, commitment: 'confirmed', ...simOpts }]).then((r) => r.value) : await simulate(built);
      c4[label] = { built: true, sizeBytes: built.sizeBytes, err: sim.err, unitsConsumed: sim.unitsConsumed, logsTail: (sim.logs ?? []).filter((l) => /error|failed|insufficient|Error/i.test(l)).slice(-4) };
    } catch (e) {
      c4[label] = { built: false, refused: e instanceof SwapPolicyError ? e.code : String(e.message ?? e).slice(0, 200) };
    }
  };
  // T08: final transfer asks for 1 atomic more than the swap delivers (payer has 0 extra USDC) -> whole tx must revert.
  await run('T08_transferExceedsSwapOut', { testOnlyTransferAmountAtomic: amountAtomic + 1n + BigInt(summary.passes[1]?.payerUsdcDeltaAtomic ?? 0) + await preTok(payerUsdcAta, payerUsdcInfo) });
  // T09: max input limit below the quote's threshold -> builder refuses.
  await run('T09_maxInBelowThreshold', { maxInAtomic: BigInt(quote.otherAmountThreshold) - 1n });
  // T12: no ALTs -> size check refuses (or proves it fits).
  await run('T12_withoutAlts', { jup: { ...jupIx, addressLookupTableAddresses: [] } });
  // T12b: ALT address that the caller could not load -> refuse.
  await run('T12_altNotLoaded', { lookupTables: {} });
  // T13: stale blockhash (from ~400 slots ago), no replacement -> RPC rejects.
  const slot = await rpc('getSlot', [{ commitment: 'finalized' }]);
  let old = null;
  for (let s = slot - 400; s > slot - 420 && !old; s--) old = await rpc('getBlock', [s, { transactionDetails: 'none', rewards: false, maxSupportedTransactionVersion: 0 }]).catch(() => null);
  if (old) await run('T13_staleBlockhash', { blockhash: old.blockhash }, { replaceRecentBlockhash: false });
  // T25 (builder side): Jupiter response with a foreign signer / non-allowlisted setup program -> refuse.
  const foreign = (await generateKeyPairSigner()).address;
  await run('T25_foreignSignerInSwap', { jup: { ...jupIx, swapInstruction: { ...jupIx.swapInstruction, accounts: [...jupIx.swapInstruction.accounts, { pubkey: foreign, isSigner: true, isWritable: false }] } } });
  await run('T25_setupProgramNotAllowed', { jup: { ...jupIx, setupInstructions: [...(jupIx.setupInstructions ?? []), { programId: foreign, accounts: [], data: '' }] } });
  summary.c4 = c4;
}

await mkdir(outDir, { recursive: true });
const file = join(outDir, `c3-sim-${(args.input ?? 'SOL').slice(0, 8)}-${summary.at.replace(/[:.]/g, '-')}.json`);
await writeFile(file, JSON.stringify(summary, (k, v) => (typeof v === "bigint" ? v.toString() : v), 2));
console.log(JSON.stringify(summary, (k, v) => (typeof v === "bigint" ? v.toString() : v), 2));
console.log(`written ${file}`);
