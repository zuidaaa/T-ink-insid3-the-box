# T-ink

Native Android-Chat-App für lokale und Online-LLMs. Der Nutzer wählt genau ein Backend: On-Device (LiteRT-LM), Ollama-LAN, Gemini oder OpenAI-kompatibel. Es gibt keinen stillen Wechsel von lokal oder LAN in die Cloud.

Lizenz: AGPL-3.0. Siehe [LICENSE](LICENSE).

## Was die APK macht

- Chat mit Streaming und Abbrechen. Jede Assistentenantwort zeigt den Backend-Namen.
- Optionaler **Gründlich / 3-Schritte-Modus** (standardmäßig aus): Entwurf, Kritik, eine Überarbeitung. Alle drei Schritte laufen auf dem beim Senden gewählten Backend. Nur die überarbeitete Antwort landet im Verlauf.
- Backend-Wahl: On-Device, Ollama-LAN, Gemini, OpenAI-kompatibel.
- On-Device: `.litertlm`-Modell importieren oder per HTTPS laden, mit Fortschritt und Löschen. GPU zuerst, CPU-Fallback im selben Backend, sichtbar in der UI.
- Ollama im LAN: Host prüfen, Modellliste über `/api/tags`, Chat über `/api/chat`.
- Gemini mit Modell `gemini-3.8-flash`. OpenAI-kompatibler Endpoint mit Base-URL, Key und Modellname.
- Optionale Remote-MCP-Server: URL speichern ohne Netzaufruf, nach Zustimmung Tools laden, nur-lesen-Tools per Allowlist freigeben. OpenAI-kompatibel, Gemini und Ollama-LAN können freigegebene Tools im Chat vorschlagen; jeder Aufruf braucht eine Bestätigung. Die Pairing-Zustimmung gilt jeweils nur für das gewählte Backend.
- Schlüssel nur in EncryptedSharedPreferences. Verlauf nur lokal in Room.
- Deutsche UI, englische Fachbegriffe bleiben.

Modell-Dateien liegen nicht im Git und nicht in der APK.

Standard-Download (ungated, Apache-2.0, etwa 2,48 GB):

`https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm`

Gemma 3 1B auf Hugging Face ist gated und ist nicht der Standard. Vor Import oder Download erscheint ein Größenhinweis: ein zu großes Modell kann die App vom System beenden lassen. Zielgerät: Galaxy S26 Ultra, 12 GB RAM.

## Voraussetzungen

- JDK 17 oder neuer
- Android SDK mit platform 36, build-tools 36.x, platform-tools
- `ANDROID_HOME` bzw. `local.properties` mit `sdk.dir`

```bash
export ANDROID_HOME=/opt/android-sdk
export ANDROID_SDK_ROOT=/opt/android-sdk
```

## Bauen

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

Die Debug-APK liegt unter `app/build/outputs/apk/debug/app-debug.apk`. Nur `arm64-v8a`, `minSdk 26`, `compileSdk`/`targetSdk` 36.

## Sideload

Auf dem Telefon USB-Debugging aktivieren, dann:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Ohne Kabel: APK auf das Gerät kopieren und über den Dateimanager installieren (unbekannte Quellen erlauben).

## Nutzung

1. **On-Device:** Einstellungen öffnen, Größenhinweis bestätigen, `.litertlm` importieren oder die Standard-URL laden. Danach Backend On-Device wählen.
2. **Ollama-LAN:** Host eintragen (Standardport 11434), Host prüfen, Modell wählen. Cleartext-HTTP nur für private Adressen, localhost oder `.local`. Öffentliche Hosts brauchen HTTPS.
3. **Gemini:** API-Key eintragen. Der Key wird als Header `x-goog-api-key` gesendet.
4. **OpenAI-kompatibel:** Base-URL, Key und Modellname eintragen.
5. **MCP (optional):** Server-URL speichern, danach „Server prüfen / Tools laden“. Vor der ersten Verbindung erscheint eine Zustimmung. Öffentliche Hosts brauchen HTTPS. Cleartext-HTTP nur im LAN, mit Warnung. Tool-Aufrufe im Chat gibt es mit OpenAI-kompatibel, Gemini und Ollama-LAN, nach einmaliger Pairing-Bestätigung je Backend und vor jedem Aufruf. On-Device bleibt ohne Tool-Aufrufe.
6. **3-Schritte-Modus (optional):** In der Chat-Leiste oder in den Einstellungen einschalten. Die App sendet drei Anfragen an dasselbe Backend: Entwurf mit begrenztem Verlauf, Kritik nur zu Frage und Entwurf, dann die gestreamte Überarbeitung. Schlägt ein Schritt fehl, stoppt der Durchlauf ohne Backend-Wechsel. MCP-Tools und der 3-Schritte-Modus sind für einen Durchlauf gegenseitig ausgeschlossen: sind beide aktiv, gilt der 3-Schritte-Modus ohne Tool-Aufrufe, damit Pairing und Freigabe unverändert bleiben.

Fehlt Netz, Key, Modell oder LAN-Host, erscheint die Fehlermeldung. Die App wechselt nicht selbst auf Gemini oder den OpenAI-Endpoint. Ollama und ein OpenAI-kompatibler Server im LAN brauchen kein Internet. Cleartext und Weiterleitungen werden auf jedem Hop erneut geprüft. Ein selbst eingetragener HTTPS-Hostname darf auf localhost oder das LAN auflösen. Ein öffentlicher HTTPS-Host darf danach nicht auf localhost oder das LAN umleiten.

## Manueller Gerätetest

In der Cloud-Umgebung gibt es kein Telefon. On-Device-Inferenz und LAN-Ollama wurden hier nicht auf einem Galaxy S26 Ultra geprüft.

Auf dem Gerät:

1. Debug-APK installieren.
2. On-Device: Standardmodell laden oder importieren, eine kurze Nachricht senden, Streaming und Abbrechen prüfen. Bei GPU-Fehler muss der CPU-Hinweis erscheinen, ohne Backend-Wechsel.
3. Ollama-LAN: Rechner im gleichen Netz, Host prüfen, Modell wählen, Chat senden. Öffentlichen HTTP-Host eintragen und die Ablehnung prüfen.
4. Gemini und OpenAI-kompatibel: Key bzw. URL setzen, Streaming prüfen. Key löschen und die sichtbare Fehlermeldung prüfen.
5. App beenden und neu starten: Verlauf und Einstellungen müssen lokal erhalten bleiben.
6. 3-Schritte-Modus einschalten, eine Nachricht senden: Hinweise Schritt 1/3 bis 3/3, gestreamte Überarbeitung, im Verlauf nur die Endantwort. Abbrechen und Leeren müssen den Durchlauf stoppen. Bei eingeschalteten MCP-Tools darf kein Tool-Aufruf starten.

## Nicht enthalten

Bilder, Audio, Tool-Calling für On-Device, Play-Store-Release, Firebase, llama.cpp, automatisches Routing nach Prompt-Länge. MCP-Tool-Aufrufe im Chat gelten für OpenAI-kompatibel, Gemini und Ollama-LAN. Der 3-Schritte-Modus ruft keine MCP-Tools auf.
