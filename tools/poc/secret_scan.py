#!/usr/bin/env python3
"""T24 secret scan. Loads secret VALUES from local env files and searches for them (and generic
key patterns) in git-tracked files, untracked non-ignored files, evidence/, fixtures/, the debug APK,
and device logcat dump. Prints only file paths + counts, never the values."""
import os, re, subprocess, sys, zipfile, pathlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
os.chdir(ROOT)

def load_env(path):
    out = {}
    p = ROOT / path
    if not p.exists():
        return out
    for line in p.read_text().splitlines():
        line = line.strip()
        if not line or line.startswith('#') or '=' not in line:
            continue
        k, v = line.split('=', 1)
        v = v.strip().strip('"').strip("'")
        if len(v) >= 12:
            out[f'{path}:{k}'] = v
    return out

secrets = {}
secrets.update(load_env('worker/.dev.vars'))
secrets.update(load_env('android/poc-rpc.properties'))
# Derive the API-key part of RPC URLs (query param or last path segment) as separate needles.
derived = {}
for name, v in secrets.items():
    m = re.search(r'(api[-_]?key=|/)([A-Za-z0-9_\-]{20,})/?$', v)
    if m:
        derived[name + '#keypart'] = m.group(2)
secrets.update(derived)
# Booleans / plain public values are not secrets.
secrets = {k: v for k, v in secrets.items() if not re.fullmatch(r'[0-9,a-z]+', v)}

GENERIC = {
    'coingecko_key': re.compile(rb'CG-[A-Za-z0-9]{20,}'),
    'helius_url_key': re.compile(rb'helius-rpc\.com/\?api-key=[0-9a-f\-]{30,}'),
    'private_key_block': re.compile(rb'-----BEGIN [A-Z ]*PRIVATE KEY-----'),
    'solana_keypair_json': re.compile(rb'\[(?:\s*\d{1,3}\s*,){63}\s*\d{1,3}\s*\]'),
    'seed_phrase_hint': re.compile(rb'(?i)(mnemonic|seed phrase|secret recovery)\s*[:=]'),
}

def scan_bytes(label, data, findings):
    for name, v in secrets.items():
        n = data.count(v.encode())
        if n:
            findings.append((label, f'VALUE {name}', n))
    for name, rx in GENERIC.items():
        n = len(rx.findall(data))
        if n:
            findings.append((label, f'PATTERN {name}', n))

def git_files(args):
    r = subprocess.run(['git'] + args, capture_output=True, text=True)
    return [f for f in r.stdout.splitlines() if f]

sections = {}
tracked = git_files(['ls-files'])
untracked = git_files(['ls-files', '--others', '--exclude-standard'])
ignored_dirs = ['evidence', 'fixtures', 'specs']
SKIP = {'worker/.dev.vars', 'android/poc-rpc.properties'}

def scan_paths(title, paths):
    f = []
    for p in paths:
        if p in SKIP:
            continue
        pp = ROOT / p
        if pp.is_file() and pp.stat().st_size < 50_000_000:
            scan_bytes(p, pp.read_bytes(), f)
    sections[title] = (len(paths), f)

scan_paths('git tracked', tracked)
scan_paths('untracked (not ignored)', untracked)
extra = []
for d in ignored_dirs:
    for pp in (ROOT / d).rglob('*'):
        if pp.is_file():
            extra.append(str(pp.relative_to(ROOT)))
scan_paths('evidence/ fixtures/ specs/', extra)

for apk in sys.argv[1:]:
    f = []
    n = 0
    with zipfile.ZipFile(apk) as z:
        for info in z.infolist():
            n += 1
            scan_bytes(f'{os.path.basename(apk)}!{info.filename}', z.read(info), f)
    sections[f'APK {os.path.basename(apk)}'] = (n, f)

print(f'needles: {len(secrets)} secret values (names only): {sorted(secrets)}')
for title, (n, f) in sections.items():
    print(f'\n== {title}: {n} files, {len(f)} findings')
    for label, what, cnt in f:
        print(f'  {label}  {what}  x{cnt}')
