"""Taps every visible control once on every screen it can reach, and notes what each one changed. A control after which nothing changed is a candidate."""
import sys, urllib.parse
from lib import *
world = json.load(open(f'{OUT}/world.json')); G = world['glow']; who = sys.argv[1]; T0 = time.time(); LIMIT = float(os.environ.get('CRAWL_MIN', '28')) * 60
SIDE = 'customer' if who == 'customer' else 'partner'
SKIP = re.compile(r'(^sign out|sign out everywhere|^delete my account|for good|^leave |yes, delete|^close glow|हिन्दी|తెలుగు|मराठी|தமிழ்|ಕನ್ನಡ)', re.I)
COLLECT = r'''(scope) => {
  const root = scope === 'dialog' ? [...document.querySelectorAll('[role=dialog],dialog[open]')].filter(d => d.getBoundingClientRect().height > 0).pop() : document.body
  if (!root) return []
  const seen = {}, out = []
  for (const e of root.querySelectorAll('button,a[href],input,select,textarea,summary,[role=button],[role=switch],[role=radio],[role=checkbox],[role=tab],[role=link]')) {
    const r = e.getBoundingClientRect(), s = getComputedStyle(e)
    let shown = r.width > 1 && r.height > 1 && s.visibility !== 'hidden', t = e
    if (!shown && !(e.matches('input') && e.labels?.length && e.labels[0].getBoundingClientRect().height > 1)) continue
    const role = e.getAttribute('role') || (e.tagName === 'INPUT' ? 'input-' + e.type : e.tagName.toLowerCase())
    const name = (e.getAttribute('aria-label') || e.labels?.[0]?.innerText || e.innerText || e.placeholder || e.title || '').trim().replace(/\s+/g, ' ').slice(0, 90)
    const k = role + '|' + name; seen[k] = (seen[k] || 0) + 1
    out.push({ role, name, nth: seen[k] - 1, href: e.getAttribute('href'), off: e.disabled || e.getAttribute('aria-disabled') === 'true', on: ['aria-pressed', 'aria-selected', 'aria-checked', 'aria-current'].some(a => e.getAttribute(a) && e.getAttribute(a) !== 'false') || e.checked === true,
      chrome: !!e.closest('nav[aria-label=Main],body > div > header, header'), w: r.width | 0, h: r.height | 0 })
    e.setAttribute('data-walk', k + '|' + (seen[k] - 1))
  }
  return out
}'''
STATE = r'''() => { const v = e => e.getBoundingClientRect().height > 0; return JSON.stringify([location.href, document.body.innerText, [...document.querySelectorAll('button,a,input,select,textarea,[role]')].filter(v).map(e => ['aria-pressed','aria-selected','aria-checked','aria-expanded','aria-current','aria-disabled','data-state','class'].map(a => e.getAttribute(a)).join() + e.value + e.checked + e.disabled), [...document.images].map(i => i.src.split('?')[0]), scrollY, [...document.querySelectorAll('*')].filter(e => e.scrollLeft || (e.scrollTop && e !== document.documentElement)).map(e => [e.scrollLeft | 0, e.scrollTop | 0]), (window.__calls || []).length]) }'''
STUBS = '''window.__calls = []; const n = (k) => (...a) => { window.__calls.push(k + JSON.stringify(a).slice(0, 200)); return Promise.resolve() }
Object.defineProperty(navigator, 'share', { value: n('share'), configurable: true }); Object.defineProperty(navigator, 'canShare', { value: () => true, configurable: true }); window.print = n('print'); HTMLInputElement.prototype.showPicker = n('picker'); window.open = (...a) => { window.__calls.push('open ' + a[0]); return null }'''
START = {'customer': ['/', '/bookings', '/profile', f"/salons/{G['id']}", f"/salons/{world['corner']['id']}", '/notifications', '/help', '/help/answers', '/help/chat', '/places', '/places/new', '/saved', '/featured', '/stopped-salons', '/profile/email', '/profile/phone', '/about', '/contact', '/terms', '/privacy'],
         'owner': ['/salon/day', '/salon/dashboard', '/salon/bookings', '/setup', '/more', '/notifications', '/help', '/help/chat', '/salon/walk-in', '/salon/time-off', '/salon/closures', '/salon/offers', '/salon/offers/new', '/salon/cards', '/salon/customers', '/salon/new-customers', '/salon/free-times', '/salon/ratings', '/salon/week', '/salon/loyalty', '/salon/own-line', '/salon/share', '/salon/info', '/subscription', '/subscription/plan', '/setup/services', '/setup/staff', f"/setup/staff/{G['staff'][0]}", '/setup/rules', '/setup/hours', '/setup/registration', '/setup/details', '/setup/photos', '/setup/address', '/setup/kind', '/setup/complete', '/team', '/profile/email', '/profile/phone', '/shop/handover', '/shop/close'],
         'staff': ['/salon/day', '/salon/bookings', '/more', '/notifications', '/salon/leave', '/salon/time-off', '/salon/info', '/salon/ratings', '/salon/share', '/salon/walk-in', '/help', '/setup', '/salon/dashboard']}[who]
norm = lambda u: re.sub(r'[0-9a-f]{8}-[0-9a-f-]{27}', '{id}', urllib.parse.urlparse(u).path)

def fixtures():
    me = Api('customer').login('9100000021', 'Nisha Verma', 'nisha@example.com'); other = Api('customer').login('9100000022', 'Om Prakash', 'om@example.com')
    own = Api('partner').login('9000000011'); ids = []
    try:
        k = api_book(me, world, 'glow', ['Beard trim'], 0, 1); shift(k['bookingNo'], 3); code = db(f"SELECT start_code FROM appointments WHERE id='{k['id']}'")[0][0]
        own('POST', f"/salon/appointments/{k['id']}/start", {'code': code}); own('POST', f"/salon/appointments/{k['id']}/finish"); visit = k
    except Exception as e: emit('SEEDNOTE', visit=str(e)[:300])
    for a, d, n, sv in ((me, 1, 6, ['Haircut']), (me, 0, 9, ['Haircut', 'Beard trim']), (other, 0, 4, ['Head massage']), (other, 2, 2, ['Facial'])):
        try: ids.append(api_book(a, world, 'glow', sv, d, n))
        except Exception as e: emit('SEEDNOTE', book=str(e)[:200])
    try: ids.append(visit)
    except NameError: pass
    return me, own, ids
with sync_playwright() as p:
    b = browser(p); me, own, ids = fixtures()
    if who == 'staff':
        s = db(f"SELECT version FROM salon_staff WHERE id='{G['staff'][0]}'"); st = Api('partner').login('9000000012', 'Asha', 'asha@example.com'); r = own('PUT', f"/salon/staff/{G['staff'][0]}/login", {'phone': '9000000012'}, ok=False); emit('SEEDNOTE', login=str(r)[:300])
        inv = st('GET', '/me/invites', ok=False); emit('SEEDNOTE', invites=str(inv)[:300])
        for i in (inv if isinstance(inv, list) else inv.get('items', []) if isinstance(inv, dict) else []): st('POST', f"/me/invites/{i['id']}/accept", ok=False)
        st.again(); session = st
    else: session = me if who == 'customer' else own
    w = Walker(b, SIDE, who, session); w.ctx.add_init_script(STUBS); w.page.on('dialog', lambda d: d.dismiss()); pg = w.page; pg.set_default_timeout(3500)
    choosers = []; pg.on('filechooser', lambda f: choosers.append(1)); pg.on('download', lambda d: choosers.append(1))
    w.go('/')
    if SIDE == 'customer' and pg.get_by_role('button', name='Allow location').count(): w.tap('Allow location'); w.settle(700)
    queue = START + ([f"/bookings/{k['id']}" for k in ids[:2] + ids[-1:]] + [f"/salons/{G['id']}/book"] if who == 'customer' else []); done, tapped, chrome = set(), 0, set(); dead = []
    def load(path):
        try: pg.goto(w.base + path, wait_until='domcontentloaded')
        except Exception: pass
        try: pg.wait_for_load_state('networkidle', timeout=2500)
        except Exception: pass
        pg.wait_for_timeout(350)
    def press(k):
        loc = pg.locator(f'[data-walk={json.dumps(k, ensure_ascii=False)}]').first
        try: loc.scroll_into_view_if_needed(timeout=1500); loc.click(timeout=2500)
        except Exception as e:
            t = str(e); why = re.search(r'(<[^\n]{0,160}intercepts pointer events)', t); return why[1] if why else t[:160]
        return None
    def judge(path, trail, c):
        """Tap one control on the screen as it is; say what changed."""
        global tapped
        k = f"{c['role']}|{c['name']}|{c['nth']}"; loc = pg.locator(f'[data-walk={json.dumps(k, ensure_ascii=False)}]').first
        try: loc.scroll_into_view_if_needed(timeout=1200)
        except Exception: pass
        pg.wait_for_timeout(80); a = pg.evaluate(STATE); n0, f0 = len(w.net), len(choosers); err = press(k); pg.wait_for_timeout(450); tapped += 1
        if err: emit('BLOCKED', path=path, trail=trail, control=k, why=err); return None, False
        z = pg.evaluate(STATE); calls = [f"{x['m']} {x['p']} {x['s']}" for x in w.net[n0:] if x['m'] != 'GET' or x['s'] >= 400]
        if z == a and not calls and len(choosers) == f0:
            pg.wait_for_timeout(900); z = pg.evaluate(STATE)
            if z == a and len(choosers) == f0: emit('DEAD', path=path, trail=trail, control=k, already=c['on'], text=w.text()[:160]); dead.append((path, k))
        u = pg.url.replace(w.base, ''); A, Z = json.loads(a), json.loads(z); new = [x for x in Z[1].split('\n') if x.strip() and x not in A[1].split('\n')][:8]
        emit('TAP', path=norm(path), trail=trail, control=k, to=norm(u) if u != A[0].replace(w.base, '') else '', calls=calls[:4], new=' / '.join(new)[:260], bridge=pg.evaluate('(window.__calls || []).slice(-1)') if len(json.dumps(Z)) and Z[-1] != A[-1] else [])
        dlg = pg.evaluate("[...document.querySelectorAll('[role=dialog],dialog[open]')].filter(d => d.getBoundingClientRect().height > 0).length"); return u, dlg > 0
    while queue and time.time() - T0 < LIMIT:
        path = queue.pop(0); key = norm(path)
        if key in done: continue
        done.add(key); load(path); real = pg.url.replace(w.base, '')
        if norm(real) != key: emit('REDIRECT', path=key, to=norm(real)); done.add(norm(real)) if norm(real) not in [norm(x) for x in queue] else None
        w.shot('crawl' + re.sub(r'\W+', '-', key)[:40], full=True); cs = pg.evaluate(COLLECT, 'page'); emit('PAGE', path=key, controls=len(cs))
        for c in cs:
            if time.time() - T0 > LIMIT: break
            k = f"{c['role']}|{c['name']}|{c['nth']}"
            if SKIP.search(c['name']) or c['off'] or c['role'] in ('input-text', 'input-tel', 'input-email', 'input-search', 'input-date', 'input-time', 'input-number', 'textarea', 'select', 'input-file'):
                if c['off']: emit('OFF', path=key, control=k)
                continue
            if c['href'] and re.match(r'(https?:|tel:|mailto:|whatsapp:|intent:)', c['href']): emit('LINK', path=key, name=c['name'], href=c['href'][:200]); continue
            if c['chrome']:
                if k in chrome: continue
                chrome.add(k)
            load(path); now = pg.evaluate(COLLECT, 'page'); keys = [f"{x['role']}|{x['name']}|{x['nth']}" for x in now]
            if k not in keys:
                near = [x for x in now if x['role'] == c['role'] and x['name'][:16] == c['name'][:16] and x['nth'] == c['nth']]
                if not near: emit('GONE', path=key, control=k); continue
                c = near[0]; k = f"{c['role']}|{c['name']}|{c['nth']}"
            u, dlg = judge(path, [], c)
            if u and norm(u) not in done and norm(u) not in [norm(q) for q in queue]: queue.append(u)
            if dlg:
                inner = pg.evaluate(COLLECT, 'dialog'); w.shot('dialog-' + re.sub(r'\W+', '-', c['name'])[:30]) if (key, c['name']) not in done else None; done.add((key, c['name']))
                for d in inner[:14]:
                    if d['off'] or SKIP.search(d['name']) or d['role'].startswith('input-') and d['role'] not in ('input-checkbox', 'input-radio') or d['role'] in ('textarea', 'select') or (d['href'] and re.match(r'(https?:|tel:|mailto:)', d['href'])): continue
                    if time.time() - T0 > LIMIT: break
                    load(path); pg.evaluate(COLLECT, 'page')
                    if press(k): break
                    pg.wait_for_timeout(450); pg.evaluate(COLLECT, 'dialog'); u2, _ = judge(path, [c['name']], d)
                    if u2 and norm(u2) not in done and norm(u2) not in [norm(q) for q in queue]: queue.append(u2)
    emit('CRAWL', who=who, screens=[d for d in done if isinstance(d, str)], tapped=tapped, dead=len(dead), left=[norm(q) for q in queue], minutes=round((time.time() - T0) / 60)); b.close()
