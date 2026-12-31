# تاریخچه پروژه ReVideos

## نسخه 1.6
- اصلاح اندازه کاشی‌های استوری‌بورد به‌صورت واکنش‌گرا با توجه به تعداد ستون‌ها؛ تصویر فریم در ستون‌های بیشتر از پنج نیز در فضای متناسب نمایش داده می‌شود.
- افزودن نشانگر نیمه‌شفاف Play روی تصویر بندانگشتی، بدون جایگزین‌کردن تصویر فریم.
- بازطراحی Video Info به فهرست ستونی و قابل اسکرول برای تمام ویدیوهای واردشده.
- نمایش Date، Creators، Tag، Part، Duration، Resolution، Frame rate، Bitrate، Format، File size، Rotation و Location در صورت وجود داده در فایل یا ارائه‌دهنده فایل.
- در صورت نبود تاریخ ثبت‌شده در متادیتای ویدیو، تاریخ اصلاح فایل از ارائه‌دهنده محتوا درخواست می‌شود.

## نسخه 1.5
- افزودن ورودی Save / Export.
- تکمیل رفتار انتخاب بازه‌ای با دو لمس.
- انتخاب عادی اسلاید با لمس سریع.
- حفظ سه پردازشگر ساخت بندانگشتی.
- بهبود ابعاد دسته اسکرول.
- حفظ ستون‌های کنترلی کنار پلیر و Video Info.

## قابلیت‌های پایه حفظ‌شده
- ورود چند ویدیو.
- پخش ویدیو در پلیر Media3.
- شبکه استوری‌بورد.
- Select All، Inverse Selected، Unselect All و حذف موارد انتخاب‌شده.


## نسخه 1.7
- اصلاح جریان نام‌گذاری خروجی: فیلد ویرایش فقط نام پایه را می‌گیرد و پسوند `.mp4` هنگام تأیید ذخیره به‌صورت خودکار افزوده می‌شود.
- نام پیش‌فرض از نام ویدیوی ورودی بدون پسوند به‌علاوه تاریخ `yyyy-MM-dd` ساخته می‌شود.
- نسخه برنامه به 1.7 و versionCode به 8 ارتقا یافت.

## Version 1.8 — 2026-12-31
- Added external video intents (VIEW/SEND/SEND_MULTIPLE) and in-app Share/Open With actions.
- Adjusted storyboard thumbnail scaling for dense column counts.
- Added automatic initial storyboard creation and concurrent three-worker thumbnail rendering.
- Added long-press group selection/unselection mode.
- Retained extension-free filename editing with automatic `.mp4` suffix on save.
- Export tags, subtitle track muxing, and re-encode export remain pending.
