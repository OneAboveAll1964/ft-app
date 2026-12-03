# Независимая диагностика журналов FT / Android / CarLife / Wi-Fi Direct (28.11.2026, UTC+3)

Источники в локальном каталоге `.build-tools/diag-20261128/` (не коммитятся в git):
- `ft.log` (FT 4.1.4-custom, code 201; телефон OPPO PHY110, Android 17 SDK 37, QTI SM8650, `PHY110_17.0.0.100(CN01)`)
- `android-bugreport-events.txt`, `android-wifip2p.txt`, `android-wifi.txt`, `android-mediacodec.txt`, `android-bluetooth-rfcomm.txt`, `android-bluetooth.txt`, `android-dropbox-index.txt`, `android-ft-exit-info.txt`
- Первичные архивы `bugreport-PHY110-UKQ1.231108.001-2026-11-28-13-12-08.zip`, `-13-17-15.zip`, `-13-23-43.zip`, `-13-26-37.zip`
- Исходные отчёты `FT-report-OPPO-PHY110-20261128-131829.zip`, `-132623.zip`, `-132842.zip`

---

## 1. Потеря картинки (`MediaCodec -32` в `13:12:13` и `13:17:45`)

**Вердикт (высокая уверенность):** оба эпизода потери видео вызваны **гибелью и перезапуском общего vendor HAL процесса `vendor-qti-media-c2-hal-1-0` (`media.hwcodec`) ровно в момент сбора Android `bugreport` (`dumpstate`)**, а не сбоем Wi-Fi Direct, P2P или CarLife.

### Первичные доказательства
1. **Смена PID `vendor-qti-media-c2-hal-1-0` и `wfdhdcphalservice` между всеми 4 bugreport** (`init.svc_debug_pid.vendor-qti-media-c2-hal-1-0` / `init.svc_debug_pid.wfdhdcphalservice`):
   - `13-12-08.zip` (стр. `388739, 388828`): `15662` / `15971`
   - `13-17-15.zip` (стр. `390567, 390656`): `29851` / `29849`
   - `13-23-43.zip` (стр. `358186, 358275`): `11010` / `11009`
   - `13-26-37.zip` (стр. `358264`): `19255` / `19254`
   - При этом `media.swcodec` (`2837`), `vendor-qti-media-c2audio-hal-1-0` (`2228`) и `wpa_supplicant` (`1280`) не меняли PID ни в одном из 4 отчётов. Поэтому аудиопоток (`MEDIA_AUDIO`) продолжил идти (~50 с до `MD_MANUAL_DISCONNECT` в `13:18:35.212`, `ft.log:2042, 2048`).
2. **Эпизод #1 (`13:12:13.572–.573`):**
   - `13-17-15.zip`, стр. `174291`: `[34143.053162] init: starting service 'bugreportd'` (~`13:12:08.22` UTC+3, калибровка по `174414`: `[34147.729257][10:12:12.896381 UTC] kiwi_v2`).
   - `13-12-08.zip`, стр. `188021–188033` (`[34148.204..369]`, `13:12:13.37–.53`): серия завершений `crash_dump64`, `vendor.qti.came`, `vendor.qti.hard`.
   - `13-12-08.zip`, стр. `188035–188151` (`[34148.395..400]`, `13:12:13.562–.567`): ядро убивает аппаратные сессии `avcD_628`, `avcE_627`, `avcE_626` (`msm_vidc_kill_session: killing session`) и фиксирует `binder: cannot allocate buffer: vma cleared, target dead or dying`.
   - `13-17-15.zip`, `MediaMetrics`, стр. `1273574–1273576`: в `13:12:13.572–.573` все три кодека (`com.google.android.projection.gearhead` `c2.qti.avc.encoder`, `app.ft` `c2.qti.avc.decoder`, `app.ft` `c2.qti.avc.encoder`) одновременно получают `errcode=-32` (`DEAD_OBJECT`).
   - `13-12-08.zip`, стр. `188313, 188322` (`[34149.218..527]`): `media.hwcodec` (`15662`) и `wfdhdcphalservice` (`15971`) поднимаются заново.
3. **Эпизод #2 (`13:17:45.409–.413`):**
   - `13-17-15.zip`, стр. `304542, 304588`: ровно в **`13:17:45.365`** `dumpstate` снимает нативный стек `media.hwcodec` (`----- Waiting Channels: pid 15662 at 2026-11-28 13:17:45.365557051+0300 -----`) и в `13:17:45.397` — `pid 15971`.
   - `13-23-43.zip`, стр. `189568–189687, 189721–189724` (`[34480.228..313]`, `13:17:45.396–.480`): ядро убивает `avcD_4`, `avcE_3`, `avcE_2` (`msm_vidc_kill_session`), binder возвращает `send failed reply` процессам `8710:26987` и `5700:26835` (`app.ft`), а `wfdhdcphalservice` (`29849`) и `vendor-qti-media-c2-hal-1-0` (`29851`) уже перезапущены (`34480.313` и `34481.161`).
   - `13-17-15.zip`, `MediaMetrics`, стр. `1273746–1273748`: в `13:17:45.409–.413` те же 3 кодека получают `-32`.
4. **Прямое подтверждение механизма `SIGSYS` в следующих двух bugreport:**
   - `13-23-43.zip`, стр. `328700, 328709` (`Waiting Channels: pid 29849` в `13:24:27.434`, `pid 29851` в `13:24:27.440`) -> стр. `195451–195461` (`[34882.270..299]`): `init: Service 'wfdhdcphalservice' (pid 29849) received SIGSYS` и `init: Service 'vendor-qti-media-c2-hal-1-0' (pid 29851) received SIGSYS` -> перезапуск как `11009` и `11010`.
   - `13-26-37.zip`, стр. `265695` (`Waiting Channels: pid 11010 at 2026-11-28 13:26:59.489508975+0300`) -> стр. `188569–188579` (`[35034.319..348]`): аналогичный `SIGSYS` -> перезапуск как `19254` и `19255`.
5. **Поведение Android Auto (`gearhead`) после `-32`:**
   - В дампе `CAR process` (`13-12-08.zip`, стр. `1878600–1878611, 1878835–1878836`; `13-17-15.zip`, стр. `1892526–1892527`; `13-23-43.zip`, стр. `1897588–1897624`) `gearhead` фиксирует `CAR.MEDIA.VIDEO : media encoder error` / `CAR.VIDEO : video encoder returned error java.lang.IllegalStateException` (в 13:17: `Pending dequeue output buffer request cancelled`), затем `CAR.WM : Frame stuck or lost in encoder!` — **`gearhead` не пересоздаёт энкодер** до получения `doHandleVideoFocusLoss` / `stopEncoding` при ручном отключении (`13:14:43.550`).

---

## 2. Снятие старой группы Wi-Fi Direct (`13:18:40.105`)

**Вердикт (высокая уверенность):** группу распустило **головное устройство по воздуху** кадром `802.11 DEAUTH` с кодом причины `3` через ~4.7 с после отправки `MD_MANUAL_DISCONNECT` (`13:18:35.212`, `ft.log:2042`).

- В `KERNEL LOG` драйвера `kiwi_v2` (штампы в UTC, `+3 ч` = местное время):
  - `13-17-15.zip` стр. `832473–832683` и `13-26-37.zip` стр. `742915–743125` (`10:18:39.928` UTC = `13:18:39.928` UTC+3):
    - `DEAUTH frame allowed: da: 7e:27:a1:**:**:ce, sa: 66:fe:15:**:**:e5, bssid: 66:fe:15:**:**:e5`
    - `Deauth RX: vdev 2 from 66:fe:15:**:**:e5 for 7e:27:a1:**:**:ce RSSI = -35 reason 3`
    - `p2p0(vdevid-2): 7e:27:a1:**:**:ce disconnect 66:fe:15:**:**:e5 cmid 0xd020007 src 6 reason:3 REASON_DEAUTH_NETWORK_LEAVING vendor:0`
  - Симметрично при завершении первой сессии в `13:11:37.210` (`13-12-08.zip`, стр. `846140–846340`): `Deauth RX ... from 66:fe:15:**:**:e5 ... reason 3 (REASON_DEAUTH_NETWORK_LEAVING)`.
  - Последовательность на Android: `13:18:39.936 onInterfaceLinkStateChanged(p2p0, false)` -> `13:18:40.000 onInterfaceAddressRemoved(192.168.49.25/24, p2p0)` -> `13:18:40.105 P2P_GROUP_REMOVED_EVENT sender=null(-1)` (`GroupCreatedState -> InactiveState`, `android-bugreport-events.txt:68`).

---

## 3. Сопоставление 3 успехов и 3 провалов Wi-Fi Direct

1. **Успех #1 (`13:09:41.123`, `FRESH`, `5116 ms`):** peer `owner=true` (`group up`), `ownerIntent=0`, `netId=5`, `GroupClient`, `5745 MHz` (`ft.log:113–129`; `android-wifip2p.txt:129, 136`). В `kiwi_v2` (`13-12-08:185882–186027`): `Provision discovery response <--- OTA`, затем WPS join (`wps 1`, после 1-го `FAILURE reason 8` повтор `13:09:45.210` успешен), затем WPA2-PSK (`akm 0x2`, `wps 0`) -> `SUCCESS`.
2. **Успех #2 (`13:11:41.485`, `REINVOKE`, `1268 ms`):** peer `owner=false`, `ownerIntent=0`, `netId=5`, `GroupClient`, `5785 MHz` (`ft.log:715–733`; `android-wifip2p.txt:130, 137`). В `kiwi_v2` (`13-12-08:187389–187433, 847844`): `P2P invitation request ---> OTA`, `13:11:41.560 P2P invitation response <--- OTA` -> `GO negotiation completed state` -> через 1 с (`13:11:42.556`) `send_vdev_start_cmd_tlv: vdev_id 2 freq 5785`, `akm 0x2 wps 0` -> `SUCCESS`.
3. **Успех #3 (`13:16:18.162`, `FRESH`, `4327 ms`):** peer `owner=true` (`group up`), `ownerIntent=0`, `netId=7`, `GroupClient`, `5745 MHz` (`ft.log:1302–1321`; `android-wifip2p.txt:131, 138`). В `kiwi_v2` (`13-17-15:809981–811517`): 8-way handshake -> WPS deauth -> `vdev 2 freq 5745` -> `Associated with BSS` -> `P2P Client Connection Completed`.
4. **Провал #4 (`13:18:45.698`, `REINVOKE`, `CANCEL 60107 ms`, `freq=0`):** peer `owner=false`, `ownerIntent=0` (`ft.log:2147–2150`; `android-wifip2p.txt:132`).
   - **Опровержение гипотезы локального `-1` таймаута:** за 26 мс до `P2P_INVITATION_RESULT_EVENT` (`13:18:46.298`, `android-bugreport-events.txt:77`) драйвер получил реальный **`P2P invitation response <--- OTA from 66:fe:15:**:**:e5`** (`10:18:46.272068` UTC, `13-26-37:181442`).
   - В отличие от успеха #2, `vdev_start` на 5 ГГц не начался; вместо этого через `124 мс` (`10:18:46.396034`, `13-26-37:181444`) драйвер вошёл в **`[P2P State]Inactive state to GO negotiation progress state`** и застрял до `CANCEL_CONNECT` (`13:19:45.806`). В `13-17-15:1738792–1738810` в `mGroups` ещё была persistent-группа `DIRECT-vW-Android_2e61`, `isGO: false`, `status: 4`, `networkId: 7`.
5. **Провал #5 (`13:22:28.503`, `REINVOKE`, `CANCEL 60036 ms`, `freq=0`):** peer `owner=false`, `ownerIntent=0` (`ft.log:2450, 2467–2468`; `android-wifip2p.txt:133`). Тот же паттерн в `kiwi_v2` (`13-26-37:184724–184726`): `10:22:30.128114 P2P invitation response <--- OTA` -> через `122 мс` (`10:22:30.250486`) **`[P2P State]Inactive state to GO negotiation progress state`**, далее без `vdev_start`/`Auth`/`Assoc`. Между `13:20:03` и `13:26:08` запись `netId=7` исчезла из `mGroups` (`numPersistentGroup=3`, `13-23-43:1742818–1742889`).
6. **Провал #6 (`13:25:11.226`, `FRESH`, `CANCEL 60035 ms`, `freq=0`):** peer `owner=false`, `ownerIntent=0` (`ft.log:2638–2641`; `android-wifip2p.txt:134`). В `13-26-37:187046–187048`: `10:25:11.888125 Provision discovery response <--- OTA from 66:fe:15:**:**:e5` (за 8 мс до `P2P_PROV_DISC_PBC_RSP_EVENT`, `android-bugreport-events.txt:135`) -> через `50 мс` (`10:25:11.938754`) **`[P2P State]Inactive state to GO negotiation progress state`**, снова без `GO negotiation completed`, `vdev_start`, `Auth`/`Assoc`.
7. **Ответы ГУ после всех трёх таймаутов:** в `13:19:45.852`, `13:23:30.042` (после 3 TX `Provision discovery request ---> OTA`, первый с `NO_ACK`, `13-26-37:759387–759780`) и `13:26:12.603` ГУ отвечало `Provision discovery response <--- OTA`. Радио P2P на ГУ работало, но три попытки подряд останавливались именно в **`GO negotiation progress`**.

### Ограничение текущих данных и что нужно на следующем воспроизведении
В `android-wifi.txt:1–2` выключен подробный лог Wi-Fi (`Verbose logging is off`, `mVerboseLoggingLevel 0`), а буфер logcat (`256 KiB`) перетёрся. Поэтому в сохранённых архивах нет числовых статусов `wpa_supplicant` (`P2P-INVITATION-RESULT status=...`, `P2P-GO-NEG-FAILURE`) и TX/RX-подробностей кадров `GO Negotiation Req/Rsp/Confirm` (буфер `D:P2P` `cnss` покрывает только хвост с `10:22:57`).

На следующее воспроизведение (включив в настройках разработчика **подробный журнал Wi-Fi** + буфер `logd` 4–8 МБ, **без** запуска `adb bugreport` во время активного видео):
1. `wpa_supplicant`: `P2P-INVITATION-RESULT status=...` и `P2P-GO-NEG-FAILURE` / `P2P-GO-NEG-SUCCESS`.
2. `kiwi_v2`: `GO negotiation request/response/confirm` и статус `wma_process_mgmt_tx_completion` (`COMPLETE_OK` vs `COMPLETE_NO_ACK`).
3. Контрольный опыт без правок кода с равной паузой после провала: (А) без перезапуска CarLife на ГУ vs (Б) с перезапуском CarLife/Wi-Fi Direct только на ГУ — появляется ли снова `owner=true` (`group up`) или завершается ли `GO-NEG` без сброса OPPO.
