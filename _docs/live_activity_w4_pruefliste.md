# Live Activity und Widgets: Inbetriebnahme auf dem iPhone (W4)

Stand: 05.12.2026. Schritt W4 aus dem Konzept „Live Activities und Widgets“ (`_docs/projektstatus.md`).
In diesem Schritt wird **kein Code geändert**. Er prüft, ob das, was der Upstream am 14.11.2026 gebaut hat
(`docs/kmp-migration/widget-live-activity.md`, W1 bis W3), auf dem eigenen iPhone läuft. Erst danach
kommen die Erweiterungen W5 bis W9.

Die englische Originalanleitung steht in `docs/kmp-migration/widget-live-activity-xcode-howto.md`. Diese
Datei ist die deutsche Prüfliste dazu, mit den Befehlen für den Xcode-Checkout.

## 1. Checkout auf Stand bringen

Im Xcode-Checkout (nicht im Android-Studio-Checkout):

```sh
cd ~/Documents/XCode/OpenAPSAIMI        # eigener Pfad, falls anders
git fetch origin
git switch kmp-aimi-migration-study_libre3_ios
git pull --ff-only
git log -1 --oneline                    # muss den Stand von GitHub zeigen
```

## 2. Signierung prüfen

Die Erweiterung braucht dasselbe Team wie die App und die App Group. Alles steht schon im Projekt, in
Xcode ist nichts von Hand hinzuzufügen.

```sh
cd ios/app
cat Signing.local.xcconfig              # muss DEVELOPMENT_TEAM = <Team-ID> enthalten
grep -n "AAPS_ENTITLEMENTS\|AAPS_WIDGET_ENTITLEMENTS" Signing.local.xcconfig
```

- [ ] `DEVELOPMENT_TEAM` ist gesetzt (bezahlter Account).
- [ ] Die `grep`-Zeile gibt **nichts** aus. Steht dort `Personal.entitlements` oder ein leeres
      `AAPS_WIDGET_ENTITLEMENTS =`, fehlt die App Group, und die Home-Widgets zeigen nur „---“.

Falls Xcode beim ersten Gerätebuild meldet, es könne kein Profil erstellen: Target **AapsLiveActivity**
öffnen, Reiter *Signing & Capabilities*, Xcode die Reparatur anbieten lassen. **Nicht** selbst „App Groups“
ankreuzen, sonst legt Xcode eine zweite Entitlements-Datei an.

## 3. Bauen

Xcode: Schema **AAPS**, eigenes iPhone als Ziel, Cmd+R. Das iPhone braucht iOS 18.5 oder neuer.

Optional prüfen, ob die Erweiterung mit App Group signiert wurde:

```sh
APP=$(ls -d ~/Library/Developer/Xcode/DerivedData/AAPS-*/Build/Products/Debug-iphoneos/AAPS.app | head -1)
ls "$APP/PlugIns"                                            # erwartet: AapsLiveActivity.appex
codesign -d --entitlements - "$APP/PlugIns/AapsLiveActivity.appex" 2>/dev/null | grep -A3 application-groups
codesign -d --entitlements - "$APP" 2>/dev/null | grep -A4 application-groups
```

- [ ] `AapsLiveActivity.appex` ist eingebettet.
- [ ] Beide Ausgaben nennen dieselbe Gruppe `group.<Bundle-ID>`.

## 4. Logs mitlesen

Mac-App **Konsole**, links das iPhone wählen, Aufzeichnung starten, oben filtern nach
`subsystem:app.aaps`. Wichtig sind die Kategorien `LiveActivity` und `HomeWidget`.

| Meldung | Bedeutung |
| --- | --- |
| `Live Activities are off in the iOS settings` | In iOS für AAPS ausgeschaltet (Schritt 5.2) |
| `Live Activity could not start: …` | iOS hat den Start abgelehnt, Text dahinter notieren |
| `Live Activity state could not be read` | Daten aus Kotlin passen nicht zum Swift-Format |
| `No App Group container, …` | App Group fehlt, Home-Widgets bekommen keine Daten |
| `Widget state could not be written: …` | Schreiben in die App Group schlug fehl |

## 5. Live Activity prüfen

1. [ ] In AAPS: **Konfiguration → Synchronisation → Live Activity → Einstellungen**, Schalter
       **„Show Live Activity“** an. Standard ist aus. Kurve, IOB/COB und Loop zunächst an lassen.
2. [ ] In iOS: **Einstellungen → AAPS → Live-Aktivitäten** ist an.
3. [ ] AAPS im Vordergrund lassen, bis der nächste BZ-Wert kommt. Die Activity erscheint auf dem
       Sperrbildschirm und in der Dynamic Island (kompakt, lang drücken für die große Ansicht).
4. [ ] Angezeigt werden BZ, Pfeil, Delta, Alter (zählt selbst weiter), IOB, COB, Loop-Alter, Kurve 3 h.
       Die Werte stimmen mit der App überein.
5. [ ] Apple Watch: Die Activity erscheint im Smart Stack (Digital Crown drehen).
6. [ ] Veraltet: CGM 9 min ohne neuen Wert (oder Sensor-Plugin kurz aus). Der BZ wird grau und
       durchgestrichen, ohne Pfeil und Delta. IOB und COB werden ebenfalls grau und durchgestrichen.
7. [ ] App per Wischen beenden. Die Activity bleibt stehen, wird nach 9 min grau. Nach dem Öffnen von
       AAPS wird sie wieder frisch.
8. [ ] Kurzbefehle-App: Für AAPS gibt es die Aktion **„Restart Live Activity“**. Ausführen, die Activity
       wird neu gestartet.
9. [ ] Schalter in AAPS aus: Die Activity verschwindet sofort. Danach wieder an.
10. [ ] Über Nacht laufen lassen: iOS beendet eine Activity nach etwa 8 h. Morgens prüfen, ob sie
        abgelaufen ist und nach dem Öffnen von AAPS neu startet. Uhrzeit des Verschwindens notieren,
        wenn sichtbar.

## 6. Home- und Sperrbildschirm-Widgets prüfen

1. [ ] Konsole zeigt **nicht** „No App Group container“.
2. [ ] Home-Bildschirm lang drücken → Bearbeiten → Widget hinzufügen → **AAPS**. Klein, mittel und groß
       hinzufügen.
3. [ ] Sperrbildschirm anpassen → Widgets → AAPS: rund, rechteckig, und das Inline-Widget über der Uhr.
4. [ ] Inhalte: klein BZ, Delta, Alter, IOB, COB. Mittel zusätzlich Modus, Profil, Ziel, Sensitivität/ISF,
       TBR. Groß zusätzlich die 3-h-Kurve.
5. [ ] Veraltet (wie 5.6): Wert wird grau, durchgestrichen, mit Warnzeichen, auch ohne die App zu öffnen.
6. [ ] App beendet (wie 5.7): Widgets behalten den letzten Wert und werden nach 9 min grau.
7. [ ] Beobachten, wie oft die Widgets im Hintergrund nachziehen. iOS begrenzt das; ein Rückstand von
       einigen Minuten ist erwartet, solange die Graufärbung stimmt.

## 7. Rückmeldung

Für den Thread genügen: welche Punkte abgehakt sind, welche nicht, die Konsolen-Meldungen der Kategorien
`LiveActivity` und `HomeWidget` zu den Fehlern, iOS-Version, und ob AAPS2 ebenfalls installiert ist.
**Keine Screenshots mit echten Werten ins Repo**, der Fork ist öffentlich.

## Bekannte Grenzen (kein Fehler)

- Die Activity startet nur, wenn AAPS im Vordergrund ist. iOS erlaubt ohne Push-Server keinen Start aus
  dem Hintergrund.
- Nach etwa 8 h beendet iOS die Activity; danach kann sie noch bis zu 4 h auf dem Sperrbildschirm stehen.
- Die Texte der Einstellungen sind noch englisch (kommt in W9).
