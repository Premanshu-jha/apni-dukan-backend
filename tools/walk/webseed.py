"""More of the sample world for the web page: ratings with tags, a brand, a holiday, an offer, a full Monday."""
from lib import *
W = json.load(open(f'{OUT}/world.json')); day = lambda n: (ist() + timedelta(days=n)).date()
boss = Api('admin').login('9000000001').admin_code(); own = {k: Api('partner').login(v['phone']) for k, v in W.items()}
tags = [['CLEAN', 'ON_TIME'], ['CLEAN'], ['CLEAN', 'SKILLED'], ['ON_TIME'], ['CLEAN', 'FRIENDLY'], []]
for i, t in enumerate(tags):
    c = Api('customer').login(f'91000001{i:02d}', f'Guest {i}', f'guest{i}@example.com')
    try:
        k = api_book(c, W, 'glow', ['Beard trim'], 0, 1); shift(k['bookingNo'], 2); code = db(f"SELECT start_code FROM appointments WHERE id='{k['id']}'")[0][0]
        own['glow']('POST', f"/salon/appointments/{k['id']}/start", {'code': code}); own['glow']('POST', f"/salon/appointments/{k['id']}/finish"); c('POST', f"/bookings/{k['id']}/rating", {'stars': 5 if i % 3 else 4, 'tags': t})
    except Exception as e: emit('SEEDNOTE', rating=str(e)[:300])
def tryit(name, f):
    try: emit('SEEDNOTE', **{name: str(f())[:160]})
    except Exception as e: emit('SEEDNOTE', **{name: 'FAILED ' + str(e)[:300]})
ver = lambda k: int(db(f"SELECT version FROM shops WHERE id='{W[k]['id']}'")[0][0])
b = boss('POST', '/admin/brands', {'name': 'Corner Cuts Group'}, ok=False); tryit('brand', lambda: boss('PUT', f"/admin/shops/{W['corner']['id']}/brand", {'version': ver('corner'), 'brandId': b['id']}))
tryit('level', lambda: boss('PUT', f"/admin/shops/{W['corner']['id']}/level", {'version': ver('corner'), 'level': 'CITY_BRAND'}))
tryit('holiday', lambda: own['glow']('POST', '/salon/closures', {'date': day(3).isoformat()}))
tryit('offer', lambda: own['glow']('POST', '/salon/offers', {'percentOff': 20, 'serviceIds': [W['glow']['services']['Haircut']], 'startsOn': day(1).isoformat(), 'endsOn': day(2).isoformat(), 'from': '10:00', 'until': '12:00'}))
mon = next(n for n in range(1, 8) if day(n).isoweekday() == 1)
c = Api('customer').login('9100000120', 'Early Bird', 'early@example.com')
for n in range(2): tryit(f'monday{n}', lambda: api_book(c, W, 'live', ['Haircut'], mon, 0)['startsAt'])
W['monday'] = {'date': day(mon).isoformat()}; json.dump(W, open(f'{OUT}/world.json', 'w'))
for _ in range(60):
    n = db("SELECT count(*) FROM public_photos")[0][0]
    if int(n) >= 21: break
    time.sleep(5)
emit('SEEDNOTE', public_photos=n, consents=db("SELECT side, version, count(*) FROM policy_consents GROUP BY 1, 2"))
