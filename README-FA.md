# متاگرام (Metagram) — راهنمای کامل ساخت

این بسته یک پیام‌رسان با **ظاهر و صفحه‌های کامل تلگرام** می‌سازد که به **سرور خودتان** (روی Cloudflare، رایگان) وصل است. فقط دو چیز واقعاً کار می‌کند: **ورود با ایمیل و کد تأیید** و **یک گروه عمومی** که همه خودکار عضوش‌اند. بقیه‌ی بخش‌ها (ساخت کانال، مخاطبین، فایل و ...) در برنامه هستند و وقتی بزنید پیام «به‌زودی» می‌دهند.

## چی داخل بسته است
- `server/` — سرور (Cloudflare Worker): ورود با کد ایمیل، گروه عمومی، پیام زنده.
- `app/` — پچ (تغییرات) روی کد متن‌باز تلگرام اندروید: مترجم درخواست‌ها، صفحه‌ی ورود، نام و لوگوی «متاگرام».
- `.github/workflows/` — دو جریان کاری (Workflow = دستورهای خودکار گیت‌هاب): یکی سرور را روی Cloudflare می‌گذارد، دیگری فایل APK (فایل نصب اندروید) را می‌سازد.
- `logo-512.png` — لوگوی موقت.

## مرحله ۱ — گذاشتن فایل‌ها در گیت‌هاب
یک Repository (مخزن کد) **عمومی (Public)** در گیت‌هاب بسازید، مثلاً با نام `metagram`. باید عمومی باشد چون کد تلگرام GPL است و عمومی‌بودن ساخت را هم رایگان و نامحدود می‌کند.

**راه الف — با لپ‌تاپ (ساده‌تر):** فایل zip را باز کنید، در صفحه‌ی مخزن «Add file ← Upload files» را بزنید و **همه‌ی پوشه‌ها و فایل‌ها** (از جمله پوشه‌ی `.github`) را بکشید و رها کنید، بعد Commit.

**راه ب — فقط با گوشی:**
1. فایل `metagram-pack.zip` را همان‌طور که هست با «Add file ← Upload files» در مخزن آپلود کنید.
2. در مخزن «Add file ← Create new file» بزنید. در کادر نام بنویسید `.github/workflows/unpack.yml` و متن فایل `phone-setup/unpack.yml.txt` را (از داخل zip باز کنید) کپی و جایگذاری کنید. Commit.
3. به تب Actions بروید، «Unpack pack» را انتخاب و Run workflow بزنید. بعد از چند ثانیه همه‌ی فایل‌ها داخل مخزن می‌آیند.
4. دو فایل دیگر را هم به همان روش بسازید: `.github/workflows/deploy-server.yml` (از `deploy-server.yml.txt`) و `.github/workflows/build-app.yml` (از `build-app.yml.txt`).

## مرحله ۲ — ساخت سرور روی Cloudflare
1. وارد Cloudflare شوید. اگر هنوز نکرده‌اید، یک بار از بخش Workers & Pages یک زیردامنه‌ی workers.dev انتخاب کنید.
2. توکن (Token = کلید دسترسی): My Profile ← API Tokens ← Create Token ← قالب **Edit Cloudflare Workers** ← ساخت. متن توکن را کپی کنید.
3. شناسه‌ی حساب (Account ID): در صفحه‌ی Workers & Pages سمت راست نوشته شده. کپی کنید.
4. در گیت‌هاب: Settings ← Secrets and variables ← Actions ← New repository **secret** (Secret = رمز پنهان که کسی نمی‌بیند). دو تا بسازید:
   - `CLOUDFLARE_API_TOKEN` = توکن
   - `CLOUDFLARE_ACCOUNT_ID` = شناسه‌ی حساب
5. تب Actions ← «Deploy server (Cloudflare)» ← Run workflow. بعد از حدود یک دقیقه، در صفحه‌ی همان اجرا (Summary) آدرس سرور را می‌بینید، شبیه `https://metagram-server.NAME.workers.dev`.
6. آدرس را در مرورگر گوشی باز کنید. باید بنویسد `Metagram server OK`.

> اگر در ایران بدون فیلترشکن باز نشد: دامنه‌ی workers.dev ممکن است فیلتر یا کند باشد. راه حل: یک دامنه‌ی شخصی روی Cloudflare به Worker وصل کنید و آدرس آن را در مرحله‌ی بعد بدهید. (بعد از این اتفاق به من بگویید، کمکتان می‌کنم.)

## مرحله ۳ — ساخت برنامه (APK)
1. گیت‌هاب: Settings ← Secrets and variables ← Actions ← تب **Variables** ← New repository variable: نام `METAGRAM_SERVER_URL` و مقدار آدرس سرور (با `https://` و بدون `/` آخر). (یا هر بار موقع Run workflow در کادر server_url بنویسید.)
2. تب Actions ← «Build Metagram APK» ← Run workflow. ساخت حدود ۳۰ تا ۶۰ دقیقه طول می‌کشد (کد تلگرام بزرگ است). می‌توانید گوشی را ببندید.
3. وقتی تمام شد، در صفحه‌ی اصلی مخزن بخش **Releases** (انتشارها) فایل `Metagram.apk` را می‌بینید. از گوشی دانلود و نصب کنید.

## مرحله ۳.۵ — راه‌اندازی ارسال ایمیل (برای کد ورود)
کد ۶ رقمی ورود با ایمیل فرستاده می‌شود، پس سرور باید بتواند ایمیل بفرستد. **یکی از دو راه** را انجام دهید. رمزها را فقط خودتان در تنظیمات Cloudflare بگذارید و برای هیچ‌کس نفرستید.

**راه ۱ — AgentMail (بدون دامنه):**
1. در `console.agentmail.to` ثبت‌نام کنید، یک Inbox (صندوق ایمیل) بسازید و آدرسش را (مثل `name@agentmail.to`) یادداشت کنید.
2. در همان کنسول یک API key (کلید دسترسی) بسازید.
3. در Cloudflare: Workers & Pages ← `metagram-server` ← Settings ← Variables and Secrets ← Add. دو مورد از نوع **Secret**: `AGENTMAIL_API_KEY` (کلید) و `AGENTMAIL_INBOX` (آدرس صندوق). Deploy را بزنید.

**راه ۲ — جیمیل خودتان با Google Apps Script:**
1. در `script.google.com` یک پروژه‌ی جدید بسازید و این کد را بگذارید. به‌جای `RAMZ-ENGLISHI-BEZAN` یک رمز طولانی از حرف انگلیسی و عدد بنویسید:
```
const SECRET = 'RAMZ-ENGLISHI-BEZAN';
function doPost(e) {
  try {
    const d = JSON.parse(e.postData.contents);
    if (d.secret !== SECRET) return out({ ok: false });
    MailApp.sendEmail(d.to, d.subject, d.body, { name: 'Metagram' });
    return out({ ok: true });
  } catch (err) { return out({ ok: false }); }
}
function out(o) {
  return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON);
}
function testSend() { MailApp.sendEmail(Session.getActiveUser().getEmail(), 'test', 'ok'); }
```
2. یک بار تابع `testSend` را اجرا کنید و اجازه‌ی دسترسی بدهید (فقط یک‌بار).
3. Deploy ← New deployment ← نوع Web app ← Execute as: **Me** ← Who has access: **Anyone** ← Deploy. آدرس `.../exec` را کپی کنید.
4. در Cloudflare سه Secret بسازید: `APPS_SCRIPT_URL` (آدرس)، `APPS_SCRIPT_SECRET` (همان رمز داخل کد) و `MAIL_PROVIDER` با مقدار `appsscript`. Deploy را بزنید.

سقف روزانه‌ی هر دو راه حدود ۱۰۰ ایمیل است. اگر ایمیل نرسید، پوشه‌ی اسپم را ببینید.

## مرحله ۴ — استفاده
برنامه را باز کنید، ایمیل خود را بنویسید، کد ۶ رقمی را از ایمیل وارد کنید. بار اول نام هم می‌پرسد. بعد گروه «گروه عمومی متاگرام» را می‌بینید و می‌توانید پیام بفرستید. هر کس دیگری با این برنامه وارد شود در همین گروه است. ایمیل‌ها پیش دیگران نمایش داده نمی‌شود.

## محدودیت‌ها (صادقانه)
- این بسته در این‌جا **قابل اجرا و تست روی گوشی نبود**. سرور را آزمایش کردم و درست کار می‌کند، اما کد برنامه فقط بررسی نحوی شد. احتمال دارد ساخت اول خطا بدهد یا برنامه جایی بپرد. اگر شد: فایل **build-log** را از بخش Artifacts همان اجرا دانلود کنید و برای من بفرستید، درستش می‌کنم.
- پیام‌ها فقط وقتی برنامه باز است زنده می‌رسند. **اعلان (Notification = آگاه‌ساز) وقتی برنامه بسته است ندارد.**
- ظرفیت رایگان Cloudflare برای کمتر از ۱۰ نفر کافی است. حداکثر تعداد حساب‌ها ۵۰ است (در `server/wrangler.toml`، مقدار `MAX_USERS`).
- ارسال عکس/فایل/صدا، تماس، کانال، مخاطبین، جست‌وجو و پروفایل واقعی «به‌زودی» است.
- کلید امضا (Signature = امضای برنامه) همان کلید نمونه‌ی خود تلگرام است. برای ۱۰ نفر مشکلی ندارد، ولی برای انتشار جدی در مایکت بهتر است بعداً کلید اختصاصی بسازیم.
- این برنامه **غیررسمی** و برپایه‌ی کد متن‌باز تلگرام است و ربطی به شرکت تلگرام ندارد. در توضیحات مایکت همین را بنویسید. نام و لوگوی تلگرام در آن نیست. لوگوی فعلی موقت است.
- کد برنامه به‌خاطر مجوز GPL باید عمومی بماند (همان مخزن Public).
