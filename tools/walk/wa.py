"""The thank-you's link: what would be sent (written down by the stand-in, nothing goes out), and what the app does with it."""
from lib import *
world = json.load(open(f'{OUT}/world.json')); G, C = world['glow'], world['corner']; code = {k: db(f"SELECT link_code, shop_code FROM shops WHERE id='{world[k]['id']}'")[0] for k in ('glow', 'corner', 'closed')}
def sent(): return [json.loads(l) for l in open(OUT + '/wa.jsonl')] if os.path.exists(OUT + '/wa.jsonl') else []
def wait(n, s=100):
    t = time.time()
    while len(sent()) < n and time.time() - t < s: time.sleep(2)
    return sent()
def values(x): return [(k, v.get('value')) for t in x['payload']['template']['to_and_components'] for k, v in t['components'].items()]
with sync_playwright() as p:
    b = browser(p); meena = Api('partner').login('9000000011'); o = Walker(b, 'partner', 'Meena', meena); pg = o.page; emit('NOTE', codes=code)
    with step('a walk-in who says yes', o):
        o.go('/salon/walk-in'); pg.get_by_label(re.compile('^Beard trim')).first.check(); o.settle(700); pg.get_by_role('button', name=re.compile('Imran')).first.click(); o.fill("Customer's mobile number (optional)", '9300000001'); o.settle(1200); t = pg.get_by_role('checkbox', name=re.compile('18 or older')); emit('NOTE', tick=t.count(), words=[l for l in o.text().split('\n') if 'WhatsApp' in l]); o.shot('wa-form', full=True); t.first.check(); x = pg.get_by_role('button', name=re.compile('See the message|see', re.I)); emit('CONTROLS', step='wa', controls=o.controls()[-9:])
        if x.count(): x.first.click(); o.settle(500); o.shot('wa-preview', full=True); emit('NOTE', preview=[l for l in o.text().split('\n') if 'clozest.in/' in l or 'Thank you for' in l]); c = pg.get_by_role('dialog').get_by_role('button', name=re.compile('Close|Back')); c.last.click() if c.count() else None; o.settle(400)
        o.tap(re.compile('^Start now with Imran')); o.settle(900); o.go('/salon/day'); pg.get_by_text('Walk-in customer').first.click(); o.settle(); o.tap('Done early'); pg.get_by_role('dialog').get_by_role('button', name=re.compile('Done early')).last.click(); o.settle(600); s = wait(1); emit('WA', got=len(s), values=[values(x) for x in s], raw=json.dumps(s[0])[:900] if s else None); assert s and any(code['glow'][0] in str(v[1]) for v in values(s[0])) and not any(str(code['glow'][1]) in str(v[1]) for v in values(s[0]))
    emit('NOTE', mode=MODE, words_kept=db("SELECT DISTINCT wa_words, whatsapp_ok FROM walk_in_contacts"))
    if MODE == 'server-first': summary(); b.close(); raise SystemExit
    with step('a salon whose code has no letter', o):
        db(f"UPDATE shops SET link_code='2345678' WHERE id='{C['id']}'"); raju = Api('partner').login('9000000021'); r = raju('POST', '/salon/walk-ins', {'serviceIds': [C['services']['Haircut']], 'staffId': C['staff'][0], 'name': None, 'expectedPricePaise': None, 'phone': '9300000002', 'whatsappOk': True, 'waWords': '2026-12-25'}, headers={'Idempotency-Key': str(uuid.uuid4())}, ok=False); emit('NOTE', new_words=str(r)[:160]); raju('POST', f"/salon/appointments/{r['id']}/finish"); s = wait(2); emit('WA', got=len(s), values=values(s[-1])); assert str(code['corner'][1]) in str(values(s[-1])) and '2345678' not in str(values(s[-1]))
    with step('no yes, nothing asked', o): r = meena('POST', '/salon/walk-ins', {'serviceIds': [G['services']['Haircut']], 'staffId': G['staff'][0], 'name': None, 'expectedPricePaise': None, 'phone': '9300000003'}, headers={'Idempotency-Key': str(uuid.uuid4())}); meena('POST', f"/salon/appointments/{r['id']}/finish"); time.sleep(70); emit('NOTE', still=len(sent())); assert len(sent()) == 2
    me = Api('customer').login('9100000261', 'Link Person', 'link@example.com')
    def kept(w, raw): w.go('/profile'); w.page.evaluate("c => localStorage.setItem('ad.fromSalon', JSON.stringify({ code: c, until: Date.now() + 600000 }))", raw); w.go('/'); w.settle(1200); w.shot('from-' + re.sub(r'\W+', '-', raw)[:12]); r = (w.page.url.replace(w.base, ''), [l for l in w.text().split('\n') if "couldn't find" in l], w.page.evaluate("localStorage.getItem('ad.fromSalon')")); emit('FROM', code=raw, at=r[0], says=r[1], kept=r[2]); return r
    with step('the app with the link\'s code', o):
        w = Walker(b, 'customer', 'Link', me); assert G['id'] in kept(w, code['glow'][0])[0]; assert G['id'] in kept(w, str(code['glow'][1]))[0]
        for junk in ('zzzzzz2', '99999', '2345678', 'ABC', '1000', "'><b>x", '../../x', '87V5VIG'): r = kept(w, junk); assert '/salons/' not in r[0], junk
    with step('the server with junk', o):
        for q in (code['glow'][0], code['glow'][0].upper(), code['glow'][1], 'zzzzzz2', '2345678', '0', 'abc', '%27', 'a' * 60): r = me('GET', f'/salons/by-code/{q}', ok=False); emit('BYCODE', code=str(q)[:20], answer=str(r)[:140])
    with step('signed out: kept through sign-in', o):
        w = Walker(b, 'customer', 'NewOne'); w.go('/'); w.tap('English'); w.page.evaluate("c => localStorage.setItem('ad.fromSalon', JSON.stringify({ code: c, until: Date.now() + 600000 }))", code['glow'][0]); w.go('/signin'); relax(); w.fill('Mobile number', '9100000262'); w.tap('Send code'); w.page.get_by_label('Code').fill(code_for('9100000262')); w.settle(900); w.page.get_by_role('checkbox', name='I am 18 or older').check(); w.tap('Agree and continue'); w.fill('Your name', 'Nina Link'); w.tap('Done'); w.settle(1500); w.shot('from-after-sign-up'); emit('FROM', after_sign_up=w.page.url.replace(w.base, '')); assert G['id'] in w.page.url
    summary(); b.close()
