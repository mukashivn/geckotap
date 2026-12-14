# GeckoTap

**Pay any Solana QR invoice with the token you already hold. The merchant always receives exactly the USDC they asked for.**

GeckoTap is a native Android app (Kotlin, Jetpack Compose) for Solana Mobile Seeker and any Android phone. A merchant creates a USDC invoice and shows a Solana Pay QR. A customer scans it with the camera, sees which token is cheapest to pay with, reviews the exact terms, and signs in their wallet. CoinGecko market data ranks the options and warns about risky ones. The chain, not the app, enforces the result.

Submission for the **Long Tail: Seeker Mobile Apps with Coingecko Data** track (Superteam Earn).

| | |
|---|---|
| Installable APK | [GitHub release `v1.1`](https://github.com/mukashivn/geckotap/releases/tag/v1.1) (`geckotap-v1.1.apk`, signed, SHA-256 in the release notes). Earlier: [`v1.0`](https://github.com/mukashivn/geckotap/releases/tag/v1.0) |
| Demo video (98 s) | https://youtube.com/shorts/FZ6LSlw5SVc |
| Demo v1.1, local currency (63 s) | https://youtu.be/4GamueLbg0w: merchant charges 0.10 EUR, customer pays USDC, Solana mainnet ([mp4 in repo](docs/media/geckotap-fiat-eur-demo.mp4)) |
| Live backend | `https://geckotap-worker.bee-dev.workers.dev` (Cloudflare Worker, Solana mainnet + devnet) |
| App identity (wallet verification) | `https://geckotap-id.bee-dev.workers.dev/.well-known/assetlinks.json` |
| Licence | MIT |

## Submission checklist

| Requirement | Where |
|---|---|
| Live project | Installable APK (release `v1.1`) talking to the live Worker above |
| Public GitHub repo | this repository |
| Demo video, up to 3 min | https://youtu.be/4GamueLbg0w (63 s, v1.1 local currency, mainnet) and https://youtube.com/shorts/FZ6LSlw5SVc (98 s, v1.0 wallet connect and sign on mainnet) |
| How CoinGecko is used | [How Coingecko API is used](#how-coingecko-api-is-used) |
| How Solana is used | [How Solana Mobile is used](#how-solana-mobile-is-used) |
| Run it from the README | [Run it (judges)](#run-it-judges) |
| Setup and `.env.example` | [Build from source](#build-from-source), [`.env.example`](.env.example) |
| Built during the event | [Built during the hackathon](#built-during-the-hackathon) |

## Demo: charge in EUR, get paid in USDC

![Merchant (left) charges 0.10 EUR, customer (right) pays USDC with Phantom, real time on Solana mainnet](docs/media/demo-eur.gif)

Real time, no cuts. Left: merchant enters 0.10 EUR, GeckoTap converts it with the CoinGecko USDC rate to an invoice for 0.107839 USDC. Right: customer scans, pays USDC with Phantom. Both screens show paid within seconds. Transaction: [`4HLv2UR5…P99wCm` on Solscan](https://solscan.io/tx/4HLv2UR5K7FxEMMHBvtR9s4EA3mp5zxiqiGFHHA6tyyd6Z1gnX876YLSiLsj5XrDn8ojQzs9fjEq45ioSLP99wCm). Full video: https://youtu.be/4GamueLbg0w

## Screenshots

| Receive in local currency | Invoice QR (EUR + USDC) | History | Settings | Wallet |
|---|---|---|---|---|
| ![Receive keypad in EUR with live CoinGecko rate](docs/screenshots/receive-eur-keypad.jpg) | ![Invoice QR showing 2.00 EUR and 2.15668 USDC](docs/screenshots/invoice-eur-qr.jpg) | ![History with fiat values](docs/screenshots/history-fiat.jpg) | ![Settings with local currency](docs/screenshots/settings-local-currency.jpg) | ![Wallet balances on mainnet](docs/screenshots/wallet-mainnet.jpg) |

| Pay options (CoinGecko data) | Pay screen |
|---|---|
| ![Pay options with CoinGecko attribution](docs/screenshots/pay-options-coingecko.png) | ![Pay screen](docs/screenshots/pay-devnet.png) |

## The problem

A shop prices in USDC. The customer holds SOL, USDT, JUP or BONK. Today they swap first in another app, guess the amount, and hope it arrives. GeckoTap does the swap inside the payment: one signed transaction swaps the customer's token and pays the merchant, and the merchant's credit is exact.

Would someone use it next week? A seller who takes USDC and a buyer who does not hold USDC: yes. Both can try it with the APK and a wallet.

## What it does

- **Merchant (Receive):** enter the amount in your local currency (VND, USD, EUR, SGD, THB, IDR, PHP, JPY, KRW, INR; the first run follows the device region) or in USDC, with a `<currency> | USDC` switch. A fiat amount is converted with the live CoinGecko USDC rate and the invoice stores both, so merchant and customer see the same "0.10 EUR = 0.107839 USDC". A USDC amount shows an approximate local value marked "≈". Minimum 0.01 USDC, get a Solana Pay QR with a unique reference, 10 minute expiry by default. The screen updates live: waiting, confirming, paid. An invoice is marked paid only after the Worker verifies the chain (recipient, mint, exact amount, reference). A payer who taps Cancel shows "Payer cancelled" on the merchant screen.
- **Customer (Pay):** scan the QR with the camera, open a `solana:` link, or paste it. Options are USDC direct, or swap from SOL, USDT, JUP, BONK (Jupiter ExactOut). Ranked by estimated effective cost, with "Lowest est. cost" only when every cost is known.
- **Review before signing:** merchant receives (exact), maximum the customer can be debited, network fee, route. The app rebuilds the transaction fresh and refuses to sign if recipient, merchant credit, fee or maximum debit changed.
- **Failure handling:** wallet rejected, quote expired, insufficient balance, RPC dropped a transaction, status unknown. When the status is unknown the app says "do not pay again", keeps checking, and rebroadcasts the identical signed bytes (same signature, cannot double pay).
- **History and receipts:** device-only journal. Wallet balances (USDC, SOL). Settings with network (Mainnet default, Devnet), expiry and transparency.

## How Coingecko API is used

CoinGecko data is in the payment decision, not a side panel. The Worker calls the onchain endpoint
`GET /onchain/simple/networks/solana/token_price/{addresses}` (Pro API, `pro-api.coingecko.com`, header `x-cg-pro-api-key`) for USDC, SOL, USDT, JUP and BONK ([`worker/src/market.ts`](worker/src/market.ts)).

Fields used per token: price (USD), market cap, 24h volume, 24h price change, pool reserve (USD), last trade time. They drive [`worker/src/options.ts`](worker/src/options.ts):

- **Ranking and estimates:** each option's estimated input amount and effective cost (token price ratio plus network fee and rent, priced with SOL from CoinGecko). The list is ordered by it.
- **Warnings shown on the option:** `Thin liquidity` (reserve under \$100k), `High 24h volatility`, `Off $1.00 peg` (stablecoin more than 1% off), stale last trade, stale market data, price unknown. Warnings do not block, they inform.
- **Fee display:** SOL price turns the network fee and account rent into USD.
- **Freshness:** responses are cached for 30 s. If CoinGecko fails, the app shows the last good data marked "stale" with its real observed time, or says the data is unavailable. It never invents a price.
- **Local currency pricing (v1.1):** the Worker calls `GET /simple/price?ids=usd-coin&vs_currencies=<fiat list>&include_last_updated_at=true&precision=full` ([`worker/src/fiat.ts`](worker/src/fiat.ts)) to convert a fiat amount to USDC when the invoice is created. The rate and its CoinGecko timestamp are stored on the invoice, so the value never drifts between the two phones. Conversion uses integer math only. If the rate is missing, older than 5 minutes, or CoinGecko's own update time is older than 15 minutes, a fiat invoice is refused rather than priced with a guess.
- **Attribution:** "Price data by CoinGecko" with link, shown on the Pay screen next to the options (with "Updated … ago"), under the Receive rate line, on the invoice and in Settings.
- **API key never ships in the app.** The phone talks to the Worker only. The key is a Worker secret. Both APKs are scanned for it (see [Security](#security)).

Boundary, stated plainly: CoinGecko prices are estimates. The amount actually debited comes from the Jupiter quote and is capped on-chain by the signed transaction (`maxIn`). CoinGecko ranks and warns, the transaction guarantees.

## How Solana Mobile is used

- **Seeker Connect** (`com.solanamobile:seeker-connect` 0.2.0, with its Mobile Wallet Adapter link) connects the wallet and signs. `SeekerConnectButton` is the connect entry. See [`MainViewModel.kt`](android/app/src/main/java/com/android/MainViewModel.kt): `connect`, `signMessages`, `signTransactions`, `transact`, `disconnect`.
- **The app sends the transaction, not the wallet.** The wallet only signs (`signTransactions`). The app verifies the returned bytes (only ComputeBudget changes and a short trailing block of Lighthouse assertions on the payer's own accounts are allowed), then submits through the Worker RPC proxy, so it can rebroadcast and track the exact signature.
- **Solana Pay** transfer requests with a unique reference public key. Payment is an SPL `TransferChecked` that is always the last meaningful instruction.
- **On-chain data** for verification: signatures by reference, transaction contents, token balance deltas, finality.
- **Jupiter** ExactOut swap composed into the same v0 transaction (address lookup tables), simulated by the Worker and again by the phone.
- **Wallet identity:** the app declares `https://geckotap-id.bee-dev.workers.dev` as its identity. Its `assetlinks.json` lists the release signing certificate, so the wallet shows the GeckoTap name and domain without warning.
- Tested end to end on Solana mainnet with Phantom on Android through Seeker Connect: direct USDC and USDT swap payments, finalized. It has not been tested on a physical Seeker device.
- **Fake Wallet (Solana Mobile reference wallet, v2.2.1):** connect works (Devnet account shown in the app and balances read). Paying does not work: Fake Wallet times out its source verification on `reauthorize`, so the next `authorize` returns a new random account and GeckoTap, which fails closed when the signer differs from the account the customer reviewed, cancels the payment ("Nothing was sent"). Use Phantom or another wallet that keeps its account across sessions to pay.

## Run it (judges)

1. Download `geckotap-v1.1.apk` from the [release](https://github.com/mukashivn/geckotap/releases/tag/v1.1) and install it (allow unknown sources). Android 8.0 (API 26) or newer.
2. Open GeckoTap, finish onboarding, choose **Connect wallet**, approve in your wallet (Phantom, or a Seeker wallet).
3. **Wallet** tab shows your balances. The default network is **Mainnet (real funds)**. Mainnet is the recommended way to see the point of the app: pay in USDT, SOL, JUP or BONK and the merchant still receives exact USDC through a Jupiter swap, with CoinGecko data ranking the options. Mainnet uses real funds: start with a small amount (minimum 0.01 USDC). For a no-cost test, switch to Devnet in Settings (direct USDC only, no swap) and pay with Phantom set to Devnet. Fake Wallet can connect but cannot complete a payment (see above).
4. To pay without a second phone: **Receive** creates an invoice with a QR. Tap **Use a different address** and enter a second wallet address you own (for example another Phantom account), because paying an invoice from the same wallet it pays into is a self-transfer and not a valid test (the merchant balance does not change, so the Worker cannot verify it as paid). Use **Share link** to put the `solana:` payment link somewhere you can copy it, then **Scan > Paste payment link** on the same phone. With two phones, scan the QR with the camera. A `solana:` link opened from another app also opens GeckoTap.
5. Pick a payment option, check the review, approve in the wallet.

Mainnet invoices have no low cap (minimum 0.01 USDC, maximum 1,000,000 USDC), so test with a small amount, for example 0.10 EUR, which costs cents. Try the local currency: in Receive tap the currency side of the switch, enter the amount, and compare the EUR and USDC values on both phones.

## Build from source

Requirements: JDK 17, Android SDK 37, Node.js 22.

Worker (local):

```sh
cd worker
npm install
cp .dev.vars.example .dev.vars      # fill in your own keys, see ../.env.example
npm test                            # 191 tests
npm run dev -- --port 8787
```

Android (debug build talks to the local Worker through `adb reverse`):

```sh
adb reverse tcp:8787 tcp:8787
cd android
./gradlew :app:testDebugUnitTest    # 221 tests
./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
```

Debug builds use `http://127.0.0.1:8787`. Release builds use the HTTPS Worker above and are signed with a keystore you provide in a git-ignored `android/release-signing.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). Without it `assembleRelease` produces an unsigned APK. Live swap in debug builds needs `-PgeckotapDemoSwap=true`.

Environment variables are listed in [`.env.example`](.env.example). No real keys are in this repository.

## Architecture

```
Android app (Kotlin, Compose, Seeker Connect)
   |  HTTPS JSON
   v
Cloudflare Worker  (worker/)        D1: invoices, attempts, receipts
   |-- CoinGecko onchain API   (prices, reserves, volume, 24h change)
   |-- Jupiter                 (ExactOut quote + swap instructions)
   |-- Solana RPC (key in Worker secret; phone uses /v1/rpc/:network proxy)
Identity site (identity-site/)      assetlinks.json for wallet app verification
```

API contract: [`specs/001-geckotap-mvp-app/contracts/api.md`](specs/001-geckotap-mvp-app/contracts/api.md) (kept locally).

## Security

- Worker secrets only: CoinGecko key and RPC URLs. Both APKs and the repository history were scanned for them: 0 findings.
- The phone never trusts the Worker blindly: it re-verifies recipient, merchant credit, reference, maximum debit and fee on the transaction before it asks the wallet to sign, and a second simulation runs on the phone.
- The merchant credit and the maximum debit are enforced on-chain by what the customer signs. Worst case on a price move is a failed transaction (about 0.000009 SOL), never an overcharge.
- Invoices are marked paid only after the Worker verifies the chain. A wallet signature or a client message is not proof.
- Release build: no diagnostic code paths, no cleartext HTTP, `allowBackup=false`.

## Built during the hackathon

The whole project was built during the hackathon window: first commit 7 Dec 2026, no earlier code. The Android app was scaffolded on 8 Dec 2026 with the official CLI (`npx solana-mobile@0.6.0 create`, template `kotlin-compose-minimal`, Seeker Connect 0.2.0). Everything after the scaffold (payment flows, invoice and verification logic, swap composition, Worker, UI) is original work.

## Status and limits

- Mainnet and Devnet both work. Invoices range from 0.01 to 1,000,000 USDC. An optional lower mainnet cap can be set with `MAX_MAINNET_AMOUNT_ATOMIC`; it is not set on the deployed Worker.
- Swap inputs: SOL, USDT, JUP, BONK. Output is always USDC.
- Not built: push notifications for paid invoices (optional in the plan), fiat pricing over NFC, a dApp Store listing.
