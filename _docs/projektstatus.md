# Projektstatus OpenApsAIMI (Fork Truman1234)

Stand: 04.12.2026. Diese Datei wird bei Projektfortschritt aktualisiert.

## Upstream und Branch
- Upstream `MTR93600/OpenApsAIMI` wird täglich um 7:33 Uhr (Berlin) auf neue Commits geprüft.
- PR #1 am 04.12.2026 gemergt: `kmp-aimi-migration-study_libre3_ios` steht auf dem Upstream-Stand vom 03.12.2026 (`d67c43d4b1`).
- Android-Build (`./gradlew :app:assembleFullDebug`) und iOS-Build OK. Der neue Übersichts-Header zeigt den Loop-Modus nur einmal.

## AIMI-Tuning
- 04.12.2026 10:03: UAM-Modell aktiv.
- 04.12.2026 ca. 11:35: Stack-Bremsen aktiv (`OApsAIMIBasalStackTerminalCap`, `OApsAIMIPkpdStackAwareGuardB`).
- Neue Einstellung `OApsAIMIRisingTargetFloorMgdl` (Ziel-Untergrenze im Anstieg): Commit `e2a0341a79` auf lokalem Branch `aimi-rising-target-floor`, noch nicht gepusht und nicht gebaut. Nach dem Build Wert 100 setzen.
- Vergleich vorher/nachher: Sonntag 06.12.2026, 9 Uhr.

## Offen: Apple Watch
- Test: letzter Ketonwert auf der iPhone-DKA-Seite (auf der Uhr bestätigt).
- Als Nächstes: 6.7 Statistik-Seite (TIR heute/7 Tage, TDD 7 Tage als Balken, Durchschnitt, CV).
- 6.2 Alarme in der Watch-App, solange sie offen ist.
- 6.5 QuickWizard, Profilwechsel mit Prozent, Szenen/User Actions, TDD- und Loop-Details, Bolus/KH-Markierungen im Diagramm.
- 6.6 weitere Complications (IOB/COB, Mini-Diagramm), deutsche Texte, Siri/Kurzbefehle (Anzeige, KH). Vorhandene Complications auf echter Uhr noch ungetestet.
- 6.1 Puls/Schritte laufen; Weck-Intervall real eher 7 bis 15 statt 5 Minuten.
- Zum Schluss: Watch-Branch zurückführen.

## Offen: iPhone
- Libre 3: Nacht-Log zu Korrektur D (verworfene Verbindung nach dem Aufwachen) auswerten.
- Libre 3 Backfill Stufen 2 bis 4 bauen (Stufe 1 läuft; `_docs/libre3_backfill_plan.md` noch „plan only“).
- Vollbild-Alarme nur im Log (Ton geht).
- Nightscout-Client: kein Timeout/Retry, wenn die Abo-Antwort ausbleibt.
- Kopplungs-PIN nicht vor Screenshots geschützt.
- Noch nicht gebaut: Ordnerauswahl für Exporte, QuickWizard auf dem iPhone, allgemeine Mitteilungsknöpfe.
- Entscheidungen offen: Critical-Alerts-Berechtigung, Roaming, Schlüssel in der Secure Enclave.

## Geplant: Live Activities und Widgets (iOS)
- Live Activity (Sperrbildschirm, Dynamic Island, Smart Stack) und Home-/Sperrbildschirm-Widgets sind seit Upstream 14.11.2026 vorhanden (`docs/kmp-migration/widget-live-activity.md`, W1 bis W3).
- Konzept vom 04.12.2026 für den Ausbau nach Vorbild iAPS (nur Ideen, kein Code übernommen):
  - W4 Bestand auf dem iPhone in Betrieb nehmen und prüfen.
  - W5 DKA-Stufe und Eventual BG in Live Activity und Widgets.
  - W6 Feldauswahl der Live Activity (bis 4 Felder, Dynamic Island, Smart Stack).
  - W7 Vorhersagelinien in der Kurve (ausgedünnt, Zustand unter 4 KB).
  - W8 Widgets pro Instanz konfigurierbar (`AppIntentConfiguration`).
  - W9 Feinschliff (deutsche Texte, Neustart-Button, Hinweis bei abgelaufener Activity).
- Keine Therapieaktionen aus Widget oder Live Activity. Kein Push-Server.
- Offen: Reihenfolge gegenüber den übrigen iPhone-/Watch-Punkten.

## Empfohlene Reihenfolge
1. Ketonwert auf dem iPhone testen, Libre-Nacht-Log auswerten.
2. Floor-Branch bauen und Wert setzen.
3. Watch-Statistik-Seite, danach Libre-Backfill Stufe 2.
