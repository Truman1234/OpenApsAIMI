# Projektstatus OpenApsAIMI (Fork Truman1234)

Stand: 07.12.2026. Diese Datei wird bei jedem Projektfortschritt aktualisiert.
Die öffentliche Fassung enthält keine Gesundheitsdaten.

## Inhalt
1. Überblick
2. Branches
3. Prioritäten
4. To-dos Apple Watch
5. To-dos Libre 3 auf dem iPhone
6. To-dos iPhone-App (sonstige)
7. To-dos AIMI-Tuning
8. To-dos Live Activities und Widgets (iOS)
9. Offene Entscheidungen
10. Später und Backlog
11. Zuletzt erledigt
12. Quellen

---

## 1. Überblick

| Bereich | Stand |
|---|---|
| Upstream | `MTR93600/OpenApsAIMI`, Branch `kmp-aimi-migration-study`. Täglicher Check um 7:33 Uhr (Berlin), nur lesend. Seit 06.12. hat der Upstream nur noch 8 Branches; `dev_OAPSAIMI` zeigt dort jetzt auf denselben Stand wie `kmp-aimi-migration-study`, `dev_OAPSAIMI_Libre3` ist gelöscht. |
| Arbeitsbranch | `kmp-aimi-migration-study_libre3_ios`, Stand nach PR #22: Upstream vom 06.12.2026 (`3782a31a3b`), Merge `6dcf89d840`. |
| Builds | Android `./gradlew :app:assembleFullDebug` OK, iOS (Xcode, Target AAPS) OK, am 04.12.2026. |
| Checkouts auf dem Mac | `kmp` (Android Studio) und `OpenAPSAIMI` (Xcode). Beide haben den Remote `upstream`. |

## 2. Branches

| Branch | Zweck | Stand |
|---|---|---|
| `kmp-aimi-migration-study_libre3_ios` | Hauptarbeitsbranch (Libre 3 iOS, Watch gemergt) | Upstream 06.12. eingemergt (PR #1, #12, #22) |
| `kmp-aimi-migration-study_xdrip4ios_bgsource_watch` | Watch-App, bleibt eigenständig bis die App fertig ist | `425569d0b4`, in den Arbeitsbranch gemergt (`67a6570ce5`) |
| `aimi-rising-target-floor` | Neue Einstellung Ziel-Untergrenze im Anstieg | Commit `e2a0341a79`, am 06.12. in den Arbeitsbranch gemergt und gepusht (`90160bbb7f`) |
| `kmp-aimi-migration-study` (Fork) | Spiegel des Upstream | zuletzt am 04.12. per Fast-Forward nachgezogen (Stand 03.12.); Nachziehen macht Chris selbst |
| `claude/projektstatus-2026-12-04` | Diese Statusdatei | PR #2 |
| `claude/watch-stats-page` | Watch-Statistik-Seite (W-2) | PR #4 in den Watch-Branch, per PR #7 in den Arbeitsbranch gemergt (05.12.) |

## 3. Prioritäten

Entschieden am 04.12.2026: **zuerst die Watch- und Libre-Punkte, danach der Ausbau der Live Activity.** Geändert am 05.12.2026: Watch-Statistik (W-2) und Live-Activity-Inbetriebnahme (LA-W4) laufen parallel.

Empfohlene Reihenfolge:
1. W-1 Ketonwert auf der iPhone-DKA-Seite prüfen (nur Test).
2. L-1 Libre-3-Nachtlog zu Korrektur D auswerten.
3. T-1 Floor-Branch bauen, Wert setzen, Notiz setzen.
4. T-2 Tuning-Vergleich am Sonntag 06.12., 9 Uhr.
5. ~~W-2 Watch-Statistik-Seite (6.7)~~: erledigt am 06.12.
6. L-3 Libre-Backfill Stufe 2.
7. L-4 und L-5 Backfill Stufen 3 und 4.
8. W-3 bis W-8 restliche Watch-Punkte.
9. LA-W7 ff. Ausbau Live Activity und Widgets (LA-W4 bis W6 erledigt, LA-W8/W9 gemergt (PR #17), LA-W7 zurückgestellt, LA-W10 großes Widget wie iAPS geprüft).
10. I-1 ff. übrige iPhone-Punkte.

---

## 4. To-dos Apple Watch

Plan im Repo: `docs/kmp-migration/apple-watch-app.md` (Phase 6) und `docs/kmp-migration/apple-watch-complications.md`.
Grundsätze: watchOS 26 oder neuer, nur Target AAPS (nicht AAPS2), bei DKA `CRITICAL` entscheidet das iPhone, keine manuelle Temp-Basalrate und kein Bolus per Siri von der Uhr.

### W-1 Ketonwert auf der iPhone-DKA-Seite testen (6.4)
- Status: gebaut und gemergt (`67a6570ce5`). Auf der Uhr bestätigt, auf dem iPhone noch nicht.
- Zu tun: Xcode-Build mit Stand `67a6570ce5` oder neuer. In AIMI > DKA protection bis zum Keton-Abschnitt scrollen.
- Erwartet: direkt über dem Eingabefeld „Last ketone value: … Counts until …“ oder „No ketone value in the last 4 hours.“ (`PreferenceInfoItem`).
- Fertig, wenn: der Hinweis auf jedem Weg zur Seite (Menü, DKA-Mitteilung, Suche) erscheint.

### W-2 Statistik-Seite auf der Uhr (6.7)
- Status: gebaut am 05.12., PR #4 am 05.12. in den Watch-Branch gemergt (`cc0ecf29d7`), per PR #7 auch im Arbeitsbranch (`2310b40d5b`). Am 05.12. gebaut, die Seite lädt auf der echten Uhr. **Erledigt am 06.12.:** Chris hat die Werte mit der AAPS-Statistik auf dem iPhone verglichen, sie passen.
- Nachtrag 05.12.: Die Detailseite zeigte „Basal 11,50 U/h“. Das war die TBR des iPhone-Loops (virtuelle Pumpe), keine Fehlanzeige. Jetzt getrennt: „TBR 11,50 U/h · 520 %“ und „Profile basal“ darunter (`Status.tempBasalRate`, `profileBasalRate`), PR #8 (Watch-Branch) und PR #10 (Arbeitsbranch), gemergt, ungebaut.
- Inhalt: neue dritte Seite (nach Details, vor Geräte-Alter).
  - TIR heute und 7 Tage als farbiger Balken (tief rot, im Bereich grün, hoch gelb), dazu Prozent tief/hoch, Ø BZ und CV.
  - TDD der letzten 7 Tage als Balkendiagramm (Basal blau, Bolus orange, gestapelt), Durchschnitt als gestrichelte Linie, heute und Ø als Zahl.
- Technik: neue Nachrichten `ActionStatsRequest` (Uhr fragt, nur lesend, ohne Wear-Control) und `StatsData` am Ende von `EventData`. `DataHandlerMobile.buildStatsData` nimmt Bereich und Zeiträume der AAPS-Statistik (3,9 bis 10 mmol/L, heute ab Mitternacht, 7 volle Tage davor), TDD aus `TddCalculator`. `StatsData` liegt im Application Context, die Uhr zeigt also sofort die letzten Zahlen und fragt beim Öffnen neu (höchstens einmal pro Minute).
- Dateien: `EventData.kt`, `DataHandlerMobile.kt`, `WatchStats.kt` (+ `WatchStatsTest`), `AppleWatchLink.kt` (+ Test), `MainView.swift`, `WatchModels.swift`, `WatchSession.swift`, `apple-watch-app.md`.
- Zu tun: auf dem Mac bauen (Kotlin + Xcode), auf der Uhr prüfen, PR #4 mergen, danach Watch-Branch in den Arbeitsbranch mergen.
- Fertig, wenn: die Seite auf der echten Uhr lädt, die Werte zur AAPS-Statistik auf dem iPhone passen (TIR-Tab 7 Tage, TDD-Tab), und Android/Wear OS unverändert bauen.

### W-3 Alarme in der offenen Watch-App (6.2 Rest)
- Status: **gebaut am 06.12.**, PR #16 in den Watch-Branch und PR #20 in den Arbeitsbranch gemergt (`4d407dadb8`). Auf dem Mac gebaut (Xcode-Build Target AAPS mit Watch-App OK, `AppleWatchLinkTest` 13/13 grün). Auf der echten Uhr noch nicht getestet. Bei gesperrtem iPhone leitet iOS die AAPS-Mitteilung weiter (schon vorher getestet).
- Inhalt: Die offene Watch-App zeigt `CgmAlarm`/`CgmAlarmCancel` und `AlarmRinging`/`AlarmStopped` über allen Seiten (`AlarmView` in `MainView.swift`, Liste `WatchAlarmList`).
  - CGM-Alarm: Haptik für `vibrationSeconds` (dringend kräftiger), Knopf Acknowledge → `CgmAlarmAcknowledge`, beendet den Alarm auch auf dem iPhone.
  - Anderer iPhone-Alarm: 3 s Haptik, alle 30 s für 5 min wiederholt. Silence → `DismissAlert`, Mute 5 min → `MuteAlert` nur bei `canMute` (iOS sendet heute `canMute = false`).
  - Hide blendet nur auf der Uhr aus. Kann die Antwort nicht gesendet werden, bleibt der Alarm mit Fehlermeldung stehen. Verlorenes Ende: Alarm verschwindet 20 min nach dem letzten Eintreffen.
- Dateien: `WatchSession.swift`, `WatchModels.swift`, `MainView.swift`, `AppleWatchLinkTest.kt`, `apple-watch-app.md` (6.2).
- Hinweis: Ein Alarm mit Ton „none“ ist eine stille Mitteilung, die Uhr vibriert dann nicht.
- Zu tun: Xcode-Build auf Uhr, Watch-App offen lassen und Alarm auslösen (z. B. Hoch-Alarm mit niedriger Schwelle).
- Fertig, wenn: die Uhr bei offener App vibriert, den Alarm zeigt und Acknowledge bzw. Silence ihn auch auf dem iPhone beendet.

### W-4 Puls und Schritte alle 5 Minuten prüfen (6.1)
- Status: gebaut (`WatchHealth.swift`, `AppleWatchLink.healthFromWatch`, `watchStepBuckets`) und läuft.
- Offen: watchOS weckt die App laut Log vom 03.12. nur alle 7 bis 15 Minuten statt alle 5. Messen, ob das reicht. Kein Workout-Modus erzwingen (Akku).
- Zu tun: Log über einen Tag auswerten (Abstände der Pakete, Quellenwechsel Watch/HealthKit nach 30 min).

### W-5 Kleinere Punkte (6.5)
- QuickWizard-Knöpfe (`ActionQuickWizardPreCheck`).
- Profilwechsel mit Prozent (`ActionProfileSwitchPreCheck`).
- Szenen und User Actions (`ActionScenePreCheck`, `ActionUserActionPreCheck`).
- TDD- und Loop-Details (`ActionTddStatus`, `ActionLoopStatusDetailed`).
- Bolus- und KH-Markierungen im Diagramm aus `TreatmentData`, eventuell die Vorhersage.
- Die Nachrichten gibt es schon (Wear OS), es fehlt die Watch-Oberfläche.

### W-6 Apple-Seite (6.6)
- Weitere Complications: IOB/COB, kleines Diagramm.
- Vorhandene Complications (gebaut 26.11.) auf echter Uhr testen.
- Deutsche Texte für die Uhr-eigenen Strings (`String(localized:)`).
- Siri und Kurzbefehle nur zum Anzeigen und für KH, kein Bolus.

### W-7 eCarbs (6.3) auf der Uhr nachtesten
- Status: gebaut und einmal getestet (1 g, in 15 min, über 1 h richtig gespeichert, kein Bolus). Regulär weiter beobachten.

### W-8 Watch-Branch zurückführen
- Erst, wenn die App fertig ist (Entscheidung vom 25.11.).

---

## 5. To-dos Libre 3 auf dem iPhone

Plan im Repo: `_docs/libre3_backfill_plan.md`. Entschieden: eigener Kotlin-Treiber (`plugins/libre3`), kein LibreLoop-Port. Pre-Soak (zweiter Sensor) auf iOS mit dabei.

### L-1 Nachtlog zu Korrektur D auswerten
- Hintergrund: Verbindungen, die die App nach dem Schlaf geweckt hatten, wurden verworfen. Korrektur `319b5049c4` (03.12.): Wächter in `Libre3NativePlugin` wartet nach Schlaf 45 s, `awaitReady` in `Libre3GattClientIos` wartet 3 s auf liegengebliebene Bluetooth-Meldungen.
- Zu tun: `aaps.log` einer Nacht mit dem iPhone im Schlafzimmer prüfen auf:
  - `the app was asleep for about … s, waiting 45 s …`, danach Verbindung ohne `asking again`;
  - `the app was asleep, waiting a moment for Bluetooth news`, direkt danach `link up`;
  - kein `connect failed, link closed` in derselben Sekunde wie `link up`;
  - Lücken in der Nacht.
- Offen gelassen: Punkt 3 (Client-Wiederverwendung), weil dafür der gemeinsame Funk-Teil umgebaut werden müsste.

### L-2 Backfill-Plan aktualisieren
- Erledigt 06.12.: Status, Entscheidung und Bauweise stehen in `_docs/libre3_backfill_plan.md` („As built“), PR #18.

### L-3 Backfill Stufe 2: historische Abfrage
- Stand 06.12.: gebaut (PR #18 gemergt 06.12.), Build + 46 Tests auf dem Mac grün (Android + iOS-Simulator), noch nicht am echten Sensor bestätigt. Prüfen am iPhone: Log-Marker `LIBRE3_BACKFILL`.
- Einmal pro Sitzung nach `session up` und dem ersten Live-Wert: `01 00 01 <lifeCount LE>` ab (letzter gespeicherter lifeCount − 10), höchstens 180 zurück.
- Seiten auf `HISTORIC_DATA` parsen (Start-lifeCount, dann 2-Byte-Werte im 5er-Abstand), fehlende lifeCounts einfügen.
- Sicherheitsrahmen (genehmigte Ausnahme): geschlossener Typ mit genau zwei Befehlen, Byteprüfung vor dem Verschlüsseln (erstes Byte `01`, zweites `00` oder `01`), Guard-Test über alle Eingaben, eine schmale Methode in `Libre3GattClient`, `mayWriteSensorCommand` für Sitzungsende bleibt `false`.
- Notify für `HISTORIC_DATA` muss an sein. Nie ab lifeCount 0 fragen.
- RoundWhiteDiscKit (MIT) braucht einen NOTICE-Eintrag, falls daraus portiert wird.

### L-4 Backfill Stufe 3: klinische Abfrage
- Stand 06.12. abends: am echten Sensor bestätigt (iPhone-Log 19:37 und 19:39: Anfrage `written=true`, je eine fehlende Minute gefüllt, `updated=0`).
- `01 01 01 <lifeCount LE>` für die letzten 30 Minuten, erst wenn 1,5 s (höchstens 15 s) keine historische Seite mehr kam (sonst ATT-Fehler).
- Datensätze auf `CLINICAL_DATA`: 14 Byte (lifeCount, raw, Wert, historischer Wert).

### L-5 Backfill Stufe 4: zweite historische Abfrage
- Stand 06.12.: gebaut (PR #18), noch nicht am Sensor bestätigt. Wird nur gesendet, wenn nach 22 Minuten noch ein 5-Minuten-Platz der Lücke leer ist.
- 22 Minuten nach der Wiederverbindung, für den Rest (der Sensor schreibt 5-Minuten-Werte etwa 17 Minuten verspätet).

### L-6 Tests für den Backfill
- Stand 06.12.: Befehlsbytes, Guard über alle Eingaben, echter Seiten-Frame, Ablaufplaner als `commonTest` (laufen auch auf iOS, grün). Offen: eigene Frames mit `LIBRE3_TRACE`, Test am iPhone.
- Befehlsbytes gegen die drei Testvektoren (`01000105000000`, `01010101000000`, `0100018b030000`).
- Parser gegen echte Frames (mit `LIBRE3_TRACE` am Sensor aufzeichnen).
- Deduplizierung: Live-Wert gewinnt, gleicher lifeCount ergibt eine Zeile.
- Am iPhone: AAPS 10 Minuten zu, dann öffnen, die Lücke muss sich schließen.

### L-7 Pre-Soak mit zwei echten Sensoren testen
- Laut `docs/kmp-migration/ios-presoak.md` nie mit zwei echten Sensoren auf gesperrtem iPhone probiert.

---

## 6. To-dos iPhone-App (sonstige)

Liste im Repo: `_docs/ios_todo.md`.

### I-1 Nightscout: hängendes Abo (gebaut 06.12., PR #21)
- `SwiftNsSocket.emitWithAck` wartet 15 s auf das Ack zu `subscribe`. Ohne Antwort verbindet sich der Socket neu (`manager.reconnect()`) und abonniert danach erneut.
- Das `reconnect`-Ereignis von socket.io-client-swift läuft jetzt in den Disconnect-Pfad: `_connected` fällt, REST-Abfrage übernimmt. (`IosForegroundWatcher` war schon verdrahtet.)
- Mac: iOS-Build, Simulator-Tests (sync 223, shell 129, 0 Fehler) und Xcode-Build grün. Offen: Test am iPhone (Log-Zeile „No answer to subscribe …“ bzw. „disconnect storage event“ nach Netzabbruch).

### I-2 Kopplungs-PIN vor Screenshots schützen (gebaut 06.12., PR #21)
- Apple bietet keine Sperre für Screenshots. Daher, solange PIN oder QR-Code zu sehen sind: Fenster bei `willResignActive` abdecken (App-Umschalter), Code verbergen bei Bildschirmaufnahme/Spiegelung (`UIScreen.isCaptured`), Warnung „Screenshots nicht gesperrt“, nach einem Screenshot Hinweis zum Löschen.
- Offen: Test am iPhone (App-Umschalter, Bildschirmaufnahme, Screenshot).

### I-3 Vollbild-Alarme (gebaut 06.12., PR #21)
- `runAlarm` zeigt jetzt den gleichen Alarm-Bildschirm wie Android (`ErrorScreen`, nach `ui/commonMain` verschoben) über der ganzen App. „5 Min stumm“ klingelt danach erneut, „Stumm und schließen“ schließt. Die Uhr bekommt „Mute 5 min“.
- Im Hintergrund klingelt nur die Mitteilung; Durchkommen bei Stumm/Fokus ohne laufende App braucht Critical Alerts (offene Entscheidung).
- Offen: Test am iPhone (z. B. Bolus-Fehler am virtuellen Pumpen-Setup).

### I-4 Noch nicht gebaute Funktionen
- Ordnerauswahl für Exporte (`AapsAppHost`, drei `reportNotReady`-Callbacks).
- QuickWizard auf dem iPhone (`onExecuteQuickWizard`).
- Allgemeine Knöpfe in Mitteilungen (`IosSystemNotificationPlatform`, `UNNotificationCategory` je Label-Satz; Vorbild `IosLoopNotifier`). Alarm-Snooze geht schon.

### I-5 Autotune auf dem Simulator laufen lassen
- Portiert (`IosAutotuneFileStore`), noch nie auf dem Simulator gelaufen.

---

## 7. To-dos AIMI-Tuning

### T-1 Floor-Branch bauen
- Branch `aimi-rising-target-floor`, Commit `e2a0341a79` (7 Dateien, neue Einstellung `OApsAIMIRisingTargetFloorMgdl`).
- Zu tun: bauen (Android), auf dem Loop-Telefon installieren, Wert 100 setzen, Notiz in Nightscout setzen. Danach entscheiden, ob der Branch gepusht und in den Arbeitsbranch gemergt wird.

### T-2 Vergleich vorher und nachher
- Sonntag 06.12.2026, 9 Uhr (Erinnerung gesetzt).
- Schnittpunkte: 04.12. 10:03 (UAM-Modell an), 04.12. ca. 11:35 (Stack-Bremsen `OApsAIMIBasalStackTerminalCap`, `OApsAIMIPkpdStackAwareGuardB` an). Bis dahin nichts weiter ändern.

---

## 8. To-dos Live Activities und Widgets (iOS)

Grundlage seit Upstream 14.11.2026: `docs/kmp-migration/widget-live-activity.md` (W1 bis W3), Targets `AapsLiveActivity`/`AapsLiveActivity2`, Plugins `liveactivity/` und `homewidget/`. LA-W4 läuft parallel zur Watch-Statistik, der Ausbau ab LA-W5 nach den Watch- und Libre-Punkten.

- **LA-W4 Inbetriebnahme (erledigt 05.12.: Live Activity läuft auf dem iPhone; Prüfliste `_docs/live_activity_w4_pruefliste.md`, PR #3):** In AAPS Konfiguration > Synchronisation > Live Activity > Einstellungen > „Show Live Activity“ einschalten (Standard aus); in iOS Einstellungen > AAPS > Live-Aktivitäten an. App bis zum nächsten BZ offen lassen. Widgets über die Widget-Galerie („AAPS“). Bei Problemen Signierung der Widget-Extension und App Group prüfen.
- **LA-W5/W6 (gebaut und gemergt 05.12., PR #6; Mac-Tests grün am 05.12. auf `a08226e388`: 48 iOS-Tests, 148 JVM-Tests, Xcode-Build OK; Gerätetest offen):** Vier neue Schalter in den Live-Activity-Einstellungen: TIR heute (ab Mitternacht, 3,9–10 mmol/L), TDD heute, Eventual BG (nur vom eigenen Loop, max. 15 min alt), DKA-Risiko (nur wenn erhöht, farbig). Eine Zeile unter dem BZ, nur solange der BZ frisch ist. Offen: Gerätetest auf iPhone. Später: Felder auch in Widgets und Smart Stack, deutsche Texte.
- **LA-W7 (zurückgestellt, Chris 06.12.):** Vorhersagelinien in der Kurve. Erst Widgets testen, Linien später.
- **LA-W8 (gebaut und gemergt 06.12., PR #17 → `6f2f94ef95`; Mac: 225 iOS-Tests grün, APK und Xcode-Build OK; Gerätetest offen):** Widgets pro Instanz einstellbar (`AppIntentConfiguration`, lange drücken > „Widget bearbeiten“): Chips, IOB/COB, TIR und TDD heute, Eventual, DKA niedrig, Kurve an/aus und 1–3 h. TIR/TDD/DKA/Eventual stehen in der Widget-Datei, jedes Widget filtert selbst. Kurve mit Zielbereich und farbigen Punkten. Dateien: `ios/app/LiveActivity/AapsHomeWidget.swift`, `homewidget/HomeWidgetPublisher.kt`, `HomeWidgetPlugin.kt`. Abnahme: Widget auf dem iPhone bearbeiten, Schalter wirken.
- **LA-W9 (teilweise, PR #17):** DKA-Risiko ab WARNING immer sichtbar (Live Activity und Widgets, auch mit Schalter aus); deutsche Texte der Live-Activity-Einstellungen in `values-de-rDE/strings_ios_fork.xml` (außerhalb von Crowdin). Offen: Neustart-Knopf, Hinweis bei abgelaufener Activity, deutsche Texte im Widget-Bearbeiten-Dialog (brauchen String-Katalog).
- **LA-W10 Großes Homescreen-Widget wie in iAPS (neu 09.12., Prüfung erledigt, noch nichts gebaut):** Wunsch: ein großes Homescreen-Widget wie in iAPS. Befund: iAPS (main, dev, alpha, Stand 08.12.2026) hat kein Homescreen-Widget, nur die Live Activity, deren Sperrbildschirm-Ansicht mit eingeschalteter Kurve groß wird (3 h BZ, Zielbereich, Vorhersagelinien IOB/ZT/COB/UAM, Achsen mit Stunden). AIMI hat bereits ein großes Homescreen-Widget (`systemLarge` in `ios/app/LiveActivity/AapsHomeWidget.swift`, PR #17): BZ, Chips, IOB/COB, Extras, Punktkurve 1–3 h ohne Achsen. Vorschlag: (a) großes Widget ausbauen: Kurve mit Zeit- und BZ-Achse, Jetzt-Linie, Vorhersagelinien (= LA-W7, Daten aus dem Loop-Ergebnis in die Widget-Datei, Größenlimit beachten), optional Basal/Bolus-Leiste; (b) dieselbe Kurve in der Live Activity (Sperrbildschirm). Dateien: `AapsHomeWidget.swift`, `AapsLiveActivityWidget.swift` (`MiniChart`), `HomeWidgetPublisher.kt`, `WidgetStateExport`. Abnahme: großes Widget auf dem iPhone zeigt Kurve mit Achsen und Vorhersage, bleibt bei altem Wert grau. Offen: Chris bestätigt, welches iAPS-Widget gemeint ist (Screenshot).
- Regeln: keine Therapieaktionen aus Widget oder Live Activity, kein Push-Server.

---

## 9. Offene Entscheidungen

| Thema | Optionen | Quelle |
|---|---|---|
| Critical Alerts | Berechtigung bei Apple beantragen (nötig, damit Alarme bei Stumm/Fokus durchkommen, wenn die App nicht läuft) | `_docs/ios_todo.md` |
| Roaming | iOS kennt keinen Roaming-Status: manuelle Reise-Einstellung oder Option „Sync über Mobilfunk“ auf iOS ausblenden | `_docs/ios_todo.md` |
| Secure Enclave | AES-Schlüssel mit Enclave-EC-Schlüssel umhüllen (größerer Umbau) oder bei Keychain `ThisDeviceOnly` bleiben | `_docs/ios_todo.md` |
| Live Activity | DKA ab WARNING immer zeigen? Welche Vorhersagelinien? | Konzept 04.12. |
| Complications | Transport nur `WCSession` oder plus Nightscout-Fallback; Umfang (nur BG/Pfeil/Alter oder auch IOB/COB/Loop) | `apple-watch-complications.md` |
| Floor-Branch | Nach Test pushen und mergen? | T-1 |

## 10. Später und Backlog

- Dana RS / Dana-i auf iOS: nur Analyse (`_docs/dana_rs_ios_plan.md`, Vorlage DanaKit, MIT). Nichts gebaut.
- Android 16 Live Updates aus demselben Widget-Zustand (Option in `widget-live-activity.md`).
- iOS-Splash: `IosAppStartup.run()` wartet nicht auf Plugin-Starts (erst vom Main-Thread nehmen).
- Wear OS bekommt DKA-Anzeige aus den gemeinsamen Phasen 1 und 2 mit; auf Android-Uhr gegentesten.

## 11. Zuletzt erledigt

| Datum | Was | Commit/PR |
|---|---|---|
| 07.12. | Upstream 06.12. eingemergt (Liquid Glass, AIMI-Handbuch EN/FR/ES, RBT-Schalter entfernt), 1 Import-Konflikt gelöst; Mac: APK, iOS-Kompilierung, 2217 `:ui`-Tests und Xcode-Build grün | PR #22 |
| 06.12. | Upstream 04.–05.12. eingemergt (AIMI-Bericht, Omnipod 5 iOS, ML-Plugin, G7-Fixes), 6 Konflikte gelöst (u. a. BLE-Sitzung, DKA-Schutz vor ML-Plugin) | PR #12 |
| 06.12. | iPhone: Vollbild-Alarm, Nightscout-Abo-Timeout, PIN-Schutz gebaut; Mac-Build und Tests grün, Gerätetest offen | PR #21 |
| 06.12. | Watch-Statistik-Seite (W-2): Werte passen zur AAPS-Statistik, erledigt | PR #4, #7 |
| 06.12. | Widgets pro Widget einstellbar, TIR/TDD/DKA in Widgets, DKA ab Warnung immer, deutsche Texte; Mac-Tests grün | PR #17 |
| 05.12. | Live Activity größer und farbiger, kein Eventual bei virtueller Pumpe, Mac-Tests grün | PR #9 |
| 05.12. | Mac-Tests Arbeitsbranch grün (Live Activity + Watch-Statistik), Xcode-Build OK | `a08226e388` |
| 05.12. | Live Activity: TIR/TDD heute, Eventual BG, DKA-Risiko gebaut und gemergt | PR #6 |
| 05.12. | Live Activity auf dem iPhone in Betrieb (LA-W4) | PR #3 |
| 05.12. | Watch: TBR und Profilbasal getrennt angezeigt, gemergt, ungebaut | PR #8, #10 |
| 05.12. | Watch-Statistik-Seite (TIR, Ø BZ, CV, TDD 7 Tage) gemergt, lädt auf der Uhr | PR #4, #7 |
| 04.12. | Upstream 27.11. bis 03.12. eingemergt, 3 Overview-Konflikte gelöst, Builds OK | PR #1 |
| 04.12. | AIMI: UAM-Modell an (10:03), Stack-Bremsen an (ca. 11:35) | Einstellungen |
| 04.12. | Einstellung Ziel-Untergrenze im Anstieg committet (lokal) | `e2a0341a79` |
| 04.12. | Konzept Live Activities und Widgets | – |
| 03.12. | Letzter Ketonwert auf Uhr und DKA-Seite | `425569d0b4`, `67a6570ce5` |
| 03.12. | Libre 3: verworfene Verbindung nach dem Aufwachen (Korrektur D) | `319b5049c4` |
| 03.12. | Watch: Keton-Eingabe (6.4), eCarbs (6.3), Alarm-Weiterleitung geprüft (6.2) | Watch-Branch |
| 02.12. | Watch: Puls und Schritte von der Uhr (6.1) | Watch-Branch |
| bis 03.12. | Libre 3 Backfill Stufe 1 (eingebetteter 5-Minuten-Wert), läuft | Arbeitsbranch |

## 12. Quellen

- `docs/kmp-migration/apple-watch-app.md`, `apple-watch-complications.md`, `widget-live-activity.md`, `ios-presoak.md`
- `_docs/ios_todo.md`, `_docs/libre3_backfill_plan.md`, `_docs/dana_rs_ios_plan.md`
- Projektnotizen und Chatverläufe zu Watch, Libre 3, DKA und AIMI-Tuning
