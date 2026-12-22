# ملخص مشروع SigmaRCON

> مرجع سريع لفهم بنية المشروع قبل تعديل أي كود.

## نظرة عامة

نظام لإدارة سيرفرات Minecraft من متصفح ويب — مكوّن من **جزئين**:

1. **بلجن جافا** (`SigmaRCON`) يعمل داخل السيرفر على Paper 1.21 ويكشف HTTP API على المنفذ 6031.
2. **موقع Cloudflare Pages** (`site/`) — لوحة تحكم + ريلاي RCON/FTP/بانل (Pterodactyl).

البنية: `pom.xml` (Maven, Java 21, paper-api 1.21.1).

```
SigmaRCON/
├── src/main/java/com/sigmahost/sigmarcon/
│   ├── SigmaRCON.java              ← main plugin entrypoint
│   ├── http/HttpApiServer.java     ← يسجّل كل الـ routes
│   ├── http/SecurityWrapper.java   ← auth Bearer + CORS
│   ├── http/PathSecurity.java      ← يمنع path traversal
│   ├── http/handlers/              ← 18 handler للـ endpoints
│   ├── logging/ConsoleLogAppender  ← يبث الكونسول عبر Log4j2
│   ├── monitor/ChunkLagMonitor     ← كشف الـ lag (heuristic)
│   ├── monitor/LastSeenManager     ← حفظ آخر مواقع اللاعبين
│   └── util/ (JsonUtil, OfflinePlayerInventory, OfflinePlayerStats)
├── src/test/java/.../NbtTestWriter ← يكتب player.dat صناعي للتست
├── site/  ← لوحة التحكم (Cloudflare Pages)
└── docs/  ← API.md + api-test.js
```

## 1) البلجن الجافا — النقاط المهمة

### SigmaRCON.java (الرئيسي)

- `onEnable()`: يحفظ config، يبدأ `LastSeenManager` و`ChunkLagMonitor`، يرمّم آخر 200 سطر من `logs/latest.log` في البث، يعلّق `ConsoleLogAppender` على جذر Log4j (مع fallback لـ JUL)، يسجّل `ChatForwarder`، ثم يبدأ `HttpApiServer`.
- يرفض كل الطلبات بـ 401 إذا `api-token` ما زال الافتراضي.
- `onDisable()` ينظّف كل شيء ويرمي `lastseen.yml`.

### HttpApiServer.java (تسجيل الـ routes)

- يسجّل كل مسار مع `SecurityWrapper`. المسارات:
  `/api/files`، `/api/console`، `/api/console/stream`، `/api/log`، `/api/commands`، `/api/complete`، `/api/players`، `/api/player-stats`، `/api/materials`، `/api/chunks`، `/api/lastseen`، `/api/memory`، `/api/inventory`، `/api/map`، `/api/moderation`، `/api/worlds`.
- `/api/health` (بلا auth) + الصفحة الجذرية `/` بالعربي.
- يستخدم `Executors.newCachedThreadPool()` (مهم: خيوط كثيرة).

### pattern مهم جداً عند التعديل

**أي استدعاء لـ Bukkit API لازم يتنفّذ على الـ main thread** عبر `Bukkit.getScheduler().runTask(plugin, ...)` ثم `CompletableFuture` بانتظار 3-5 ثوانٍ. انظر `ConsoleHandler`, `PlayersHandler`, `WorldsHandler`.

### Key classes للاحتفاظ بها

| Class | الملف | الوظيفة |
|---|---|---|
| `SecurityWrapper` | http | تحقق `Authorization: Bearer` + CORS (+OPTIONS) |
| `PathSecurity` | http | كل عمليات الملفات محصورة في `files.root-directory` مع منع `../` والـ symlinks |
| `JsonUtil` | util | كاتب JSON بدون مكتبات (يتعامل مع Map, List, String, Number) |
| `ConsoleBroadcaster` | handlers | يوزّع سطور الكونسول على كل مشتركي الـ SSE (حلقة 200 سطر + heartbeat كل 15ث) |
| `OfflinePlayerInventory` | util | يقرأ inventory اللاعب الأوفلاين من ملف NBT `playerdata/<uuid>.dat` |

### التوجيهات / endpoints المهمة

| Route | طريقة | الوظيفة |
|---|---|---|
| `/api/console` | POST `{"command":"say hi"}` | ينفّذ أمر كونسول (يكسر الـ `/` الزائد) |
| `/api/console/stream` | GET | SSE live log + أحداث chat + تنبيهات chunk lag |
| `/api/files` | GET/POST/DELETE | list/read → write/overwrite → delete |
| `/api/files/create,upload,download,zip,unzip,move,copy` | | إدارة ملفات كاملة (zip-slip محمي) |
| `/api/players` | GET | لاعبون أونلاين (موقع/صحة/gamemode) |
| `/api/player-stats?name=` | GET | vitals للاعب أونلاين أو أوفلاين (يقرأ NBT) |
| `/api/inventory?player=` | GET/POST | inventory كامل + clear-slot + give |
| `/api/map` | GET | شبكة ألوان سطحي (عناكب: لا يلوّد chunks غير محمّلة!) |
| `/api/memory` | GET | RAM + CPU (يقرأ `/proc/stat` على لينكس) + disk اختياري |
| `/api/chunks` | GET | TPS + hot chunks |
| `/api/worlds` | GET/POST | وقت/طقس/gamerules |
| `/api/moderation/tempban` | POST | ban مؤقت (بعدها pardon) |
| `/api/complete` | POST | tab-completion حقيقي من السيرفر |
| `/api/commands` | GET | كل الأوامر المسجّلة + aliases |
| `/api/materials` | GET | كل الـ Materials |
| `/api/lastseen` | GET | آخر مواقع اللاعبين (أونلاين وأوفلاين) |
| `/api/log?lines=` | GET | آخر سطور من الحلقة |

## 2) الإعدادات (config.yml)

- `server.port` (6031)، `server.bind-address`
- `security.api-token` + `security.allowed-origins` (CORS)
- `files.root-directory` (`.`)، `files.max-upload-size-mb` (50)
- `gauges.disk-enabled` (false افتراضياً)
- `console.stream-enabled` (true)
- `chunklag.check-interval-seconds` (10)، `chunklag.warning-threshold-mspt` (50)
- `lastseen.save-interval-seconds` (60)

## 3) الموقع (site/) — Cloudflare Pages

- **`dashboard.html`** (6140 سطر): لوحة التحكم الكاملة — 5 تبويبات (Console, Worlds, Files, Players, Performance) + 3 طرق اتصال في `switchMethod(m, boot)` عند السطر 5781:
  - **`sigma`** (Σ plugin): يتكلم مع بلجن SigmaRCON مباشرة (الطريقة الكاملة بكل المزايا).
  - **`rcon`**: أمر فقط عبر ريلاي `/api/rcon/*`.
  - **`api`**: بانل Pterodactyl-style عبر `/api/panel`.
- **`_worker.js`** (871 سطر): Worker مستقل للـ drag-and-drop deployments — يحتوي RCON relay + FTP relay (نفس فكرة `functions/`).
- **`functions/`**: ريلايات لـ Pages deployed بالطريقة العادية (`wrangler` أو Git integration):
  - `api/rcon/*` (test, exec) — عبر `cloudflare:sockets`
  - `api/_panellib.js` — بانل relay + WebSocket tunneling
  - `api/_ftplib.js` — FTP client كامل
  - `api/auth/*` — مصادقة: signup/login/logout/me/google/signup-verify/resend-code + `_mailer.js` (MailChannels)
- **`_utils/`**: `session.js` (KV sessions + cookies) و`password.js` (PBKDF2).

> ملاحظة: حالياً signup **auto-verify** (بلا إيميل). كود OTP جاهز جاهز في `signup-verify.js`/`resend-code.js` لكن غير موصول من `signup.js`.

## 4) أهم الـ conventions عند التعديل

1. **لا مكتبات خارجية** — JSON بسيط يدوي (`JsonUtil` / extractors في كل handler). ابنِ على هذا النمط.
2. **كل شيء Bukkit على main thread** عبر scheduler + `CompletableFuture`.
3. **كل استجابة JSON** تُغلق الـ exchange بشكل صحيح (`sendHeaders` ثم write ثم `close`).
4. **الأمان أولاً**: `PathSecurity` لكل المسارات + zip-slip + منع تحميل chunks في `/api/map`.
5. البلجن يبني بـ Maven من `target/` موجود — أمر البناء: `mvn -B clean package` على JDK 21.

## 5) التحقق من العمل

- `src/test/.../NbtTestWriter.java` هو test فعلي (يطبع `NBT_TEST_PASS/FAIL`) لاختبار قراءة inventory الأوفلاين.
- `docs/api-test.js` — هارنس Node للتست ضد instance حقيقي.
- CI في `.github/workflows/build.yml`.