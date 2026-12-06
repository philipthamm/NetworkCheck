# NetworkCheck

<img src="assets/branding/networkcheck.png" width="128" height="128" alt="PT logo with a Wi-Fi symbol">

NetworkCheck checks Wi-Fi, internet access, IPv4, IPv6, home services, DNS, and DNSv6. It runs on launch and repeats every five minutes while open. When you return to the app, it runs if the last check is at least five minutes old. It also reruns when Wi-Fi comes back after a check without Wi-Fi. Tap **Check Now** to run it immediately or a row to see its results. The app targets the Pixel 5 running Android 14.

## Screenshots

| Before a check | Checking | Results |
| --- | --- | --- |
| <img src="docs/screenshots/unchecked.png" width="220" alt="Gray dashed circles for unchecked rows and a red home configuration indicator"> | <img src="docs/screenshots/checking.png" width="220" alt="Check list with progress indicators"> | <img src="docs/screenshots/results.png" width="220" alt="Check results and a green indicator on the home configuration icon"> |

| Result details | Local settings | Server-managed settings |
| --- | --- | --- |
| <img src="docs/screenshots/details.png" width="220" alt="Details for a diagnostic check"> | <img src="docs/screenshots/settings-local.png" width="220" alt="Local settings with home configuration scan and editable checks"> | <img src="docs/screenshots/settings-managed.png" width="220" alt="Read-only DNS and service settings supplied by the home configuration server"> |

| Add a service | Discover a service | App updates |
| --- | --- | --- |
| <img src="docs/screenshots/add-service.png" width="220" alt="Dialog for adding a TCP service check"> | <img src="docs/screenshots/discover.png" width="220" alt="mDNS service type selection"> | <img src="docs/screenshots/updates.png" width="220" alt="Automatic app update settings"> |

| Home configuration and shared history | Update available |
| --- | --- |
| <img src="docs/screenshots/home-status.png" width="220" alt="Home configuration dialog with the active settings and recent checks from all users"> | <img src="docs/screenshots/update-available.png" width="220" alt="A green update indicator on the GitHub icon"> |

| Wi-Fi identification | Offline result queue | Empty server history |
| --- | --- | --- |
| <img src="docs/screenshots/wifi-identification.png" width="220" alt="Home configuration dialog explaining the precise location permission"> | <img src="docs/screenshots/results-queued.png" width="220" alt="Saved server settings with a result waiting to sync"> | <img src="docs/screenshots/history-empty.png" width="220" alt="Home configuration dialog when the server has no logged checks yet"> |

## Share settings on your home network

Install the [home configuration server](server/README.md) to give everyone on your Wi-Fi the same DNS test hostname and home service checks. The app scans when opened and refreshes while in use. Tap the home service icon in the header to view its status or scan immediately.

A green dot on the home service icon means the server is reachable. When it is offline, the app uses the settings last received on a known Wi-Fi access point and shows a red dot. On other networks it uses local settings. Edit the JSON file on the server to change the shared values.

## Sync check results

Allow precise location from the home configuration dialog so Android can provide the Wi-Fi name and access point. The app uses that information to remember where it found the server. On a familiar network it saves each eligible result, even if the server is offline. It sends pending results only when it rediscovers the same server on that Wi-Fi while open. The home configuration dialog shows how many are waiting.

**Check Now** always runs the checks. The app records unchanged sets of statuses at most once every five minutes for each Wi-Fi and server pairing. A change to any check status is recorded immediately. A result includes the Wi-Fi name, check time, and seven check statuses. The access point identifier stays on the device.

Tap the home service icon to view the server's current configuration and up to 20 recent reports from all users. The history shows the check time and each status. It omits users' names, Wi-Fi names, and report identifiers. Any client on the trusted LAN can read this history. Install the latest home service to enable it.

## Set up home services

When using local settings, open **Settings** and add a name and a target for each service.

- **TCP** checks whether a hostname or an IPv4 or IPv6 address accepts a connection on the specified port.
- **HTTP(S)** requests a health URL without authentication. A status from 200 to 299 counts as success. For HTTPS, Android must trust the certificate.
- **mDNS** discovers services of the selected TCP service type on the current Wi-Fi network. The app resolves saved mDNS services before each check. You can also configure TCP and HTTP(S) endpoints manually.

## What the checks measure

All checks use the connected Wi-Fi network. When Wi-Fi is unavailable, the app skips the dependent checks.

The IPv4 and IPv6 checks connect to Cloudflare's public IP addresses over HTTPS. An HTTP response after successful TLS verification confirms connectivity for that IP family. One successful connection passes the internet check.

DNS and DNSv6 use Android's system resolver to query A and AAAA records for a configurable hostname. DNSv6 details also show whether an IPv6 DNS server configured by the Wi-Fi network responds to a direct query for `example.com`. The app skips the direct query when Android Private DNS is active or set to strict mode, or when the network provides no IPv6 DNS server address.

The app keeps configuration and up to 512 pending results in private storage excluded from Android backups. It collects no telemetry. Public probes and DNS queries go to the destinations and resolvers described above.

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

Use the serial shown by `adb devices`, replace the filename for each state, and check the rendered gallery before submitting the feature. Capture the GitHub update indicator from an older signed build with a newer release available.

## App updates

Install `NetworkCheck.apk` from the [GitHub releases](https://github.com/philipthamm/NetworkCheck/releases/latest).

The signed release checks for a newer version over unmetered Wi-Fi at startup. The GitHub icon opens the repository and shows a green dot when it links to a newer release. Automatic updates also check periodically in the background. The app verifies the APK size, SHA-256 digest, package name, version, and signature before installation. Android may ask you to allow the installation source or approve an individual update. In **Settings → App updates**, you can check manually or turn automatic updates on or off.

The original debug APK uses a different signature. To switch to the signed release, uninstall the debug app first. Uninstalling clears that app's local settings.

## CI and releases

Android CI builds and tests pull requests against `main`. After a successful run, the automerge workflow squash-merges an open, ready pull request from this repository if its current commit matches the tested commit.

For a release, increment `versionCode`, set `versionName`, and run `./gradlew :app:assembleRelease`. Use `tools/sign-release.sh` to sign the APK locally with the existing NetworkCheck signing key. Keep the key and password outside the repository and CI. Upload the generated `NetworkCheck.apk` and `SHA256SUMS` to the GitHub release for tag `v<versionName>`.

## Repository language

Use English for all repository content, including app text, code comments, documentation, and release notes. See [AGENTS.md](AGENTS.md) for the full rule.

## License

[MIT](LICENSE)
