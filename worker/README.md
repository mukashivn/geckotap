# GeckoTap Worker — Phase 0 scaffold

Requires Node.js 22. From this directory:

```sh
npm install
cp -n .dev.vars.example .dev.vars
npm test
npm run dev
```

Set `COINGECKO_API_KEY` in `.dev.vars` for the local Worker. Keep the real key out of Git, chat, logs, and the Android app. For any later approved deployment, use a Wrangler secret instead of a plain `vars` entry. The planned Analyst integration uses `https://pro-api.coingecko.com` with the `x-cg-pro-api-key` header, server-side only.

`GET /health` checks that the handler is running; it does not check secrets or providers.

## Solana RPC

Public endpoints `api.devnet.solana.com` / `api.mainnet-beta.solana.com` return HTTP 403 "Your IP or provider is blocked from this endpoint" for requests made from a Worker (workerd adds a `CF-Worker` header; reproduced locally with `wrangler dev` and with `curl -H 'CF-Worker: x'`). The Worker therefore needs a dedicated RPC provider URL. Put it in `.dev.vars` (overrides the `vars` in `wrangler.jsonc`, never committed):

```
SOLANA_DEVNET_RPC_URL=https://<provider devnet URL with key>
SOLANA_MAINNET_RPC_URL=https://<provider mainnet URL with key>
```

For an approved deploy use `wrangler secret put`. Treat the URL as a secret if it embeds an API key.

## Local D1

```sh
npx wrangler d1 migrations apply geckotap-poc --local
npm run dev
```

Endpoints (devnet only by default, `ALLOWED_NETWORKS`): `POST /v1/invoices`, `GET /v1/invoices/:id`, `POST /v1/payments/build` (direct USDC only; builds, simulates, returns an unsigned v0 tx; never signs).
