# jupiter-probe (T05)

Live, keyless, read-only check of the Jupiter swap APIs GeckoTap depends on. It never signs or broadcasts anything.

```
node tools/poc/jupiter-probe/probe.mjs --taker <PUBLIC_WALLET_ADDRESS> --out evidence/jupiter
node --test tools/poc/jupiter-probe/lib.test.mjs
```

The probe makes three calls, spaced about 2 s apart to stay under the keyless 0.5 RPS limit:

1. `GET /swap/v1/quote?swapMode=ExactOut`: primary route (ADR-009). Asks for exactly 5 USDC out, paid in SOL.
2. `POST /swap/v1/swap-instructions`: returns the raw instructions for that quote.
3. `GET /swap/v2/build`: fallback route (ExactIn). It uses the V1 `inAmount` as its input so the two outputs can be compared.

Output is written to `evidence/jupiter/t05-summary-<timestamp>.json`. It holds the HTTP status, latency, key amounts, a per-instruction summary (program, account count, signer count, writable count, data bytes), the response type schemas, and the result of each policy check:

- the raw instructions are present
- every instruction has the expected shape
- the compute budget instructions use only the ComputeBudget program
- address lookup tables are present
- there is exactly one signer, and it is the taker

The taker address is redacted in the output. Pass a public address only; never a key.
