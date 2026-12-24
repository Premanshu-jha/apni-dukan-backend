"""Prints small copies of the screens (our own sample pages) into the log: name and base64."""
import base64, glob, os, sys
from PIL import Image
out = os.environ.get('OUT', 'out'); os.makedirs(out + '/s', exist_ok=True)
for f in sorted(glob.glob(out + '/*.jpg')):
    im = Image.open(f); w, h = im.size
    if h > 2600: im = im.crop((0, 0, w, 2600))
    t = f'{out}/s/{os.path.basename(f)}'; im.save(t, 'JPEG', quality=30, optimize=True); print('##IMG', os.path.basename(f), base64.b64encode(open(t, 'rb').read()).decode())
