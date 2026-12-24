"""Makes a small sample world through the real API. Sample names and numbers only."""
import io, json, random, sys, uuid
from PIL import Image, ImageDraw
from lib import *

def photo(words, seed):
    r = random.Random(seed); im = Image.new('RGB', (1280, 960), tuple(r.randint(60, 200) for _ in range(3))); d = ImageDraw.Draw(im)
    for _ in range(60): x, y = r.randint(0, 1200), r.randint(0, 900); d.rectangle([x, y, x + r.randint(20, 260), y + r.randint(20, 200)], fill=tuple(r.randint(30, 230) for _ in range(3)))
    d.rectangle([80, 400, 1200, 560], fill='white'); d.text((110, 430), words, fill='black', font_size=80); b = io.BytesIO(); im.save(b, 'JPEG', quality=85); return b.getvalue()

def video_row(shop, user):
    f = str(uuid.uuid4()); db(f"INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, uploaded_by, created_at) VALUES ('{f}','{shop}','SHOP_VIDEO','sample/{f}.mp4','video/mp4',10,'{f.replace('-','')*2}','{user}',now()); UPDATE shops SET shop_video_file_id='{f}', version=version+1 WHERE id='{shop}'")

DAY = ist().isoweekday()
def salon(phone, owner, name, cat, level, area, lat, lng, services, staff, closed_today=False):
    a = Api('partner').login(phone, owner, f'{phone}@example.com')
    s = a('POST', '/shops', {'name': name, 'ownerName': owner, 'addressLine': 'Shop 12, First Floor, Main Road', 'area': area, 'city': 'Hyderabad', 'pincode': '500084', 'latitude': lat, 'longitude': lng, 'type': 'SALON', 'category': cat, 'staffCount': 'FROM_1_TO_2', 'level': level}, ok=False)
    if 'id' not in s:
        emit('SEEDNOTE', create=str(s)[:400]); s = a('POST', '/shops', {'name': name, 'ownerName': owner, 'addressLine': 'Shop 12, First Floor, Main Road', 'area': area, 'city': 'Hyderabad', 'pincode': '500084', 'latitude': lat, 'longitude': lng, 'type': 'SALON'})
    a.again()
    o = a.upload('OWNER_PHOTO', photo(owner, phone)); front = a.upload('SHOP_PHOTO', photo(name, phone + 'f')); ins = [a.upload('SHOP_PHOTO', photo(f'Inside {i}', phone + str(i))) for i in range(1, 5)]
    s = a('GET', '/shops/me'); a('PUT', '/shops/me/photos', {'version': s['version'], 'ownerPhotoFileId': o, 'shopPhotoFileId': front, 'insidePhotoFileIds': ins, 'fromCamera': [o, front] + ins})
    video_row(s['id'], a.user['id'])
    a('POST', '/salon/services/batch', {'services': [dict(zip(('name', 'durationMinutes', 'pricePaise', 'priceIsFrom', 'icon', 'returnAfterDays'), x + (21,))) | {'priceChecked': True} for x in services]})
    days = [{'weekday': d, 'open': '08:00', 'close': '23:00'} for d in range(1, 8) if not (closed_today and d == DAY)]
    h = a('GET', '/salon/hours', ok=False); a('PUT', '/salon/hours', {'version': (h or {}).get('version') if isinstance(h, dict) else None, 'days': days})
    sv = a('GET', '/salon/services'); sv = sv['items'] if isinstance(sv, dict) and 'items' in sv else sv.get('services') if isinstance(sv, dict) else sv
    ids = []
    for n, (who, ph, which) in enumerate(staff):
        st = a('POST', '/salon/staff', {'name': who, **({'phone': ph} if ph else {})}); sid = st['id']
        st = a('PUT', f'/salon/staff/{sid}/services', {'version': st['version'], 'serviceIds': [x['id'] for x in sv if which is None or x['name'] in which]})
        a('PUT', f'/salon/staff/{sid}/hours', {'version': st['version'], 'hours': [{'weekday': d['weekday'], 'start': '08:00', 'end': '23:00'} for d in days]}); ids.append(sid)
    s = a('GET', '/shops/me'); a('POST', '/shops/me/submit', {'version': s['version']})
    return {'phone': phone, 'id': s['id'], 'name': name, 'staff': ids, 'services': {x['name']: x['id'] for x in sv}, 'api': a}

A = [('Haircut', 30, 20000, False, 'HAIRCUT'), ('Beard trim', 15, 10000, False, 'BEARD'), ('Hair colour', 90, 150000, True, 'HAIR_COLOUR'), ('Facial', 60, 80000, False, 'FACIAL'), ('Head massage', 20, 15000, False, 'HEAD_MASSAGE'),
     ('Bridal make-up with hair styling and saree draping', 180, 1250000, True, 'BRIDAL')]
def icons(rows): return rows
if __name__ == '__main__':
    boss = Api('admin'); boss.side = 'partner'; boss.login('9000000001', 'Super Admin', 'admin@example.com')
    db("UPDATE users SET admin_role='SUPER_ADMIN', admin=true WHERE phone='9000000001'"); boss = Api('admin').login('9000000001').admin_code()
    W = {}
    W['glow'] = salon('9000000011', 'Meena Rao', 'Glow Unisex Salon', 'UNISEX_SALON', 'PREMIUM', 'Kondapur', 17.4660, 78.3650, icons(A), [('Asha', '9000000012', None), ('Imran', None, ['Haircut', 'Beard trim', 'Head massage'])])
    W['corner'] = salon('9000000021', 'Raju Das', 'Corner Cuts', 'MENS_SALON', 'NEIGHBOURHOOD', 'Kondapur', 17.4680, 78.3660, icons(A[:2]), [('Raju', None, None)])
    W['closed'] = salon('9000000031', 'Lata Iyer', 'Lata Beauty Parlour', 'BEAUTY_PARLOUR', 'NEIGHBOURHOOD', 'Kothaguda', 17.4700, 78.3680, icons([A[3], A[5]]), [('Lata', None, None)], closed_today=True)
    W['full'] = salon('9000000041', 'Vikas Jain', 'Vikas Hair Studio', 'MENS_SALON', 'NEIGHBOURHOOD', 'Kondapur', 17.4620, 78.3620, icons(A[:2]), [('Vikas', None, None)])
    for k, s in W.items():
        v = db(f"SELECT version FROM shops WHERE id='{s['id']}'")[0][0]; boss('POST', f"/admin/shops/{s['id']}/approve", {'version': int(v), 'sameOwner': True})
    now = ist().replace(second=0, microsecond=0) + timedelta(minutes=2); end = ist().replace(hour=23, minute=0, second=0, microsecond=0)
    if now < end:
        r = W['full']['api']('POST', f"/salon/staff/{W['full']['staff'][0]}/blocks", {'type': 'LEAVE', 'startAt': now.isoformat(), 'endAt': end.isoformat()}, ok=False); emit('SEEDNOTE', block=str(r)[:300])
    json.dump({k: {x: y for x, y in v.items() if x != 'api'} for k, v in W.items()}, open(f'{OUT}/world.json', 'w')); emit('WORLD', **{k: v['id'] for k, v in W.items()})
