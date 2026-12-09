#!/bin/zsh
# Runs the remaining C3/C4 mainnet simulations (read-only, nothing signed or sent).
set -e
cd "${0:A:h}/.."
set -a; . ./.dev.vars; set +a
S='node --disable-warning=ExperimentalWarning --experimental-strip-types scripts/simulate-swap.mjs --payer G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y --recipient 7RC8rc3AXNVZ45yyyPkoMTbQetBFfsZwNpoPDz8QUvN2'
summ='import sys,json;t=sys.stdin.read();i=t.index("{");j=t.rindex("}")+1;d=json.loads(t[i:j]);print(json.dumps({k:d.get(k) for k in ["inputMint","amountAtomic","quote","pre","preflight","policyError"]}));print([(p["pass"],p["computeUnitLimit"],p["sizeBytes"],p["err"],p["unitsConsumed"],p.get("merchantDeltaMatches"),p["logsTail"][-2:] if p["err"] else "") for p in d["passes"]])'
sleep 3; echo "== USDT 0.1"; eval $S --input USDT --amount 0.1 --memo geckotap-c3 | grep -v https:// | python3 -c "$summ"
sleep 3; echo "== T10 SOL 20 USDC (above balance)"; eval $S --input SOL --amount 20 | grep -v https:// | python3 -c "$summ"
sleep 3; echo "== T10 USDT 5 USDC (above token balance)"; eval $S --input USDT --amount 5 | grep -v https:// | python3 -c "$summ"
sleep 3; echo "== Merchant without USDC ATA (fresh random recipient)"; node --disable-warning=ExperimentalWarning --experimental-strip-types scripts/simulate-swap.mjs --payer G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y --recipient random --input SOL --amount 0.1 | grep -v https:// | python3 -c "$summ"
