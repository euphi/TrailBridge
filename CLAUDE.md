# TrailBridge -- Projektkontext für Claude Code

(App-Name/Package wurden von "BikeNavRelay"/`com.euphi.bikenavrelay` auf
"TrailBridge"/`com.euphi.trailbridge` umbenannt -- Grund: "OsmAnd" durfte laut
OsmAnds Markenrichtlinie nicht im Namen stehen, und "TrailBridge" trifft es
auch besser. Das lokale Ordner-Verzeichnis heißt weiterhin `BikeNavRelay`,
siehe Hinweis unten bei "Build".)

Android-Companion-App, die OsmAnds Turn-by-Turn-Navigation per BLE an den
[TRGB-BikeComputer](https://github.com/euphi/TRGB-BikeComputer) (ESP32)
weiterreicht -- als Ersatz für Komoots eingestellten BLE-Navigationsdienst.

**Vor jeder Änderung lesen:** [`README.md`](README.md) (Projektüberblick,
Testen), [`BUILD.md`](BUILD.md) (Setup/Build) und [`PROTOCOL.md`](PROTOCOL.md)
(das BLE-Wire-Format -- verbindlicher Vertrag zwischen App und Firmware,
nicht auf eigene Faust ändern).
[`PROTOCOL.en.md`](PROTOCOL.en.md) ist die englische Übersetzung -- **bei jeder
Änderung an `PROTOCOL.md` mitziehen**. Ebenso haben README, BUILD, FDROID, ROADMAP, DESIGN,
FIRMWARE-OVERVIEW, BROUTER-VOICEHINTS und LANE-COUNT-BUG eine `*.en.md`-Fassung, die
mitzuziehen ist. Beide erscheinen auf der Doku-Seite
<https://euphi.github.io/TRGB-BikeComputer/trailbridge/PROTOCOL/> (wird im
BikeComputer-Repo gebaut, das die beiden Dateien beim Bauen von hier kopiert).
Für alles an der Oberfläche zusätzlich [`DESIGN.md`](DESIGN.md): die App
folgt dem Rim-&-Ridge-Designsystem des BikeComputers (Farb-Tokens `rr_*`,
Stile `TB.*`, drei Schriften) -- keine Hex-Werte oder Fremdschriften im Layout.

## Stand

Was offen und geplant ist, steht in [`ROADMAP.md`](ROADMAP.md) -- die Roadmap
für TrailBridge liegt hier, nicht im BikeComputer-Repo (dessen
`doc/ROADMAP.md` führt die Firmware-Seite).

- **Meilenstein 1 (fertig):** `OsmAndLink.java` -- Bindung an OsmAnds AIDL-API
  (`net.osmand.aidl.OsmandAidlServiceV2`), Polling von `getAppInfo()`.
- **Meilenstein 2 (fertig):** `BikeComputerGattServer.java` +
  `NavFrameEncoder.java` -- BLE-GATT-Server (Peripheral-Rolle), TLV-Protokoll
  nach PROTOCOL.md, Indicate statt Poll.
- **Meilenstein 3 (fertig, Stand 2026-09-16):** Firmware-Seite. Das
  TRGB-BikeComputer-Repo liegt NICHT in diesem Ordner -- separat unter
  `https://github.com/euphi/TRGB-BikeComputer` geklont. Dort ist
  `src/BLEDevices.cpp`/`.h` vom alten Komoot-Parser bereits auf einen
  TLV-Parser nach PROTOCOL.md umgestellt (Commits `faefff4`, `c6d6277`),
  inklusive Indicate-Subscribe und Icon-Tabelle für die Manöver-Codes, sowie
  Parsing/Logging des GPS-Positions-Service (Commit `cf64345`) -- lief
  parallel zur App-Arbeit hier, unabhängig entstanden. Bekannte Lücken laut
  TRGB-BikeComputer-README: BLE-Adresse von TrailBridge wird nicht
  fest gepinnt (Android-Peripherals rotieren die Adresse), kein manueller
  Wechsel der Nav-Anzeige.

- **Meilenstein 4 (in v0.5.0, Stand 2026-10-15):**
  GPX-Import + eigene Navigation (`GpxParser`, `TurnDetector`,
  `RouteNavigator`) und Höhenprofil als dritter BLE-Service
  (`ElevationProfile`, `ProfileFrameEncoder`, PROTOCOL.md "Höhenprofil-
  Service"). Firmware-Seite: `ClimbProfile`/`ClimbMonitor` im
  TRGB-BikeComputer-Repo (auf `main`). Seit 2026-10-04 geht das Profil immer
  raus (rollendes Fenster der Strecke voraus, Tag `FLAGS`/`ROLLING`), ein
  Anstieg darin wird angesagt. JVM-Tests unter
  `app/src/test`.
  **Testfahrt** (`RoutePlayer`, `RouteProfileView`, Panel in `MainActivity`):
  spielt die GPX als Fake-GPS-Position samt simulierter Sensorwerte ab
  (Speed aus GPX-Zeit oder berechnet; Puls/Trittfrequenz aus der GPX oder
  emuliert; dazu Höhe als Barometer-Ersatz -- der BC rechnet die Steigung selbst --
  und Leistung). Dafür fünf neue optionale Tags im Positions-Service (0x09-0x0D:
  Puls, Trittfrequenz, `SIM_FLAGS`, Höhe in dm, Leistung; PROTOCOL.md "Sensorwerte und
  Simulationsmodus") -- die Simulation ist immer gekennzeichnet, ohne Flag ist
  alles echt (so bleibt Platz für später von TrailBridge weitergereichte
  echte Sensoren, noch nicht gebaut). Firmware-Seite: Parser +
  `SimSensors::feedFromTrailBridge()` im TRGB-BikeComputer-Repo (auf `main`),
  nur der BC_SIM-Build speist ein. Bisher nur mit Testfahrt und
  Simulator-Build getestet; GPX-Navigation und Profil seit 2027-01-01 auch auf einer echten Fahrt.

- **Abseits der Route** (`RouteNavigator`, `RouteDrift`): ab 50 m immer, ab 25 m, wenn der Abstand je
  gefahrenem Meter wächst (nicht nach Fahrtrichtung: sanfte Kurven liegen lange unter 20 Grad). Neben
  der Route (Parallelweg) bleiben die Hinweise. Werte an sechs echten Fahrten abgeglichen; wer sie
  ändert, spielt wieder Aufzeichnungen durch `onFix()`.

- **Verlauf der Route voraus** (Tag `COURSE` 0x0F im Nav-Frame): `CourseAhead` (reine Geometrie, 200 m,
  vom Fahrer aus gesehen), in `RouteNavigator` und für OsmAnd in `OsmAndCourse` (nur wenn die
  Reststrecken zusammenpassen; am 2027-01-01 lagen sie 74 m auseinander, höchstens 134). Gezeichnet
  wird auf dem BikeComputer, samt Abbiegepfeilen an ihrer Stelle auf der Linie.

- **Streckenübersicht (in v0.5.0, Stand 2026-10-15):** vierter
  BLE-Service, nur lesbar (`RouteOverview`, `OverviewFrameEncoder`, PROTOCOL.md
  "Streckenübersicht-Service"): Ziel, Wegpunkte (`wpt` der GPX, `GpxRoute.waypoints`)
  und Anstiege voraus. Änderungssignal ist der Tag `OVERVIEW_REVISION` (0x0E) im
  Nav-Frame; Entfernung und Zeit rechnet die Firmware aus dem Nav-Frame und den
  Ankern der Übersicht. Die Restzeit kommt aus den Zeitstempeln der GPX, wenn sie
  welche hat (`RouteTimes`), sonst aus der aktuellen Geschwindigkeit. Nur mit
  Unit-Tests geprüft. Firmware-Seite auf `main` im TRGB-BikeComputer-Repo
  (`RouteOverview`/`RouteMonitor`, Screen `RimRidgeRoute`), auf einer Fahrt empfangen (2027-01-01) --
  Referenz in [`FIRMWARE-OVERVIEW.md`](FIRMWARE-OVERVIEW.md).

- **Geplante Routen (in v0.5.1-rc1, Stand 2026-10-23):** Auto-Download vom
  BikeLog-Dienst des BikeComputers (`PlannedRouteClient`, `PlannedRouteSettings`, Logik
  in `TrailBridgeService.checkPlannedRoute()`): beim Start und alle 15 min, nur ohne
  Navigation/Testfahrt; lädt wie eine von Hand geöffnete GPX (nicht gestartet), meldet per
  Benachrichtigung und bestätigt per `POST .../fetched?revision=`. Kein Token (Zugriff über
  das Netz begrenzt), kein Redirect, max. 20 MB + SHA-256. Die Route geht außerdem per
  AIDL `importGpx` in OsmAnds Track-Liste, und "In OsmAnd starten" ruft `navigateGpx`
  (`passWholeRoute=true`, sonst gilt eine Rundstrecke am Start als erreicht; die Dateien
  gehen per FileProvider, ein Roh-String sprengt bei langen Tracks den Binder-Puffer).
  `navigateGpx` nur, wenn OsmAnds Karte sichtbar ist (`AppInfoParams.isMapVisible()`, `OsmAndStarter`):
  OsmAnd startet seinen Standortdienst nur im Vordergrund, sonst fehlt ihm bei dunklem Display die
  Position. Die Activity holt OsmAnd dafür vorher per Launch-Intent nach vorn.
  Vertrag und Gegenstück: `doc/LOGSERVICE.md` ("Routes for TrailBridge") im
  BikeComputer-Repo. Erste Netzwerk-Funktion der App (`INTERNET`, Klartext-HTTP erlaubt).

## Verifizierte Fakten, die beim Weiterbauen wichtig sind

- Alle `net.osmand.aidlapi.*`-Dateien unter `app/src/main/{aidl,java}/` sind
  1:1 aus dem offiziellen `osmandapp/OsmAnd`-Repo (Verzeichnis `OsmAnd-api`)
  übernommen -- NICHT als "unser Code" behandeln, nicht ungefragt umschreiben.
  Eine Korrektur war nötig und ist absichtlich: fehlender
  `android.view.KeyEvent`-Import in `IOsmAndAidlCallback.aidl`.
- Die `turnInfo`-Bundle-Keys (`next_turn_type`, `after_nextturn_type` ohne
  Unterstrich, etc.) sind aus OsmAnds `ExternalApiHelper.java` verifiziert,
  siehe Kommentare in `OsmAndLink.java`. Nicht aus Vermutung ändern, sondern
  gegen die OsmAnd-Quelle prüfen (`osmandapp/OsmAnd`, Datei
  `OsmAnd/src/net/osmand/plus/helpers/ExternalApiHelper.java`).
- Die Anstiegs-Kriterien (Fuß 3 m auf 100 m; Gipfel bei > 30 m Gefälle oder
  2 km ohne 0,5 % Steigung) stehen doppelt: in `ElevationProfile.java` und als
  Standardwerte in `ClimbProfile.h` (`Climb::Config`) der Firmware, die Fuß und
  Gipfel im gesendeten Profil selbst sucht. Nur gemeinsam ändern (PROTOCOL.md
  "Was ein Anstieg ist").
- Rollenverteilung ist bewusst: Handy = BLE-Peripheral/-Server,
  BikeComputer = BLE-Central/-Client (wie bei Komoot). Nicht umdrehen, ohne
  vorher mit mir (dem Nutzer) Rücksprache zu halten -- betrifft auch die
  bestehende Verbindungslogik in `BLEDevices.cpp` für die anderen
  Sensoren (HR, CSC, Forumslader).

## Sprachen & Berechtigungen

- UI-Texte stehen ausschließlich in `res/values/strings.xml` (Englisch,
  Default) und `res/values-de/strings.xml` (Deutsch, wenn das Handy auf
  Deutsch steht) -- keine Texte im Java-Code oder Layout, beide Dateien
  gleichzeitig pflegen. Statusarten werden nicht am Text erkannt
  (`OsmAndLink.Status`), Texte für den BikeComputer kommen über `RouteTexts`.
- Pflicht zum Start sind nur die Bluetooth-Berechtigungen (ab API 31).
  Standort (nur GPS/GPX-Navigation) und Benachrichtigungen sind optional;
  `TrailBridgeService.onStartCommand` startet `GpsLink` nach, sobald der
  Standort erteilt ist.

## Lizenz & F-Droid

Lizenz ist GPL-3.0-or-later (vorher MIT) -- zwingend, weil die
`net.osmand.aidlapi`-Dateien aus dem GPLv3-OsmAnd-Repo stammen. Die App soll
auf F-Droid: keine proprietären Abhängigkeiten, kein Tracking, keine
Binärdateien einchecken. Versionsschema und Release-Ablauf in
[`FDROID.md`](FDROID.md).

## Build

Kein Gradle-Wrapper -- System-Gradle nutzen. Kompletter Ablauf inkl.
Versions-Kompatibilität in BUILD.md. Kurzform, wenn die Umgebung schon
steht:

```bash
cd app  # falls du direkt im BikeNavRelay-Root bist, weglassen
cd ..
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Programmiersprachen-Präferenz

Java für Android (durch die Plattform vorgegeben -- BLE-Peripheral/GATT-Server
und AIDL-Binding gehen praktisch nur nativ). Für das ESP32-Firmware-Teil
(Meilenstein 3): C++/PlatformIO, wie im bestehenden TRGB-BikeComputer-Repo.
