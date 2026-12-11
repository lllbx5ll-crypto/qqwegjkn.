"""Bundle only the public, versioned static UI from the production HTTPS origin."""
import pathlib,re,urllib.request,urllib.parse,concurrent.futures,sys
import cairosvg
base='https://nexbots.pages.dev'
root=pathlib.Path('app/src/main/assets/site-shell');root.mkdir(parents=True,exist_ok=True)
def fetch(path):
    assert re.fullmatch(r'(/[A-Za-z0-9_./-]+)?',path) and '..' not in path
    with urllib.request.urlopen(urllib.request.Request(base+(path or '/'),headers={'User-Agent':'NEXBOTS-Android-build'}),timeout=35) as r:
        assert urllib.parse.urlparse(r.geturl()).netloc=='nexbots.pages.dev'
        data=r.read(18*1024*1024)
    target=root/(path.lstrip('/') or 'index.html');target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(data)
    return data
html=fetch('').decode()
assert '<script' in html and '/assets/' in html,'Production shell unavailable'
static=['/nexbots-flat.svg','/nexbots-logo.png','/nexbots-logo.webp','/gold-wordmark.svg','/gold-chat-ribbons.svg','/gold-voice-stage.svg','/gold-voice-wordmark.svg','/gold-arena-controller.svg','/gold-arena-categories.svg','/gold-profile-cover.svg','/arena-covers.webp','/manifest.webmanifest','/offline.html']
def discover(s):
    return {'/assets/'+m for m in re.findall(r'(?:/assets/|assets/|\./)([A-Za-z0-9_.-]+\.(?:js|mjs|css|woff2?|png|webp|svg|json))',s)}
todo=discover(html);seen=set()
while todo-seen:
    batch=sorted(todo-seen)
    assert len(seen)+len(batch)<500
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
        for path,data in zip(batch,pool.map(fetch,batch)):
            seen.add(path)
            if path.endswith(('.js','.css','.mjs')):todo|=discover(data.decode(errors='ignore'))
for p in static:
    try:fetch(p)
    except Exception:
        if p=='/nexbots-flat.svg':raise
logo=(root/'nexbots-flat.svg').read_bytes()
for density,size in [('mdpi',48),('hdpi',72),('xhdpi',96),('xxhdpi',144),('xxxhdpi',192)]:
    folder=pathlib.Path('app/src/main/res/mipmap-'+density);folder.mkdir(exist_ok=True)
    for name in ['ic_launcher.png','ic_launcher_round.png']:
        cairosvg.svg2png(bytestring=logo,write_to=str(folder/name),output_width=size,output_height=size)
# Fail rather than ship a legacy or incomplete shell.
assert any(p.endswith('.js') for p in seen)
assert any(p.endswith('.css') for p in seen)
assert b'help-tickets' in b''.join(p.read_bytes() for p in root.rglob('*.js')), 'Production help UI not deployed yet'
assert b'/report-problem' in b''.join(p.read_bytes() for p in root.rglob('*.js')), 'Support UI unavailable'
assert b'nx-channel-verify-entry' in b''.join(p.read_bytes() for p in root.rglob('*.js')), 'Build 18 channel verification UI not deployed yet'
assert b'nx-update-premium' in b''.join(p.read_bytes() for p in root.rglob('*.js')), 'Mandatory update UI not deployed yet'
assert b'#090a09' in (root/'offline.html').read_bytes().lower(), 'Legacy offline fallback'
print('Bundled',len(seen),'versioned UI assets; new app icon rendered.')
