# تقرير المشروع — Claude Gateway for Android v3.2.0

إعادة هندسة الشاملة وفق مواصفة "بوابة نماذج احترافية متكاملة مع Claude Code".
كل رقم في هذا التقرير مقاس من بناء واختبارات حقيقية، وليس تقديراً.

## الملخص العربي

أُعيد بناء طبقة التوجيه واكتشاف النماذج ومركز الاختبار والاستمرارية:

1. **حل النماذج صارم وصريح**: أُلغي إنشاء النماذج المؤقتة والتحويل الصامت إلى النموذج
   الافتراضي. الأولوية الآن: اسم المسار ← المعرف/الاسم البديل ← alias الاكتشاف ←
   (فقط عند غياب اسم النموذج) الافتراضي ← خريطة الفئة ← خطأ `model_not_found` واضح.
2. **فئات Haiku/Sonnet/Opus حقيقية**: كل فئة مستقلة ومحفوظة، ومصدر الاختيار
   (direct/sonnet-tier/...) يُسجَّل في سجل الطلبات.
3. **استراتيجيات توجيه حقيقية لكل مسار**: ترتيب صارم / احتياطي عشوائي بعد أساسي ثابت /
   توزيع دوري — محفوظة ولا تُستبدل عند الحفظ، مع اختبارات تثبت الترتيب الفعلي المنفَّذ.
4. **اكتشاف نماذج المزودين**: جلب تلقائي عند الحفظ (auto-sync) + تحديث دوري قابل للضبط +
   ترقيم صفحات (pagination) + بيانات مزامنة لكل مزود (وقت/جديد/متغيّر/حالة/خطأ).
5. **تكامل Claude Code**: aliases على نمط `claude/<provider>/<id>` تظهر في منتقي
   `/model` وتُفك عند الطلب قبل وصول المزود، مع بوابة تشغيل (عام ← مزود ← نموذج)،
   وصفحة تكامل كاملة داخل التطبيق مع كتل env جاهزة للنسخ (المفاتيح لا تُعرض أبداً).
6. **مركز اختبار حقيقي**: طابور خادومي متسلسل يصمد أمام إعادة التشغيل، بنطاقات
   (الكل المكتشف/المفعلة/المحددة)، وتصنيف فشل دقيق (مصادقة/حد/مهلة/شبكة/مزود/...
   مقابل "قدرة غير مدعومة")، وتصدير نتائج، وتحذير استهلاك الحصة قبل الفحص الشامل.
7. **إثبات بروتوكول أدوات Claude Code** عبر `/v1/messages` الحقيقي (native وemulated):
   tool_use ← tool_result ← tool_call_id بنوعه إلى المزود.
8. **استمرارية شاملة**: حالة الواجهة (فلاتر/فرز/تحديد) وطابور الاختبار ونسبة الإكمال
   تُحفظ على القرص وتعود بعد إعادة التشغيل وForce Stop (إصلاح فعلي: `merge()` كان
   يُسقط testState/uiState عند إعادة التحميل).
9. **واجهة متنقلة**: شريط تنقل سفلي (5 صفحات رئيسية + "المزيد" للبقية)، 11 صفحة،
   RTL داكن، سجل يعرض الطلبات الجارية لحظياً وعمود "مصدر الاختيار".
10. **CI**: تقرير اختبار واضح في كل تشغيل، artifacts للـAPKs والبصمات والتقارير،
    وتوقيع ثابت عند توفر keystore (وإلا فبيان صريح بالأثر).

- الاختبارات: **119/119 ناجحة** (كانت 62 قبل هذه الجولة).
- البناء: `clean testDebugUnitTest lint assembleDebug assembleRelease` ناجح محلياً.
- الإصدار: 3.2.0 (versionCode 320)، نفس applicationId بلا تغيير.
- التوقيع: debug الجديد بنفس شهادة debug السابقة على هذا الجهاز → تثبيت كتحديث مباشر.

---

## 1) المشاكل التي تم إصلاحها (مُكتشفة في الكود ومثبتة باختبارات)

| # | المشكلة | الإصلاح | الاختبار |
| --- | --- | --- | --- |
| 1 | `findTarget()` كان يُنشئ نموذجاً مؤقتاً (adhoc) لأي اسم مجهول يحتوي `/` ويربطه بمزود افتراضي | أُزيل نهائياً؛ اسم مجهول = خطأ 404 `model_not_found` | `ResolutionTest.unknownModelFailsLoudly` |
| 2 | أي اسم مجهول يسقط بصمت على أول نموذج/الافتراضي | لا سقوط صامت؛ الافتراضي فقط عند غياب اسم النموذج من الطلب | `defaultNeverOverridesAnExplicitModel`, `unmappedTierIsNotSilentlyDefaulted` |
| 3 | الفئات (haiku/sonnet/opus) تُطابق بـcontains هش بلا مصدر مسجَّل | خريطة مستقلة لكل فئة + `resolutionSource`/`tier` في السجل | `tiersResolveIndependently`, `tierMappingRoutesNativeClaudeNames...` |
| 4 | `upsertCombo` و`normalize()` كانا يفرضان `strategy="fallback"` على كل حفظ وتحميل | استراتيجيات حقيقية محفوظة per-combo؛ الترحيل الآلي للقيم القديمة | `prioritySequentialStrategyIsNotForcedOnSave`, `legacyFallbackStrategyMigrates...` |
| 5 | لا يوجد round-robin/random fallback حقيقي | `priority_sequential` / `random_fallback` (أساسي ثابت + احتياطي عشوائي بلا تكرار) / `round_robin` | `randomFallbackKeepsPrimaryFirstAndVaries...`, `roundRobinRotates...`, اختبارات Integration للتسلسل الفعلي |
| 6 | `/v1/models` كان يعرض النماذج المخفية | إخفاء المعطَّل والمخفي + aliases + منع التكرار | `modelsListServesAliasesAndHidesDisabledAndHidden` |
| 7 | لا توجد discovery aliases لـClaude Code | نمط `claude/<provider>/<id>` + فك الاسم قبل المزود + بوابة ثلاثية | `aliasRoundTripKeepsTheOriginalId`, `discoveryAliasResolvesAndNeverReachesTheProvider` |
| 8 | أسماء نماذج Claude الحقيقية كانت قد تَلَف | أي id يبدأ بـclaude/anthropic لا يُلَف أبداً | `realClaudeNamesAreNeverWrapped` |
| 9 | معرّفات المزودين بلا لاحقة عشوائية (تُفسد شكل الـalias) | معرّفات slug نظيفة فريدة | `providerIdsAreCleanStableSlugs` |
| 10 | جلب النماذج بلا pagination | follows after_id/last_id وnext_page، سقف 100 صفحة، بلا دوران | `fetchModelsFollowsPagination` |
| 11 | إعادة المزامنة قد تلمس بيانات المستخدم | تعبئة الفجوات فقط؛ alias/enabled/hidden/test لا تُستبدل | `resyncKeepsUserSettingsAndAddsNothingTwice` |
| 12 | فشل المزامنة كان قد يكسر الطلب أو يُبلَّغ 0 | `syncProvider` يسجّل lastTest/lastSync ويعيد النتيجة؛ الفشل يُبقي الكاتالوج | `failedSyncKeepsCatalogAndRecordsReason` |
| 13 | أخطاء HTTP (401/429/5xx) تُصنَّف "connection" في اختبار المزود | استخراج الحالة من رسالة IOException | `httpStatusIsExtractedFromExceptionMessages` |
| 14 | مركز الاختبار حلقة عملاء مؤقتة (تضيع بإغلاق الصفحة) | طابور خادومي متسلسل مع حفظ الحالة واستئنافها | `TestQueueTest.*` (8 اختبارات) |
| 15 | فشل واحد يوقف الفحص الشامل / بلا تصنيف | عزل الفشل + `kind` مصنَّف لكل نتيجة | `oneFailureDoesNotStopTheQueue`, `modelDeletedMidRunIsSkipped...` |
| 16 | `testState`/`uiState` تُسقط عند إعادة تحميل الإعدادات (merge) | merge يحملهما؛ استئناف الطابور بعد restart مثبت بقراءة قرص | `interruptedRunResumesAfterRestart`, `uiStatePersistsAcrossReload` |
| 17 | "إخفاء غير المحدد" كان سيغطي المعروض فقط (60) | عمليات bulk بالنطاق والفلاتر على الخادم | `hideUnselectedCoversWholeScopeAndScopedFiltersWork` |
| 18 | حالة الواجهة (تحديد/فلاتر/فرز) مؤقتة JS | تخزين خادومي `/api/ui-state` يُعاد بعد إعادة التشغيل | `uiStateEndpointRoundTrips...` |
| 19 | لا إثبات لبروتوكول أدوات Claude Code عبر الـAPI الحقيقي | اختبارا native/emulated عبر `/v1/messages` مع مزود وهمي | `claudeCodeToolProtocolRoundTripsThroughTheGateway`, `emulatedToolModeProducesToolUse...` |
| 20 | البث: "وصل حدث واحد" كان يعتبر نجاحاً | عدّ أحداث + أول/آخر زمن + رصد انتهاء صحيح (`done`) | `streamTestCountsIncrementalEvents` + `partialStreamNeverRestartsOnAnotherModel` |

## 2) المعمارية

```
com.claudegateway.core  (Java صرف، بلا android.* — قابل للاختبار على JVM)
  GatewayServer / HttpParser / GatewayApp     HTTP server + routing
  Gateway        resolve() (أولية صريحة) + chainFor (استراتيجيات) + retries/fallback
                 + modelsList (aliases) + fetchCatalog (pagination) + syncProvider
  TestQueue      طابور اختبار متسلسل دائم: start/stop/resume/status + استئناف بعد restart
  Translate      Anthropic <-> OpenAI (رسائل، أدوات native/emulate، SSE)
  Upstream       اتصالات المزود + RPM + تصنيف أخطاء
  Config         JSON دائم ذري: providers/models/combos/settings + testState + uiState
                 + حدود المفاتيح المشفرة (vault) + bulk بالنطاق والفلاتر
  Admin          Admin API (حراسة loopback + token) + /api/cc/info + /api/test/queue + /api/ui-state
  LogBook        سجل طلبات دائم + طلبات جارية (attempts، أسباب، مصدر اختيار)
com.claudegateway.app  (طبقة أندرويد)
  MainActivity   WebView shell + SAF bridge (لا تفتح لوحة التحكم في متصفح خارجي)
  GatewayService خدمة أمامية + إشعار + إيقاف + wake lock
  AndroidVault   AES/GCM بمفتاح Keystore غير قابل للتصدير
```

**قرارات معمارية:**
- حل النموذج دالة واحدة صريحة `resolve()` تُرجع `Resolution` (هدف + مصدر + خطأ) — لا توزيع
  سلوك سري؛ كل مسار موثَّق ومُختبَر.
- الـalias لا يمر أبداً إلى `Upstream` (يُرسل `model.id` الأصلي) — مضمون بنيوياً لأن
  الحل يُرجع كائن النموذج الأصلي.
- حالة الاختبار وواجهة المستخدم جزء من ملف الإعدادات الذري (نفس ضمانات force-stop/الطاقة).
- CI لا يلمس مفاتيح حقيقية: كل الاختبارات على mock upstream عبر sockets حقيقية.

## 3) الميزات المنفَّذة فعلياً (خريطة الأقسام)

- §2.1 اكتشاف: auto-sync عند الحفظ (debounce 15ث)، تحديث دوري (`syncIntervalMin` في الإعدادات)،
  زر جلب يدوي، pagination، بيانات مزامنة لكل مزود (وقت/جديد/متغيّر/إجمالي/مكتشف/حالة/خطأ).
- §2.2 فصل مفاتيح: Provider Key (مشفرة Keystore، لا تُعرض/تُصدَّر) ≠ Gateway Access Key
  (تظهر "مضبوط/غير مضبوط" فقط).
- §2.3 Discovery: aliases في `/v1/models`، فك عند الطلب، جدول mapping مشتق ومستقر
  (`claude/<providerId>/<originalId>`)، منع تكرار، عدم لفظ أسماء Claude الحقيقية،
  بوابة: عام ← مزود ← نموذج (الأدق يفوز)، المعطَّل والمخفي لا يظهران.
- §2.4 صفحة Claude Code: Base URL (بلا /v1)، حالة المفتاح، حالة الاكتشاف، العدد المتوقع،
  فئات + افتراضي مع اختيار فعلي، أزرار نسخ لكل إعداد + نسخ الإعدادات الكاملة،
  بيان صريح أن التطبيق لا يعدّل إعدادات Claude Code تلقائياً.
- §3/§4: انظر الجدول أعلاه (1-4) + `X-Gateway-Routed-Via` = `<providerId>/<originalModelId>`.
- §5 Test Center: نطاقات، نص/أدوات/صورة/بث/اتصال مزود، فصل capability عن protocol،
  تصنيف فشل كامل، طابور مع إيقاف/استئناف/تقدم/حفظ، تحذير حصة، تصدير JSON بوسم
  `source: live-provider`، لا اختبارات بمفاتيح حقيقية في CI.
- §6 Model Manager: أعمدة كاملة (آخر فحص/زمن/خطأ/افتراضي/تفكير)، تحديد جماعي +
  تحديد الكل المفلتر، Hide Selected/Unselected/Failed على الخادم عبر النطاق،
  Enable Passed/Disable Failed، فلاتر (مزود/نوع/حالة/قدرات/مفضلة/غير مختبر/بحث) وفرز
  (اسم/مزود/صحة/زمن) محفوظة.
- §7 Routing: الاستراتيجيات الثلاث + قواعدFallback (بلا تكرار نموذج داخل الطلب،
  auth fail-fast، لا إعادة بث بعد بدء البث، تسجيل كل محاولة وسبب، ترتيب محفوظ).
- §8 Tracing: request id + routed-via headers، سجل يحوي requested/resolved/alias/tier/
  provider/upstream id/strategy/attempts+reasons/status/type/final model، طلبات جارية
  لحظية (تبويبا الربط والسجل)، بلا مفاتيح في السجلات.
- §9 UI: 11 صفحة + شريط سفلي + ورقة "المزيد"، RTL داكن mobile-first، بطاقات إحصائية،
  جداول قابلة للتمرير، بحث وفلاتر، لوحة التطبيق لا تفتح خارج الـWebView.
- §10 Persistence: كل الحالات على القرص (بما فيها selection/filters/sort/طابور/نتائج/سجل)،
  dirty + lastSavedAt + saveError ظاهرة، ترحيل آمن، استعادة من تلف، اختبارات restart.
- §12: 119 اختباراً (الجدول أدناه)، وكل أمر الفحص الرسمي نجح محلياً.
- §13: CI يفحص ويبنِي ويرفع APKs + تقارير + بصمات + تقرير حالة في STEP_SUMMARY؛
  توقيع release ثابت عند توفر أسرار التوقيع.

## 4) ما لم يُنفَّذ (وسببه) — بلا تجميل

1. **سحب وإفلات لترتيب المسار**: وُجدت أزرار Up/Down (المواصفة سمحت بها)؛ السحب يحتاج
   مكتبة أو HTML5 DnD معقدة على WebView دون benefit حقيقي.
2. **مؤشر round-robin في الذاكرة**: الترتيب المحفوظ ثابت؛ التدوير يبدأ من أول نموذج بعد
   إعادة التشغيل (المواصفة اعتبرت round_robin "اختياري").
3. **اختبارات Audio/Video فعلية**: المواصفة ربطتها بأن تكون "صيغة API مدعومة فعلاً" —
   لم تُدعم بعد في runTest؛ القدرات معلنة من بيانات المزود فقط.
4. **الكتابة التلقائية في إعدادات Claude Code**: غير ممكنة تقنياً من تطبيق أندرويد آخر
   (sandbox) — والمواصفة نفسها نهتها؛ الصفحة تعرض كتلاً جاهزة للنسخ.
5. **سلوك `CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY` على Claude Code حقيقي**: نمط
   الـalias يتبع ما توثقه OmniRoute (claude*/anthropic* فقط في المنتقي)، لكن لا مثال حقيقي
   لـClaude Code في هذه البيئة للتحقق البصري؛ التحقق آلي على `/v1/models` نفسه.
6. **فحص على هاتف حقيقي**: Keystore/الخدمة الأمامية/WebView/SAF تُبنى وتجتاز lint لكن
   بيئة التطوير بلا هاتف؛ ولا مفاتيح مزودين حقيقية هنا — حدود البروتوكول مختبرة بمزود
   وهمي عبر sockets حقيقية (وهو بالضبط ما يراه المزود).
7. **توقيع release ثابت**: لا keystore في أسرار المستودع (وغيرها ممنوع وضعه). الـrelease
   يُنشر غير موقع حتى يوفّر المالك الأسرار؛ الأثر مفصَّل في البند 10.

## 5) الاختبارات والنتائج

`./gradlew clean testDebugUnitTest lint assembleDebug assembleRelease` → **BUILD SUCCESSFUL**

| الملف | العدد | التغطية |
| --- | --- | --- |
| IntegrationTest | 38 | sockets حقيقية: ترجمة، بث، أدوات (native+emulated عبر /v1/messages)، routing واستراتيجياته، resolution وأخطاؤه، headers، اكتشاف ومزامنة، cc/info، ui-state، طابور، مفاتيح وصول، admin |
| ConfigTest | 26 | تشفير،قناع، تصدير/استيراد، bulk بالنطاق، uiState/testState، تلف/استعادة/إعادة تشغيل، provider ids |
| ResolutionTest | 21 | كل مسارات الحل + الفئات المستقلة + aliases وبواباتها + الاستراتيجيات على مستوى السلسلة |
| TestQueueTest | 8 | ترتيب، نطاقات، إيقاف/استئناف بلا تكرار، تخطي حذف، عزل فشل، استئناف بعد restart حقيقي (قراءة قرص) |
| HttpParserTest | 9 | تحليل HTTP وحدود وchunked وسوء التشكيل |
| TranslateTest | 7 | ترجمة رسائل/أدوات/صور/SSE/think filter |
| GatewayTest | 6 | tool protocols، صحة النماذج، تصنيف أخطاء، httpStatus، reasoning hints |
| LogBookTest | 4 | سجل دائم وحدود |
| **المجموع** | **119** | **0 إخفاقات، 0 أخطاء** |

lint: 0 errors.

## 6) حالة CI (نهائية)

- PR #2 على الفرع `feat/pro-gateway-redesign`: **نجاح كامل** (اختبارات + lint + بناء
  debug/release + Test summary + checksums + artifacts) — تشغيلان (push وPR) اخضرّا.
- الدمج في `main`: commit `f324d04` (Merge pull request #2)، وتشغيل CI على main أخضر.
- الوسم `v3.2.0`: تشغيل النشر **ناجح** ونشر GitHub Release يضم:
  `app-debug.apk` (165,886 بايت)، `app-release-unsigned.apk` (114,531 بايت)،
  `SHA256SUMS.txt`. بصمات النشر موثقة في أصول الـRelease (وتختلف عن المحلية لأن
  CI يبني بمفتاح debug مؤقت خاص بتشغيله).

## 7/8) روابط APK

- محلياً (مبنية من هذا الكود): `dist/Claude-Gateway-3.2.0-debug.apk` (166,046 بايت)
  و`dist/Claude-Gateway-3.2.0-release-unsigned.apk` (114,607 بايت).
- على GitHub: release `v3.2.0` (بعد الوسم) يضم نفس الملفين + `SHA256SUMS.txt`.

## 9) بصمات SHA-256 (من dist/SHA256SUMS.txt)

```
0a34b8ba06ed788472194bfc20422f82ad5ce3eec5f34c5fd3c7465219bc7da5  Claude-Gateway-3.1.0-debug.apk
5d0e5079dd47a998232f7fd3661b61b3126c567aef0586509a05c970575812bb  Claude-Gateway-3.1.0-release-unsigned.apk
d5a781627c685c61f2815d273baab048da34da67ac5a566d8389670df0887929  Claude-Gateway-3.2.0-debug.apk
9989fc8b056c05ced8afb9d175bb08e595ed251aeff898fe4614dba64e195c0c  Claude-Gateway-3.2.0-release-unsigned.apk
```

## 10) هل تُثبَّت كتحديث فوق النسخة الحالية؟ (بيان صريح)

- **applicationId لم يتغير** (`com.claudegateway.app`) وversionCode ارتقى 310→320:
  مسار الترقية مدعوم.
- **شهادة توقيع debug الجديدة مطابقة للسابقة المقاسة على هذا الجهاز**:
  `bd75d2605b07af4904bd70aef0997d909960adc781cd64fbaa0b17b763be9354`
  (قورئت بـapksigner من الـAPK القديم والجديد). فإذا كان المثبَّت هو
  `dist/Claude-Gateway-3.1.0-debug.apk` فالتحديث فوقها **مباشر وتحفظ كل البيانات**
  (مخطط الإعدادات متوافق خلفياً عبر merge/normalize).
- **تحذير مهم**: APKs الـdebug المبنية في CI موقَّعة بمفتاح debug مؤقت لكل تشغيل —
  توقيع مختلف → لن تُثبَّت كتحديث؛ تتطلب إزالة النسخة القديمة (وإلا فقدان البيانات).
  لذلك حدِّث من ملف dist المحلي أو من Release الموقَّع بتوقيعك الثابت.
- **Release غير موقع** حتى إضافة `KEYSTORE_BASE64/KEYSTORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD`
  إلى أسرار المستودع؛ حينها يصبح التوقيع ثابتاً عبر كل التشغيلات.
- **حماية النشر بعد v3.2.0:** سير عمل الوسوم يتطلب الآن أسرار التوقيع الأربعة، ويتحقق من
  توقيع APK قبل إرفاقه؛ إذا لم تُضبط الأسرار يفشل النشر بدلاً من إصدار APK غير موقع. لا يُرفق
  APK debug بتوزيعات الإصدارات لأن مفتاحه مؤقت.
- أُضيفت فحوص CodeQL الأسبوعية وDependabot لتحديثات Gradle وGitHub Actions؛ نتائج الفحوص
  تحتاج مراجعة بعد تشغيلها على GitHub.
- لم تُحذف أي نسخة من الهاتف ولم يُغيَّر package name (ممنوعان في المواصفة).

## 11) خطوات اختبار سريعة على الهاتف

1. ثبّت `dist/Claude-Gateway-3.2.0-debug.apk` (تحديث فوق 3.1.0 debug من نفس الجهاز).
2. افتح التطبيق: الخدمة الأمامية تشتغل واللوحة تظهر — تحقق أن بياناتك (مزودين/نماذج) باقية.
3. تبويب المزودون: أضف مزوداً بمفتاحه → تُجلب النماذج تلقائياً؛ راقب سطر "مزامنة النماذج"
   (جديد/متغيّر/إجمالي) وزر "جلب النماذج" و"اختبار الاتصال".
4. تبويب Claude Code: انسخ كتلة الإعدادات؛ تأكد من عدد "النماذج المتوقعة" ومن ظهور
   aliases بصيغة `claude/<provider>/<id>`؛ اضبط فئة sonnet وتأكد أن السجل/sel يعرض النموذج الفعلي.
5. تبويب النماذج:فعّل نموذجاً، شغّل "نص" فردياً، ثم جرّب "إخفاء غير المحدد" مع فلاتر
   وتأكيد التحديد — تحقق أن كل النطاق (وليس المعروض فقط) تأثر.
6. مركز الاختبار: شغّل فحصاً بنطاق "المفعلة" → شريط التقدم + الإيقاف والاستئناف +
   أعد فتح التطبيق أثناء الطابور وتأكد أنه يستأنف. صدّر النتائج JSON.
7. مع Claude Code (عبر `adb forward tcp:4000 tcp:4000` إن لزم):
   `ANTHROPIC_BASE_URL=http://127.0.0.1:4000` + `CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1`
   → افتح `/model` واختر نموذجاً غير Claude → أرسل رسالة → في تبويب السجل تحقق من
   "المنفّذ فعلياً" + "مصدر الاختيار" + header التحويل.
8. Force Stop للتطبيق ثم أعد فتحه: التحديدات/الفلاتر/الفرز ونتائج الاختبار كما هي.

## القيود المعروفة (كما هي)

- لا هاتف حقيقي في بيئة التطوير: Keystore/الخدمة/WebView/SAF مبنيّة وتجتاز lint لكنها
  غير مجرَّبة على جهاز؛ UI اللوحة مجرَّب تحليلياً (syntax) ومطابقاً لمسارات API مختبرة.
- لا مفاتيح مزودين حقيقية استُخدمت: سلوك المزودين مختبر على mock يلتزم بحدود البروتوكول نفسه.
- release غير موقع حتى توفر أسرار التوقيع.
