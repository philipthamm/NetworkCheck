# NetworkCheck

NetworkCheck prüft WLAN, Internetzugang, IPv4, IPv6, Heimdienste, DNS und DNSv6 mit einem Tipp auf **Check Now**. Die App richtet sich an das Pixel 5 mit Android 14. Ein Tipp auf eine Zeile öffnet die Prüfergebnisse.

## Heimdienste einrichten

Öffne das Zahnrad und füge pro Dienst einen Namen und ein Prüfziel hinzu.

- **TCP** prüft, ob ein Hostname oder eine IPv4- oder IPv6-Adresse auf dem angegebenen Port eine Verbindung annimmt.
- **HTTP(S)** ruft eine Health-URL ohne Anmeldung ab. Ein Status zwischen 200 und 299 gilt als Erfolg. Bei HTTPS muss Android das Zertifikat akzeptieren.
- **mDNS** sucht Dienste des gewählten TCP-Diensttyps im aktuellen WLAN. Übernommene Dienste werden vor jedem Check neu aufgelöst. TCP und HTTP(S) lassen sich auch manuell einrichten.

## Aussage der Checks

Alle Tests nutzen das verbundene WLAN. Ist es nicht verfügbar, zeigt die App die übrigen Checks als übersprungen an.

IPv4 und IPv6 prüfen HTTPS an den öffentlichen IP-Adressen von Cloudflare. Eine HTTP-Antwort nach erfolgreicher TLS-Prüfung zählt als Nachweis für die jeweilige IP-Familie. Eine erfolgreiche Verbindung reicht für den Internet-Check.

DNS und DNSv6 fragen den Android-Systemresolver nach A- beziehungsweise AAAA-Einträgen. Der Prüfhostname ist einstellbar. In den DNSv6-Details steht zusätzlich, ob ein vom WLAN konfigurierter IPv6-DNS-Server auf eine direkte DNS-Abfrage antwortet. Dafür wird ausschließlich `example.com` abgefragt. Bei aktivem oder strikt konfiguriertem Android Private DNS sowie bei fehlender IPv6-DNS-Serveradresse überspringt die App diese direkte Abfrage.

Die Gerätekonfiguration liegt im privaten App-Speicher außerhalb von Android-Backups. NetworkCheck nutzt keine Telemetrie und speichert keinen Prüfverlauf. Öffentliche Prüfverbindungen und DNS-Abfragen gehen an die oben beschriebenen Prüfziele und Resolver.

## Bauen und installieren

Android SDK 35 und JDK 17 oder 21 werden vorausgesetzt.

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Der Pixel-5-Emulator deckt die App-Oberfläche und synthetische Prüfdienste ab. Die Abnahme von WLAN mit gleichzeitig verfügbarem Mobilfunk, WLAN-Wechsel, IPv6-DNS-Transport und mDNS im physischen WLAN steht auf einem echten Pixel 5 aus.

## Lizenz

[MIT](LICENSE)
