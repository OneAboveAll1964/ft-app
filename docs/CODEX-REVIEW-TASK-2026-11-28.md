# Задание для ревью Codex (v4.1.5-custom, 28 ноября 2026)

Промпт и техническое задание для независимого ревью изменений после `d009733` (`d009733..main`, релиз `v4.1.5-custom`, `versionCode = 202`) вместе с результатами первичного разбора журналов от 28.11.2026.

---

## 1. Контекст и что нужно проверить в коде

В сборку `v4.1.5-custom` вошли два пласта изменений:
1. **Четыре целевых исправления стабильности** по диагностике логов 28.11.2026:
   - `app/src/main/java/app/ft/carlife/CarFinder.kt` — TTL-сохранение переключения роли (`roleRetryByPrefs`, `ROLE_RETRY_TTL_MS = 120_000L`) через `stop()` и пересоздание `CarFinder` для того же Bluetooth-адреса; также разрешён `discoverServices()` при затяжном поиске известного имени (`wantsServices()` после `NARROW_AFTER_MS`, при `busyStreak == 0` и `pick(_peers.value) == null`), плюс добавлен `intentName()`.
   - `app/src/main/java/app/ft/aa/AaVideoDecoder.kt` и `app/src/main/java/app/ft/aa/AaSession.kt` — в `gaveUp()` инкрементируется `missed` и вызывается `onCodecError`; `AaSession` при зависании входящих видеокадров после сбоя декодера (`Phase.STREAMING`, фокус `PROJECTED`) запрашивает свежий кадр, а если за `2_000 мс` кадры не вернулись и пользователь/телефон не ушли в `NATIVE`, выполняет ограниченный цикл `NATIVE` -> `400 мс` -> `PROJECTED` (до 2 раз) для перезапуска энкодера Android Auto.
   - `app/src/main/java/app/ft/projection/SurfaceEncoder.kt` и `app/src/main/java/app/ft/projection/CarDisplay.kt` — добавлен `hasProducedOutput` (`firstOutputLogged.get()`); при `CodecException` у энкодера, уже выдававшего кадры, `CarDisplay` сначала один раз повторяет тот же `selectedCandidateIndex`, а не перескакивает сразу к следующему кандидату.
   - `app/src/main/java/app/ft/ui/car/CarScreen.kt` — исправлена ошибка компиляции для nullable `aa.phase` (`aa.phase?.name ?: "none"`).
2. **Унификация диагностического логирования** по `app/` и `server/` к формату `Человекочитаемое предложение | key=value`.

### Вопросы для независимого ревью кода (Codex):
1. **Машина состояний роли в `CarFinder.kt`:**
   - Не может ли `roleRetryByPrefs` (ключ `WeakHashMap<Prefs, PendingRoleRetry>`, TTL 120 с) утечь в тестах или сохраниться для другого автомобиля / при отключении `carP2pAutoRole`?
   - Корректно ли ведёт себя `beginBluetoothExchange` при переходе `previousBt.isBlank()` (после `stopFinder()`) vs смена BT MAC в рамках одной сессии?
   - Нет ли гонки или маскировки `busyStreak` в `wantsServices()` при длительном отсутствии цели?
2. **Восстановление видео AA в `AaVideoDecoder.kt` / `AaSession.kt`:**
   - Гарантирует ли `userRequestedNative` (и проверка `videoFocus.value`), что автоматический bounce `NATIVE -> PROJECTED` никогда не перехватит фокус, если пользователь нажал возврат в FT или телефон сам запросил `NATIVE` во время задержки `400 мс` / `2_000 мс`?
   - Корректно ли сбрасываются `videoStallWatch`, `videoStallRecoveries`, `videoStallResumeFrom` в `AV_START_INDICATION`, `stopVideo()`, `cleanup()` и при приходе новых кадров?
   - Что произойдёт, если `feedLocked` поймает `DEAD_OBJECT` первым — не пропадёт ли уведомление `onCodecError`, если `drainLoop` ещё не успел упасть?
3. **Повтор кандидата энкодера в `SurfaceEncoder.kt` / `CarDisplay.kt`:**
   - Сохраняется ли `retriedSameCandidate` в `stop()` ровно на время внутреннего `codecRecovering` и сбрасывается ли при внешнем `stop()` / повторном сбое?
   - Сохранены ли инварианты FPS-капа (`requestedFrameRate`, `frameRateCap`) и выравнивания `alignedStreamLimit`?
4. **Аудит массового рефакторинга логов (`d009733..main`):**
   - Не сломана ли нигде приватность логов (`showOtherDevicesInLogs`, `"omitted"`, `VehicleCoordinateLog`, `rawPayloadEnabled`)?
   - Не затронуты ли публичные API, протокольные значения, теги `DiagLog` или логика в каком-либо из изменённых файлов?

### Команды верификации:
```powershell
.\gradlew :app:testGithubDebugUnitTest
.\gradlew :app:assembleGithubRelease
```
(Локально с JDK17 в `.build-tools`: `powershell -NoProfile -ExecutionPolicy Bypass -File .\.build-tools\build-local.ps1 -Tasks :app:testGithubDebugUnitTest`)

---

## 2. Полные диагностические выводы по логам от 28.11.2026 (исходные данные для проверки)

Ниже — верифицированный разбор по первичным журналам OPPO PHY110 (Android 17 SDK 37, FT `4.1.4-custom` code 201) и 4 полным `bugreport` (`13:12:08`, `13:17:15`, `13:23:43`, `13:26:37`). См. также [`docs/DIAGNOSTIC-VERDICT-2026-11-28.md`](./DIAGNOSTIC-VERDICT-2026-11-28.md).

### А. Потеря картинки (`MediaCodec -32` в `13:12:13` и `13:17:45`)
- **Первопричина:** оба эпизода вызваны **гибелью и перезапуском общего vendor HAL `vendor-qti-media-c2-hal-1-0` (`media.hwcodec`) ровно в момент сбора `bugreport` (`dumpstate`)**, а не сбоем Wi-Fi Direct / CarLife.
- **Смена PID между всеми 4 bugreport** (`init.svc_debug_pid.vendor-qti-media-c2-hal-1-0` / `init.svc_debug_pid.wfdhdcphalservice`):
  - `13-12-08.zip` (стр. `388739, 388828`): `15662` / `15971`
  - `13-17-15.zip` (стр. `390567, 390656`): `29851` / `29849`
  - `13-23-43.zip` (стр. `358186, 358275`): `11010` / `11009`
  - `13-26-37.zip` (стр. `358264`): `19255` / `19254`
  - При этом `media.swcodec` (`2837`), `vendor-qti-media-c2audio-hal-1-0` (`2228`) и `wpa_supplicant` (`1280`) не перезапускались (поэтому `MEDIA_AUDIO` продолжал идти).
- **Эпизод #1 (`13:12:13.572–.573`):** `init: starting service 'bugreportd'` (`[34143.053162]`), далее `[34148.395..400]` (`13:12:13.562–.567`): `msm_vidc_kill_session` убивает `avcD_628`, `avcE_627`, `avcE_626` + `binder: cannot allocate buffer: vma cleared, target dead or dying` (`13-12-08.zip:188035–188151`), и в `13:12:13.572–.573` все 3 кодека (`gearhead` `c2.qti.avc.encoder`, `app.ft` `c2.qti.avc.decoder`, `app.ft` `c2.qti.avc.encoder`) получают `errcode=-32` (`DEAD_OBJECT`, `13-17-15.zip:1273574–1273576`).
- **Эпизод #2 (`13:17:45.409–.413`):** в **`13:17:45.365`** `dumpstate` снимает нативный стек `media.hwcodec` (`Waiting Channels: pid 15662`, `13-17-15.zip:304542`), затем `msm_vidc_kill_session` убивает `avcD_4`, `avcE_3`, `avcE_2` (`13-23-43.zip:189568–189687`), кодеки снова падают с `-32`.
- **Механизм `SIGSYS` подтверждён явно в следующих двух отчётах:**
  - `13-23-43.zip:328700–328709` -> `195451–195461` (`13:24:27`): сразу после `Waiting Channels` от `dumpstate` сервисы `wfdhdcphalservice` и `vendor-qti-media-c2-hal-1-0` получают `SIGSYS` и перезапускаются; то же в `13-26-37.zip:265695` -> `188569–188579` (`13:26:59`).
- **Поведение `gearhead`:** в дампе `CAR process` (`13-12-08.zip:1878600–1878836`, `13-17-15.zip:1892526–1892527`, `13-23-43.zip:1897588–1897624`) `gearhead` ловит `IllegalStateException` в энкодере, затем `CAR.WM : Frame stuck or lost in encoder!` и не пересоздаёт энкодер до `doHandleVideoFocusLoss` / `stopEncoding` (что и легло в основу фикса #3 в `AaSession.kt`).

### Б. Уход группы Wi-Fi Direct в `13:18:40.105`
- После `MD_MANUAL_DISCONNECT` (`13:18:35.212`, `ft.log:2042`) группу распустило **головное устройство по воздуху**: в `kiwi_v2` (`13-17-15.zip:832473–832683` и `13-26-37.zip:742915–743125`, `10:18:39.928` UTC = `13:18:39.928` UTC+3) принят `Deauth RX: vdev 2 from 66:fe:15:**:**:e5 ... reason 3 (REASON_DEAUTH_NETWORK_LEAVING)` — идентично нормальному завершению в `13:11:37.210`.

### В. Сопоставление 3 успехов и 3 провалов Wi-Fi Direct
- **3 успеха (`13:09:41` FRESH, `13:11:41` REINVOKE, `13:16:18` FRESH):** все `ownerIntent=0`, роль Android `GroupClient`, 5 ГГц (`5745` / `5785` MHz). При обоих `FRESH` ГУ уже было `owner=true`; при успешном `REINVOKE` `13:11:41` после `P2P invitation response <--- OTA` драйвер перешёл в `GO negotiation completed` -> `send_vdev_start_cmd_tlv: freq 5785` -> `SUCCESS`.
- **3 провала (`13:18:45` REINVOKE, `13:22:28` REINVOKE, `13:25:11` FRESH):** все `ownerIntent=0`, `CANCEL ~60s`, `freq=0`.
  - Гипотеза о «молчащем ГУ / локальном `-1` таймауте» **опровергнута**: в провале #4 (`13-26-37:181442`) и #5 (`13-26-37:184724`) телефон получил реальный `P2P invitation response <--- OTA`, а в #6 (`13-26-37:187046`) — `Provision discovery response <--- OTA`.
  - Но во всех трёх случаях вместо `vdev_start` на 5 ГГц драйвер `kiwi_v2` входил в **`[P2P State]Inactive state to GO negotiation progress state`** и застревал до `CANCEL_CONNECT` (`60s`), а после отмены ГУ отвечало на `Provision discovery request`.
  - **Что не хватает в текущих логах и нужно добрать в следующем тесте на авто** (включив `Verbose logging` Wi-Fi + `logd` 4–8 МБ и **не** снимая `bugreport` во время видео): статусы `wpa_supplicant` (`P2P-INVITATION-RESULT status=...`, `P2P-GO-NEG-FAILURE`), TX/RX кадры `GO Negotiation Req/Rsp/Confirm` и сравнительный прогон с перезапуском CarLife на ГУ vs без него (проверить, уходит ли провал после фикса `ownerIntent = 0 -> 15`).

### Проверка повторного подключения CarLife на машине, 4.1.6-custom (203)

1. Включить подробный журнал Wi-Fi на телефоне. Зафиксировать время таймаута Wi-Fi Direct, после которого CarLife не подключился.
2. Оставить CarLife открытым на головном устройстве и повторить подключение. Записать время попытки, значение `ownerIntent`, образовалась ли группа и появилось ли изображение CarLife.
3. После такого же таймаута перезапустить только CarLife на головном устройстве и повторить подключение с теми же настройками телефона. Записать те же данные. Если таймаут больше не воспроизводится, отметить это отдельно.
4. Сопоставить обе попытки по времени в журналах FT и Wi-Fi. Проверить, был ли повтор с `ownerIntent=15` после `0`, на какой попытке образовалась группа и потребовался ли перезапуск CarLife. Если группа не образовалась, сохранить статус переговоров из `wpa_supplicant`, когда он доступен. Снимать `bugreport` после завершения видеосеанса.
