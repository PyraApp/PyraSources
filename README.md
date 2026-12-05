# مصادر Pyra

مستودع الناشر الذي يضم محلّلات مواقع القراءة وعقود واجهة المصادر وملفات اختبارها وأدوات بناء امتداد أندرويد. يحتوي على شيفرة المصادر فقط.

يقرأ Pyra الفهرس الرسمي تلقائيًا. تظهر الإضافات والتحديثات من دون بناء التطبيق مجددًا، ويختار المستخدم ما يثبّته منها. يتضمن الفهرس المولّد `id` و`name` و`baseUrl` و`lang` و`extensionId` ورابط `logoUrl` اختياريًا. يفصل كل مصدر متعدد اللغات قوائمه وفصوله بحسب اللغة. [الفهرس](index.json)

## هيكل المستودع

- `sources/src/main/kotlin` لمحلّلات المصادر ومصنع الناشر.
- `sources/src/test` لاختبارات الانحدار وعينات مقتطعة من استجابات المواقع العامة.
- `sdk/src/main/kotlin` لعقود API 2 المستخدمة عند الترجمة البرمجية. يوفر التطبيق هذه العقود في وقت التشغيل.
- `bundle.json` لهوية الحزمة وإصدار API ومصنع المصادر ورقم إصدار الحزمة الذي تشترك فيه جميع المصادر.
- `tools/src/main/kotlin` لتوليد الفهرس والتحقق من المصادر. تُستبعد الأدوات من الحزمة.
- `releases/` لحزمة DEX الفعلية المشار إليها في `index.json` والمتحقق منها ببصمة SHA-256.

## البناء والتحقق

ثبّت JDK 17 أو أحدث وAndroid Build Tools `36.0.0`، مع منصة `android-34` أو `android-36`. اضبط `ANDROID_HOME` أو `sdk.dir` في ملف `local.properties` غير المتتبّع.

```powershell
.\gradlew.bat test publishSources
```

```sh
./gradlew test publishSources
```

يستخدم البناء Kotlin 2.4.21 مع مجموعة إمكانات لغة وAPI 2.2. تُترجم المصادر إلى JVM 17 ثم يحولها D8 لأندرويد API 26 فأحدث. يزيل البناء خرائط تصحيح الأخطاء التي تحتوي على مسارات الجهاز، ويستخدم طوابع ZIP ثابتة للحفاظ على تطابق البصمة بين الأجهزة. تبقى عقود المضيف واعتماداته خارج الأرشيف.

ينتج ملف JAR للاختبارات تحت `build/sources/`. يحمّل التطبيق أرشيف DEX عبر العقد `com.pyramanga.app.domain.source.PublisherSourceFactory`، ويسلّم المصنع عميل `OkHttpClient` المشترك لإدارة ملفات تعريف الارتباط والتحقق. تتبع اختبارات JVM الاستجابات المحفوظة. لفحص الاتصال بمصادر حية استخدم `./gradlew smokeSources`.

تعالج المحلّلات الوصول المقفل وتغيّر بنية الموقع وأخطاء الشبكة بنتيجة صريحة. يحافظ كل طلب على ترويسة `Referer` المناسبة، خصوصًا عندما يستخدم موقع القراءة ونقطة API نطاقين مختلفين. يجوز للمحلّل استخدام `Request.Builder.tag(String::class.java, id)` لإيصال رقم المصدر إلى منسّق التحقق داخل التطبيق.

## إضافة مصدر أو تحديثه

1. عدّل المحلّل أو أضفه تحت `sources/src/main/kotlin`. حافظ على معرّف المصدر القائم لتظل بيانات القراءة مرتبطة به.
2. أضف المصدر إلى `PublisherSourceFactory.create` بالترتيب المطلوب، وأضف الشعار الرسمي إن توفر.
3. غطِّ تفاصيل العمل والفصول والصفحات وترقيمها وأخطاء الاستجابة وحدود الوصول الفعلية بملفات اختبار.
4. نفّذ `test` للتحقق من التغييرات. حافظ على `versionCode` الحالي حتى يطلب المستخدم رفعه صراحةً. تتطلب تغييرات API إصدار تطبيق متوافقًا.
5. عند طلب نشر إصدار جديد صراحةً، حدّث `versionCode` ونفّذ `test publishSources` ثم انشر الفهرس وحزمة DEX المطابقة. يحفظ البناء كل حزمة تحت عنوان يتضمن بصمة محتواها. يمكن نشر إصلاح متوافق وبقاء رقم الإصدار الحالي.

جميع المصادر في حزمة `pyra-official` بالإصدار `1`. تستخدم الحزمة API 2، وتُسجّل بصمتها في [الفهرس](index.json).

## إعداد Git للنشر

نفّذ الأوامر التالية داخل نسخة مستودع المصادر لتطبيق هوية `PyraApp` على المؤلف والمُثبّت وحساب الدفع. شغّل `gh api user --jq .login` بعد تبديل الحساب وتحقق من أن النتيجة هي `PyraApp`.

```sh
gh auth switch --hostname github.com --user PyraApp
git config --local user.name PyraApp
git config --local user.email 364413184+PyraApp@users.noreply.github.com
git config --local user.useConfigOnly true
git config --local core.hooksPath .githooks
git config --local --replace-all credential.https://github.com.helper ""
git config --local --add credential.https://github.com.helper '!gh auth git-credential'
```

## Scheduled source verification

GitHub Actions runs **Source health and repairs** every 12 hours and on manual dispatch. It checks each connector against a catalogue work with public chapters (checking up to four and recording works without public chapters), the oldest and newest public chapters, every image in those chapters, and title search where available. The runner downloads and decodes full images, checks page counts against previous successful samples and stores a per-source JSON report in the run artifacts. A withheld preview or an HTTP refusal is recorded as an incomplete journey.

For a changed HTML reader, the runner tests known layouts against two public chapters, then attaches a patch, index and content-addressed archive to the **verified-reader-repairs** artifact. **Build source package** attaches an index and archive to **source-package**. Review the candidate, apply any repair patch and publish the matching index and archive from the `PyraApp` account using the existing version number. The update becomes available in Pyra after the catalogue refreshes.
