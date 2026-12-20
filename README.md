# NetworkCheck

<img src="assets/branding/networkcheck.png" width="128" height="128" alt="PT logo with a Wi-Fi symbol">

NetworkCheck checks Wi-Fi, internet access, IPv4, IPv6, home services, DNS, and DNSv6. It starts the connectivity checks on launch while it looks for the Home Service. DNS and home service checks use the settings selected after discovery. The app repeats the checks every five minutes while open. When you return to the app, it runs if the last check is at least five minutes old. It also reruns when Wi-Fi comes back after a check without Wi-Fi. Tap **Check Now** to run it immediately or a row to open its details. Tap **Copy** to copy the check name, status, and details. The app targets the Pixel 5 running Android 14.

## Screenshots

| Checking at launch | Results | Rechecking after a Home Service update | After editing local settings |
| --- | --- | --- | --- |
| <img src="docs/screenshots/checking.png" width="220" alt="Connectivity results appear while the app searches for the Home Service"> | <img src="docs/screenshots/results.png" width="220" alt="Check results and a green Home Service indicator"> | <img src="docs/screenshots/rechecking.png" width="220" alt="Home services being checked again after the app receives updated server settings"> | <img src="docs/screenshots/unchecked.png" width="220" alt="Gray dashed circles for checks whose local settings changed"> |

| Copyable result details | IPv6 connectivity failure | Local settings | Server-managed settings |
| --- | --- | --- | --- |
| <img src="docs/screenshots/details.png" width="220" alt="Diagnostic details with a Copy button"> | <img src="docs/screenshots/ipv6-details.png" width="220" alt="IPv6 details show the endpoint, HTTPS response, and latency"> | <img src="docs/screenshots/settings-local.png" width="220" alt="Local settings with home configuration scan and editable checks"> | <img src="docs/screenshots/settings-managed.png" width="220" alt="Read-only DNS and service settings supplied by the home configuration server"> |

| Add a service | Discover a service | App updates | Manual update over mobile data |
| --- | --- | --- | --- |
| <img src="docs/screenshots/add-service.png" width="220" alt="Dialog for adding a TCP service check"> | <img src="docs/screenshots/discover.png" width="220" alt="mDNS service type selection"> | <img src="docs/screenshots/updates.png" width="220" alt="Automatic app update settings"> | <img src="docs/screenshots/updates-mobile.png" width="220" alt="Manual update check available over mobile data with automatic updates turned off"> |

| Home Service and shared history | Filtered history | Background permission | Update available |
| --- | --- | --- | --- |
| <img src="docs/screenshots/home-status.png" width="220" alt="Home Service page with background checks enabled and recent checks from all users"> | <img src="docs/screenshots/history-filtered.png" width="220" alt="Home Service history filtered to failed IPv4 checks"> | <img src="docs/screenshots/background-permission.png" width="220" alt="Home Service explains where to allow background Wi-Fi identification in Android settings"> | <img src="docs/screenshots/update-available.png" width="220" alt="A green update indicator on the GitHub icon"> |

| Saved network diagnostics |
| --- |
| <img src="docs/screenshots/history-diagnostics.png" width="220" alt="Saved diagnostic report comparing the gateway, Home Service by IP, and a failed hostname lookup"> |

| Wi-Fi identification | Offline result queue | Empty server history | Background checks off |
| --- | --- | --- | --- |
| <img src="docs/screenshots/wifi-identification.png" width="220" alt="Home Service page explaining the precise location permission"> | <img src="docs/screenshots/results-queued.png" width="220" alt="Saved server settings with a result waiting to sync"> | <img src="docs/screenshots/history-empty.png" width="220" alt="Home Service page when the server has no logged checks yet"> | <img src="docs/screenshots/background-off.png" width="220" alt="Home Service with background checks switched off"> |

## Share settings on your home network

Install the [home configuration server](server/README.md) to give everyone on your Wi-Fi the same DNS test hostname and home service checks. The app checks the remembered server on launch and scans when it needs to discover an address. Tap the home service icon in the header to open **Home Service**. The search icon on that page starts a fresh LAN scan.

A gray dot indicates that the app is checking for the server or that Wi-Fi is disconnected. Green means the server is reachable. When it is offline, the app uses the settings last received on a known Wi-Fi access point and shows a red dot. On other networks it uses local settings. Edit the JSON file on the server to change the shared values. When the app detects a change to the active settings from the Home Service, it runs the checks again as soon as the app is open and any active run finishes.

## Sync check results

Allow precise location from **Home Service** so Android can provide the Wi-Fi name and access point. The app uses that information to remember where it found the server. On a familiar network it saves each eligible result, even if the server is offline. It sends pending results when it verifies the same server on that Wi-Fi. **Home Service** shows how many are waiting.

**Check Now** always runs the checks. The app records unchanged sets of statuses at most once every five minutes for each Wi-Fi and server pairing. A change to any check status is recorded immediately. A result includes the Wi-Fi name, check time, and seven check statuses. The access point identifier stays on the device.

**Home Service** shows the current configuration and up to 20 recent reports from all users. Find a report by date, time, or a phrase such as `IPv6 Failed`. Choose a check and a status to narrow the results. With **All checks** selected, the status filter matches any check in the report. Tap **View diagnostics** to see a report's start time, Wi-Fi signal and access point identifier, probe durations, and failure details. The device and access point identifiers are generated by the app so you can compare reports without exposing the Wi-Fi access point's MAC address. Reports can include local IP addresses and configured service names. Any client on the trusted LAN can read them.

## Background checks

Open **Home Service** while connected to your Wi-Fi and let the app find and remember the server. Leave **Background checks** on. After allowing precise location, tap **Open app permissions** and select **Permissions → Location → Allow all the time** in Android settings. Android requires this access to identify Wi-Fi while the app is closed. NetworkCheck uses it for the Wi-Fi name and access point.

Android schedules a check about every 15 minutes on a saved Wi-Fi network. The schedule survives a reboot. Android can delay runs when the phone is idle or restricts background activity. A force stop pauses the schedule until you reopen the app. A run requires a connection to a saved Wi-Fi access point and can measure an internet outage while that Wi-Fi is still connected.

Background checks use the server settings last saved for that access point when the Home Service is offline. Results remain queued and are sent on a later check when the same server can be verified. The reports appear in the shared history alongside foreground runs. A recorded Wi-Fi loss or access point change can be uploaded after reconnecting to the same Home Service. The app observes these events while open or during an active background check. Android schedules background runs approximately every 15 minutes.

## Set up home services

When using local settings, open **Settings** and add a name and a target for each service.

- **TCP** checks whether a hostname or an IPv4 or IPv6 address accepts a connection on the specified port.
- **HTTP(S)** requests a health URL without authentication. A status from 200 to 299 counts as success. For HTTPS, Android must trust the certificate.
- **mDNS** discovers services of the selected TCP service type on the current Wi-Fi network. The app resolves saved mDNS services before each check. You can also configure TCP and HTTP(S) endpoints manually.

## What the checks measure

All checks use the connected Wi-Fi network. When Wi-Fi is unavailable, the app skips the dependent checks.

The IPv4 and IPv6 checks connect to Cloudflare's public IP addresses over HTTPS. The IPv6 check tries Google Public DNS over HTTPS if the Cloudflare attempt fails. An HTTP response after successful TLS verification confirms connectivity for that IP family. One successful connection passes the internet check. When Wi-Fi is connected and neither IPv6 probe succeeds, the IPv6 check fails. Its details report a missing IPv6 address or route when Android provides that information.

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
adb -s emulator-5554 exec-out screencap -p > docs/screenshots/checking.png
```

Use the serial shown by `adb devices`, replace the filename for each state, and check the rendered gallery before submitting the feature. Capture the GitHub update indicator from an older signed build with a newer release available.

## Investigate a failed check

An IPv4 or IPv6 HTTPS failure triggers an alternate provider check and a retry of the original target. The family check shows a warning if either follow-up succeeds. A report with a failure or warning includes direct probes to the Wi-Fi gateway and Home Service by IP when their addresses are known. Compare the direct IP result with the configured home service result if it uses a hostname such as `openclaw.local`. The gateway check tries TCP port 80. Some gateways disallow this connection even when forwarding works.

For a separate view of the connection from a wired Linux host, see the [optional uplink measurements](server/README.md#measure-the-wired-uplink).

## App updates

Install `NetworkCheck.apk` from the [GitHub releases](https://github.com/philipthamm/NetworkCheck/releases/latest).

The signed release checks for a newer version immediately when opened using Android's active internet connection. The GitHub icon opens the repository and shows a green dot when it links to a newer release. Automatic downloads and periodic update checks use unmetered Wi-Fi. In **Settings → App updates**, tap **Check now** to check and start an update using any internet connection, including mobile data. This works even when automatic updates are turned off. The app verifies the APK size, SHA-256 digest, package name, version, and signature before installation. Android may ask you to allow the installation source or approve an individual update.

The original debug APK uses a different signature. To switch to the signed release, uninstall the debug app first. Uninstalling clears that app's local settings.

## CI and releases

Android CI builds and tests pull requests against `main`. After a successful run, the automerge workflow squash-merges an open, ready pull request from this repository if its current commit matches the tested commit.

For a release, increment `versionCode`, set `versionName`, and run `./gradlew :app:assembleRelease`. Use `tools/sign-release.sh` to sign the APK locally with the existing NetworkCheck signing key. Keep the key and password outside the repository and CI. Upload the generated `NetworkCheck.apk` and `SHA256SUMS` to the GitHub release for tag `v<versionName>`.

## Repository language

Use English for all repository content, including app text, code comments, documentation, and release notes. See [AGENTS.md](AGENTS.md) for the full rule.

## License

[MIT](LICENSE)
