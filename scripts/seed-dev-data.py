#!/usr/bin/env python3
"""Fill a LOCAL dev stack (scripts/dev-up.sh) with a dozen published listings so the front end has
something to show. Local only: any base URL other than localhost or 127.0.0.1 is refused.

Usage: scripts/seed-dev-data.py [base-url]   (default http://localhost:8088)
Env:   DEV_SELLER_EMAIL (default dev-seller@example.test), DEV_SELLER_PASSWORD (a throwaway local value).

Each listing gets the photos from scripts/sample-photos/ (sources: docs/design/m6-04/photo-sources.md). The script
never deletes. It creates missing titles; a listing of the dev seller that still has no uploaded photo (seeded
before M6-04) gets its photos through the normal steps (take down, edit, publish again). Re-running is safe.
"""
import os
import sys
import urllib.parse

from sample_photos import Api, has_uploaded_photos, photos_by_title

BASE = (sys.argv[1] if len(sys.argv) > 1 else 'http://localhost:8088').rstrip('/')
EMAIL = os.environ.get('DEV_SELLER_EMAIL', 'dev-seller@example.test')
PASSWORD = os.environ.get('DEV_SELLER_PASSWORD', 'local-dev-seller-pass')
if urllib.parse.urlparse(BASE).hostname not in ('localhost', '127.0.0.1'):
    sys.exit('Refusing a non-local base URL: this seeder is for the local dev stack only.')

# (title, category, condition, price in dollars, suburb, description)
LISTINGS = [
    ('实木餐桌，六人位', 'furniture', 'GOOD', 220, 'Fitzroy', '橡木实木桌面，有几处轻微使用痕迹。可以拆开，放进轿车后备箱没问题。'),
    ('双人亚麻沙发', 'furniture', 'LIKE_NEW', 340, 'Brunswick', '米色亚麻布套，可拆洗。来自无烟家庭，几乎没怎么坐过。'),
    ('27 英寸显示器', 'electronics', 'GOOD', 120, 'Docklands', '2K 高清屏幕，支架可调节高度。附 HDMI 和 DisplayPort 线。'),
    ('无线降噪耳机', 'electronics', 'LIKE_NEW', 85, 'Carlton', '用了大约一年，降噪效果依然很好。新换了耳罩，附原装收纳盒。'),
    ('羊毛大衣，M 码', 'clothing', 'GOOD', 65, 'Collingwood', '炭灰色，内里完整。已干洗，冬天直接穿。'),
    ('真皮短靴，9 码', 'clothing', 'FAIR', 40, 'Northcote', '穿得比较舒服，去年换过鞋底，还能继续穿很久。'),
    ('企鹅经典文库一整排', 'books', 'GOOD', 55, 'Hawthorn', '共 22 本平装书，个别书脊有折痕，没有缺页。'),
    ('食谱五本套装', 'books', 'LIKE_NEW', 30, 'Prahran', '基本没怎么翻过，送人也合适。'),
    ('公路自行车，54 厘米车架', 'sports', 'GOOD', 380, 'Richmond', '铝合金车架，最近保养过，新换了外胎和把带。'),
    ('双人露营帐篷', 'sports', 'FAIR', 70, 'St Kilda', '用过三个季节，有一处接缝修补过。附地钉和收纳袋。'),
    ('陶土花盆八件套', 'home', 'GOOD', 25, 'Yarraville', '大小不一，适合阳台小花园，拿来就能用。'),
    ('实木儿童餐椅', 'kids', 'GOOD', 45, 'Thornbury', '高度可调，托盘可拆，擦一擦就干净。'),
]


api = Api(BASE)
PHOTOS = photos_by_title()
status, _ = api.call('/api/v1/auth/register', 'POST', {'displayName': '李薇', 'email': EMAIL, 'password': PASSWORD})
if status not in (200, 201, 409):
    sys.exit(f'Registration failed ({status}).')
api.login(EMAIL, PASSWORD)

status, mine = api.call('/api/v1/listings/mine?size=100')
if status != 200:
    sys.exit(f'Could not list the seller\'s own listings ({status}); stopping so nothing is created twice.')
existing = {item['title']: item for item in mine['items']}
created = updated = skipped = 0
for title, category, condition, dollars, suburb, text in LISTINGS:
    if title in existing:
        if has_uploaded_photos(existing[title]) or existing[title]['status'] not in ('AVAILABLE', 'DRAFT', 'OFFLINE'):
            skipped += 1
        else:
            api.replace_photos(existing[title], [api.upload(stem) for stem in PHOTOS[title]])
            updated += 1
        continue
    refs = [api.upload(stem) for stem in PHOTOS[title]]
    status, item = api.call('/api/v1/listings', 'POST', {
        'title': title, 'description': text, 'category': category, 'condition': condition,
        'priceCents': dollars * 100, 'suburb': suburb, 'imageRefs': refs})
    if status != 201:
        sys.exit(f'Creating "{title}" failed ({status}): {item}')
    status, _ = api.call(f"/api/v1/listings/{item['id']}/publish", 'POST', {'expectedContentVersion': item['contentVersion']})
    if status not in (200, 202):
        sys.exit(f'Publishing "{title}" failed ({status}).')
    created += 1
print(f'Dev listings: {created} created, {updated} given photos, {skipped} already done.')
