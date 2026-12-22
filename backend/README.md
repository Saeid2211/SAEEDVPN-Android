# SAEED VPN — backend

این سرویس لینک‌های VPN عمومی را جمع‌آوری و از طریق sing-box/curl ارزیابی می‌کند، سپس pool را با ECDSA امضا می‌کند تا اپ اندروید فقط محتوای قابل‌اعتماد و تازه را بپذیرد.

## مراحل چرخه

1. جمع‌آوری از منابع تعریف‌شده در `kalan/config.py` و کش محلی.
2. پارس و اعتبارسنجی ساختاری لینک‌ها در `kalan/links.py`.
3. ساخت inbound محلی جداگانه برای هر کاندید و عبور درخواست‌های curl از پروکسی واقعی sing-box.
4. سنجش چند endpoint مستقل، loss/latency/jitter، سرعت و اطلاعات خروجی؛ اندازه‌گیری ناموفق یا لینک خراب امتیاز مثبت نمی‌گیرد.
5. ثبت داده‌ها در SQLite، کاهش امتیاز ناپایدارها و کنارگذاشتن سرورهای منقضی/قدیمی.
6. عدم انتشار pool جدید اگر تعداد بررسی واقعی یا سرورهای تازه واجدشرایط از حد تنظیم‌شده کمتر باشد.
7. ساخت فایل `pool.json` و امضای detached در `pool.sig` با ECDSA P-256.

## تست‌ها

از ریشه پروژه:

```sh
PYTHONPATH=backend python3 -m unittest discover -s backend/tests -v
```

تست‌های واحد orchestration، parser، DB، signing و publish guard را پوشش می‌دهند. `FakeChecker` جای sing-box و curl واقعی را می‌گیرد؛ بنابراین سبزشدن unittest به معنی تست زنده سرورهای عمومی نیست.

## اجرای محلی واقعی (Ubuntu/Debian)

```sh
sudo apt-get install -y python3-venv curl ca-certificates
python3 -m venv .venv
. .venv/bin/activate
pip install -r requirements.txt
# sing-box 1.13.14 باید جداگانه از منبع رسمی نصب و hash آن بررسی شود.
python -m kalan keys --config config.actions.json
python -m kalan once --config config.actions.json
```

کلید خصوصی در `backend/data/keys/private.pem` محرمانه است و نباید وارد Git یا ZIP عمومی شود. کلید عمومی با `python -m kalan pubkey --config config.actions.json` قابل استخراج است. برای اجرای مداوم، `python -m kalan run --config config.json` را پشت reverse proxy دارای TLS و با توکن‌های قوی اجرا کنید.

## امنیت API

- Admin بدون `admin_token` هیچ‌وقت مجاز نیست.
- `api_keys` برای محدودسازی API قابل استفاده است، اما قرار دادن یک کلید مشترک داخل APK عمومی امن نیست؛ کلید داخل اپ قابل استخراج است.
- آدرس‌های `/v1/pool` و فایل‌های ثابت باید فقط با HTTPS ارائه شوند.
- `X-Forwarded-For` فقط از IPهای دقیقاً موجود در `trusted_proxies` پذیرفته می‌شود؛ در reverse proxy خودتان مقدار را با توپولوژی واقعی منطبق کنید.

## محدودیت‌ها

تست سرورها از IP میزبان بک‌اند انجام می‌شود و وضعیت دسترسی از شبکه نهایی هر کاربر را تضمین نمی‌کند. منابع رایگان عمومی ممکن است ناپدید شوند، کیفیت یا حریم خصوصی نامعلومی داشته باشند و با سرعت مسدود شوند. multi-vantage فقط وقتی فعال است که peerها و quorum واقعی در پیکربندی تعریف و گزارش‌هایشان اعتبارسنجی شود؛ پیکربندی فعلی `peers=[]` و `quorum=1` دارد.

Security: source subscriptions and peer-vantage report URLs must use HTTPS; redirects to HTTP and over-limit responses are rejected. Admin access accepts only an `Authorization: Bearer ...` header; credentials in query strings are never accepted.
