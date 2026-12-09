# Export the chosen GeckoTap icon (V1) to Android launcher assets and web favicons.
import os, sys
from PIL import Image, ImageDraw

SRC = sys.argv[1]
ROOT = '/Volumes/DATA/StudioProjects/geckotap'
RES = f'{ROOT}/android/app/src/main/res'
WEB = f'{ROOT}/identity-site/public'
os.makedirs(f'{ROOT}/design', exist_ok=True)

img = Image.open(SRC).convert('RGB')
bg = img.getpixel((8, 8))
print('background', '#%02X%02X%02X' % bg)
img.save(f'{ROOT}/design/geckotap-icon-1024.png')

# Adaptive icon: 108dp layer, only the central 72dp is visible (and may be masked to a circle).
# Shrink the artwork to 78% on a solid background canvas so the gecko stays inside the circle mask.
for d, px in {'mdpi': 108, 'hdpi': 162, 'xhdpi': 216, 'xxhdpi': 324, 'xxxhdpi': 432}.items():
    os.makedirs(f'{RES}/drawable-{d}', exist_ok=True)
    canvas = Image.new('RGB', (px, px), bg)
    inner = round(px * 0.78)
    canvas.paste(img.resize((inner, inner), Image.LANCZOS), ((px - inner) // 2, (px - inner) // 2))
    canvas.save(f'{RES}/drawable-{d}/ic_launcher_fg.png')

# Legacy (pre-26) mipmaps: square and round.
def rounded(im, r):
    m = Image.new('L', im.size, 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, im.size[0] - 1, im.size[1] - 1], r, fill=255)
    out = Image.new('RGBA', im.size, (0, 0, 0, 0)); out.paste(im, (0, 0), m); return out
for d, px in {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}.items():
    sm = img.resize((px, px), Image.LANCZOS)
    for f in ('ic_launcher.webp', 'ic_launcher_round.webp'):
        p = f'{RES}/mipmap-{d}/{f}'
        if os.path.exists(p): os.remove(p)
    rounded(sm, px // 5).save(f'{RES}/mipmap-{d}/ic_launcher.png')
    m = Image.new('L', sm.size, 0); ImageDraw.Draw(m).ellipse([0, 0, px - 1, px - 1], fill=255)
    r = Image.new('RGBA', sm.size, (0, 0, 0, 0)); r.paste(sm, (0, 0), m); r.save(f'{RES}/mipmap-{d}/ic_launcher_round.png')

# Web: favicon.png (used by Phantom via DappIdentity), apple-touch, ico, og image base.
img.resize((512, 512), Image.LANCZOS).save(f'{WEB}/favicon.png')
img.resize((180, 180), Image.LANCZOS).save(f'{WEB}/apple-touch-icon.png')
img.resize((192, 192), Image.LANCZOS).save(f'{WEB}/icon-192.png')
img.save(f'{WEB}/favicon.ico', sizes=[(16, 16), (32, 32), (48, 48)])
# Play-store style 512 hi-res
img.resize((512, 512), Image.LANCZOS).save(f'{ROOT}/design/geckotap-icon-512.png')
with open(f'{RES}/values/ic_launcher_background.xml', 'w') as fh:
    fh.write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_bg">#%02X%02X%02X</color>\n</resources>\n' % bg)
print('done')
