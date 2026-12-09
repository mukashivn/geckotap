// Capture a live CoinGecko onchain simple price response as a test fixture + evidence. Never prints the key.
import { writeFileSync, mkdirSync } from 'node:fs';
const key = process.env.COINGECKO_API_KEY;
const addrs = [
  'So11111111111111111111111111111111111111112', 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v',
  'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB', 'JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN',
  'DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263',
].sort();
const q = 'include_market_cap=true&include_24hr_vol=true&include_24hr_price_change=true&include_total_reserve_in_usd=true&include_inactive_source=true';
const r = await fetch(`https://pro-api.coingecko.com/api/v3/onchain/simple/networks/solana/token_price/${addrs.join(',')}?${q}`, { headers: { 'x-cg-pro-api-key': key } });
const raw = await r.json();
const out = { capturedAt: new Date().toISOString(), endpoint: '/onchain/simple/networks/solana/token_price/{addresses}', plan: 'pro', httpStatus: r.status, addresses: addrs, raw };
mkdirSync('../fixtures/market', { recursive: true });
writeFileSync('../fixtures/market/cg-onchain-simple-live.json', JSON.stringify(out, null, 2));
console.log('status', r.status, 'capturedAt', out.capturedAt, 'keys', Object.keys(raw.data.attributes).join(','));
