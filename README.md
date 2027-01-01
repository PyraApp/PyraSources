# مصادر Pyra

المواقع التي يقرؤها تطبيق [Pyra](https://pyraapp.pages.dev). كل موقع مجلد مستقل، وتحديثه لا يمس غيره.

```
Manga Sources/   Ar Sources/   mangatek/
Anime Sources/   En Sources/   animex/
Novel Sources/   Multi Sources/ …
Plugins/         studio/
index.json       ما يقرؤه التطبيق
tools/           الواجهة والاختبارات والنشر
```

المجلد باسم معرّف المصدر، ومكانه بحسب لغته. المصدر الذي يقدم أكثر من لغة في `Multi Sources`.

## داخل المجلد

| الملف | ما فيه |
| --- | --- |
| `source.json` | الاسم والعنوان واللغة |
| `<Name>Source.kt` | قراءة الموقع |
| `tests/` | اختبارات على صفحات محفوظة |
| `package.zip` | ما ينزّله التطبيق، تصنعه مهمة `publish` |

## العمل

يلزم JDK 25 وAndroid SDK. اكتب مسار SDK في `tools/local.properties` (`sdk.dir=…`)، ثم من مجلد `tools`:

```powershell
.\gradlew.bat test
.\gradlew.bat audit -Pids=mangatek
.\gradlew.bat publish
```

- `test`: بلا إنترنت.
- `audit`: يزور المواقع الحية: القائمة والبحث والعمل والفصل وأول صفحة. اترك `-Pids` لتفحصها كلها.
- `publish`: يبني `package.zip` لكل مصدر ويكتب بصمته في `index.json`.

`tools/api/src` هي واجهة المصادر، ونسخة مطابقة منها في التطبيق (`source-api/src`). تغيير إحداهما يعني تغيير الأخرى.

## ما لا يفعله أي مصدر

لا يفتح فصلًا مقفلًا، ولا يقرأ رموز الجلسة، ولا يتخطى فحص الموقع. ما يعرضه الموقع في متصفحه فقط يُفتح في متصفح Pyra.

تملك موقعًا موجودًا هنا وتريد إزالته؟ افتح [طلبًا](https://github.com/PyraApp/PyraSources/issues).
