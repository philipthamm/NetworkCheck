# NetworkCheck

<img src="assets/branding/networkcheck.png" width="128" height="128" alt="PT logo with a Wi-Fi symbol">

NetworkCheck checks Wi-Fi, internet access, IPv4, IPv6, home services, DNS, and DNSv6 with one tap on **Check Now**. The app targets the Pixel 5 running Android 14. Tap a row to see its results.

## Screenshots

| Before a check | Checking | Results |
| --- | --- | --- |
| <img src="docs/screenshots/unchecked.png" width="220" alt="Check list with gray dashed circles for unchecked rows"> | <img src="docs/screenshots/checking.png" width="220" alt="Check list with progress indicators"> | <img src="docs/screenshots/results.png" width="220" alt="Check results and green configuration indicator above the settings gear"> |

| Result details | Local settings | Server-managed settings |
| --- | --- | --- |
| <img src="docs/screenshots/details.png" width="220" alt="Details for a diagnostic check"> | <img src="docs/screenshots/settings-local.png" width="220" alt="Local settings with home configuration scan and editable checks"> | <img src="docs/screenshots/settings-managed.png" width="220" alt="Read-only DNS and service settings supplied by the home configuration server"> |

| Add a service | Discover a service | App updates |
| --- | --- | --- |
| <img src="docs/screenshots/add-service.png" width="220" alt="Dialog for adding a TCP service check"> | <img src="docs/screenshots/discover.png" width="220" alt="mDNS service type selection"> | <img src="docs/screenshots/updates.png" width="220" alt="Automatic app update settings"> |

## Share settings on your home network

Install the [home configuration server](server/README.md) to give everyone on your Wi-Fi the same DNS test hostname and home service checks. The app scans when opened and refreshes while in use. Tap **Home configuration** in **Settings** to scan immediately.

A green dot above the gear means a server configuration is active. Edit the JSON file on the server to change these shared values. When the server is unavailable or you leave the network, the app uses your saved local settings.

## Set up home services

When using local settings, open **Settings** and add a name and a target for each service.

- **TCP** checks whether a hostname or an IPv4 or IPv6 address accepts a connection on the specified port.
- **HTTP(S)** requests a health URL without authentication. A status from 200 to 299 counts as success. For HTTPS, Android must trust the certificate.
- **mDNS** discovers services of the selected TCP service type on the current Wi-Fi network. The app resolves saved mDNS services before each check. You can also configure TCP and HTTP(S) endpoints manually.

## What the checks measure

All checks use the connected Wi-Fi network. When Wi-Fi is unavailable, the app skips the dependent checks.

The IPv4 and IPv6 checks connect to Cloudflare's public IP addresses over HTTPS. An HTTP response after successful TLS verification confirms connectivity for that IP family. One successful connection passes the internet check.

DNS and DNSv6 use Android's system resolver to query A and AAAA records for a configurable hostname. DNSv6 details also show whether an IPv6 DNS server configured by the Wi-Fi network responds to a direct query for `example.com`. The app skips the direct query when Android Private DNS is active or set to strict mode, or when the network provides no IPv6 DNS server address.

The app keeps configuration in private storage excluded from Android backups. It collects no telemetry and stores no check history. Public probes and DNS queries go to the destinations and resolvers described above.

## Build and install

Use Android SDK 35 and JDK 17 or 21.

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The Pixel 5 emulator covers the user interface and synthetic test services. Tests for Wi-Fi with mobile data available, Wi-Fi changes, IPv6 DNS transport, and mDNS on a physical Wi-Fi network still need a physical Pixel 5.

### Refresh screenshots

With each feature change, capture the affected screens and states in the gallery, and add captures for any new screen or state. Use an English Pixel 5 Android 14 emulator with a clean app install and synthetic service names and addresses. Use the home configuration server for the managed screens and disconnect it for the local screens.

```sh
adb -s emulator-5554 exec-out screencap -p > docs/screenshots/unchecked.png
```

Use the serial shown by `adb devices`, replace the filename for each state, and check the rendered gallery before submitting the feature.

## App updates

Install `NetworkCheck.apk` from the [GitHub releases](https://github.com/philipthamm/NetworkCheck/releases/latest).

The signed release app checks for updates over unmetered Wi-Fi at startup and periodically in the background. It verifies the APK size, SHA-256 digest, package name, version, and signature before installation. Android may ask you to allow the installation source or approve an individual update. In **Settings → App updates**, you can check manually or turn automatic updates on or off.

The original debug APK uses a different signature. To switch to the signed release, uninstall the debug app first. Uninstalling clears that app's local settings.

## CI and releases

Android CI builds and tests pull requests against `main`. After a successful run, the automerge workflow squash-merges an open, ready pull request from this repository if its current commit matches the tested commit.

For a release, increment `versionCode`, set `versionName`, and run `./gradlew :app:assembleRelease`. Use `tools/sign-release.sh` to sign the APK locally with the existing NetworkCheck signing key. Keep the key and password outside the repository and CI. Upload the generated `NetworkCheck.apk` and `SHA256SUMS` to the GitHub release for tag `v<versionName>`.

## Repository language

Use English for all repository content, including app text, code comments, documentation, and release notes. See [AGENTS.md](AGENTS.md) for the full rule.

## License

[MIT](LICENSE)
