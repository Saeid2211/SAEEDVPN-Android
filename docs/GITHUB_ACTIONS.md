# راه‌اندازی GitHub Actions برای SAEED VPN

این پروژه با GitHub Actions می‌تواند pool عمومی را به‌روزرسانی کند و در صورت تنظیم همه اسرار لازم، APK امضاشده بسازد. **ZIP فعلی به حساب GitHub یا کلیدهای ناشر متصل نیست.**

## ۱. مخزن و کلید امضای استخر

1. یک مخزن GitHub عمومی بسازید و سورس کامل همین نسخه را در شاخه `main` قرار دهید.
2. در محیط Python بک‌اند را نصب کنید:

   ```sh
   cd backend
   python3 -m venv .venv
   . .venv/bin/activate
   pip install -r requirements.txt
   python -m kalan keys --config config.actions.json
   ```

3. فایل `backend/data/keys/private.pem` کلید محرمانه است؛ آن را commit، در چت یا در ZIP عمومی قرار ندهید. یک نسخه پشتیبان رمزگذاری‌شده و آفلاین نگه دارید.
4. محتوای کلید خصوصی را به GitHub Repository Secret با نام `KALAN_SIGNING_KEY` اضافه کنید. کلید عمومی از `backend/data/keys/public.b64` لازم است.
5. در Settings → Pages، منبع انتشار را روی **GitHub Actions** بگذارید.

## ۲. اتصال اپ به بک‌اند و متناظر سورس

از ریشه مخزن اجرا کنید:

```sh
python tools/configure_app.py \
  --pages-url https://OWNER.github.io/REPO \
  --github OWNER/REPO \
  --public-key-file backend/data/keys/public.b64 \
  --source-url https://github.com/OWNER/REPO
```

- برای مخزن ویژه `OWNER.github.io`، آدرس Pages معمولاً `https://OWNER.github.io` است و قسمت `/REPO` را حذف کنید.
- دستور فوق `backend.json` و URL سورس در `NOTICE.txt` را می‌نویسد؛ تغییرات را commit کنید و سپس اپ را بسازید.
- کلید API مشترک را داخل APK عمومی قرار ندهید؛ هر کلید ثابت داخل اپ قابل استخراج است. برای این چیدمان از pool عمومی امضاشده روی Pages استفاده می‌شود.
- در صورت تغییر کلید امضا، کلید عمومی جدید باید با سازوکار چرخش کلید مورد اعتماد اپ‌های نصب‌شده شود یا اپ جدید با کلید جدید منتشر شود. کلید خصوصی قبلی را بدون برنامه مهاجرت حذف نکنید.

## ۳. اجرای بک‌اند

Workflow با نام **SAEED VPN backend** هر ۳۰ دقیقه زمان‌بندی شده و اجرای دستی هم دارد. پیش از اتکا به آن، اولین `workflow_dispatch` را اجرا و log هر مرحله را بررسی کنید.

مراحل اصلی:

1. نصب Python، curl و sing-box نسخه `1.13.14`.
2. بازیابی SQLite از cache آخرین اجرا.
3. خواندن `KALAN_SIGNING_KEY` از GitHub Secrets.
4. جمع‌آوری لینک‌ها و اجرای checker واقعی sing-box/curl.
5. عدم انتشار اگر حداقل ۶ نتیجه تست واقعی یا حداقل ۶ سرور تازه واجدشرایط وجود نداشته باشد؛ pool امضاشده قبلی دست‌نخورده می‌ماند.
6. بررسی امضا، تاریخ تولید، expiry، freshness و حداقل سرور پیش از deploy.
7. انتشار Pages و mirror شاخه `mirror`.

> توجه: دسترسی عمومی سرورها از دیتاسنتر GitHub نماینده شبکه همه کاربران نیست. Actions ممکن است تأخیر داشته باشد و استفاده از GitHub-hosted runner برای تست proxyهای عمومی باید با شرایط استفاده GitHub سازگار باشد. برای سرویس تجاری/قابل اتکا، یک میزبان کنترل‌شده با منابع و IP پایدار مناسب‌تر است.

## ۴. CI اندروید

Workflow **CI** تست‌های بک‌اند و `:app:assembleDebug` را اجرا می‌کند. بیلد بر مبنای AGP 8.9.1 (حداقل نسخه پشتیبان API 36) و Gradle 8.11.1 است؛ SHA-256 رسمی Gradle در Wrapper ثابت شده و Kotlin 2.3.21 با Compose Compiler Plugin هم‌نسخه استفاده می‌شود. بسته محلی به Android SDK یا دسترسی شبکه ساخت مجهز نیست؛ بنابراین CI اولین تأیید معتبر کامپایل Kotlin و resolve شدن وابستگی‌هاست. تا وقتی workflow سبز نشده، APK قابل انتشار ادعا نمی‌شود.

## ۵. امضای APK Release

یک keystore مختص برنامه بسازید و آن را در GitHub Actions Secrets ثبت کنید:

- `KALAN_KEYSTORE_B64`: خروجی base64 فایل JKS/PKCS12؛
- `KALAN_KEYSTORE_PASSWORD`؛
- `KALAN_KEY_ALIAS`؛
- `KALAN_KEY_PASSWORD`.

Keystore و passwordها را هرگز commit نکنید. از keystore نسخه‌های منتشرشده بکاپ امن نگه دارید؛ با گم‌شدن آن، انتشار update با همان شناسه برنامه ممکن است ناممکن شود.

پس از سبزشدن CI و release preflight، تگ نسخه بسازید:

```sh
git tag v1.0.0
git push origin v1.0.0
```

Workflow انتشار ابتدا تست‌های regression بک‌اند و preflight را اجرا می‌کند، سپس بیلد امضاشده، بررسی امضا، SHA-256 و dependency inventory را انجام می‌دهد و GitHub Release می‌سازد.

## ۶. تنظیمات مهم و محدودیت‌ها

- `backend/config.actions.json`: حداقل ۶ تست واقعی و ۶ سرور تازه؛ `peers` خالی است و `quorum=1`، بنابراین multi-vantage فعال نیست.
- `pool_valid_hours=6` و `max_pool_age_hours=3`: هر رکورد قدیمی‌تر از محدوده تازه‌بودن از pool حذف می‌شود.
- SHA-256 رسمی فایل `sing-box 1.13.14 linux-amd64` در workflow به‌صورت ثابت pin شده و در صورت عدم تطابق، چرخه بک‌اند متوقف می‌شود.
- Pages و mirror عمومی‌اند و فهرست سرورها قابل مشاهده/مسدودکردن است. این طرح حریم خصوصی یا دسترس‌پذیری سرورها را تضمین نمی‌کند.
- Workflow schedule در GitHub تضمین اجرای دقیق در دقیقه مقرر نیست و ممکن است با محدودیت پلتفرم متوقف یا عقب بیفتد.
- استفاده از چند نام دامنه به معنی چند منبع حقیقت مستقل نیست؛ mirrorهای این مخزن همچنان به همان repository/Actions وابسته‌اند.
