# NetworkCheck home configuration server

The server publishes one JSON configuration for all NetworkCheck apps on the same local network. The app discovers `_networkcheck._tcp` over mDNS and requests `GET /config.json` over IPv4. Install one server per network. During discovery, if several distinct providers resolve on the same Wi-Fi subnet, the app keeps its saved settings and waits for a unique server before syncing.

## Install on Debian or Ubuntu

Run these commands from the repository root on the Linux server.

```sh
sudo apt install python3 avahi-daemon
sudo ./server/install.sh
sudo systemctl status networkcheck.service
curl --fail http://127.0.0.1:8769/config.json
```

The installer registers a systemd service and an Avahi advertisement. The initial configuration uses `example.com` and an empty service list. Re-running the installer updates the server files and preserves the existing configuration. The server listens on TCP 8769. The phone needs IPv4 access to the server and mDNS on the same link. Keep both services on trusted LAN interfaces. Anyone on that network can read the configuration in plaintext and can advertise a competing service. Keep credentials, tokens, private keys, and sensitive values out of the JSON. Do not forward the service to the internet.

On the phone, open NetworkCheck or open **Home Service** from the header and tap the search icon to scan. A green dot on the home service icon means the app loaded a valid configuration. A gray dot indicates discovery or a disconnected Wi-Fi network. A red dot indicates the server is unavailable. With Wi-Fi identification enabled, the app verifies the remembered address before scanning and can use the configuration it last received on that access point. On other networks it uses local settings.

## Write the configuration

Edit `/etc/networkcheck/config.json` on the server. Use UTF-8 JSON, at most 64 KiB, and the fields in [config.schema.json](config.schema.json). Start from [config.example.json](config.example.json) and replace its example records with the endpoints you intend to check.

| Field | Required value |
| --- | --- |
| `version` | Integer `1`. |
| `dnsName` | Hostname for the A and AAAA queries, such as `example.com`. Supply a hostname without a URL, port, or wildcard. |
| `services` | Array of up to 64 service objects in display order. Use `[]` when no home services should be checked. |

Every service requires a nonblank `label` for display, up to 64 characters, and one of these `mode` values. Include only the listed fields for that mode.

| Mode | Additional fields | Example |
| --- | --- | --- |
| `tcp` | `host` is a hostname or IPv4 or IPv6 address. `port` is an integer from 1 to 65535. | `{"label":"Files","mode":"tcp","host":"files.example.test","port":445}` |
| `http` | `url` is a full HTTP or HTTPS health URL without credentials, query, or fragment. | `{"label":"Status","mode":"http","url":"https://status.example.test/health"}` |
| `mdns` | `name` is the exact advertised DNS-SD instance name, up to 64 characters. `type` is its advertised TCP service type. | `{"label":"Dashboard","mode":"mdns","name":"Example dashboard","type":"_http._tcp"}` |

An agent preparing the file can validate it against the schema with Python and the optional `python3-jsonschema` package. Run this from the checkout and substitute the path to the candidate file.

```sh
python3 -m jsonschema -i ./server/config.example.json ./server/config.schema.json
```

Place the validated file on the server, written and owned by root with mode `0644`. Install to a temporary file in the same directory and then rename it over the configuration so clients always read a complete file.

```sh
sudo install -o root -g root -m 0644 ./config.json /etc/networkcheck/config.json.new
sudo mv /etc/networkcheck/config.json.new /etc/networkcheck/config.json
```

Changes apply on the next app refresh. The service reads the file on every request.

## Store and inspect results

Re-run the installer to enable result synchronization and shared history on an existing server. The installer preserves `/etc/networkcheck/config.json` and existing reports. Enable precise location on the phone so the app can associate a result with its Wi-Fi.

The server stores up to 10,000 received records in `/var/lib/networkcheck/results.db`. The app sends the SSID, completion time, check statuses, optional diagnostics, and a random report ID over the same LAN connection it uses for configuration. Treat the results database as private and keep its state directory when upgrading or restoring this server. The service identity is stored in the same database.

```sh
sudo python3 -c 'import sqlite3; db = sqlite3.connect("file:/var/lib/networkcheck/results.db?mode=ro", uri=True); print(*db.execute("SELECT ssid, checked_at, checks FROM results ORDER BY rowid DESC LIMIT 10"), sep="\n")'
```

`GET /config.json` includes the server UUID in the `X-NetworkCheck-Server-Id` header. The app posts an `application/json` document to `/results` with integer `version` set to `1`, the matching `serverId`, and an array of 1–32 `reports`. Each report has a UUID `id`, a nonempty `ssid` of up to 64 UTF-8 bytes, `checkedAt` in Unix milliseconds, and `checks`. The check keys are `wifi`, `internet`, `ipv4`, `ipv6`, `home`, `dns`, and `dns_v6`. The values are `pass`, `fail`, `warning`, or `skipped`. New clients include an optional `diagnostic` string of up to 3,000 characters when the server advertises `X-NetworkCheck-Diagnostics: 1`. The string can include local addresses, probe targets, and short client and access point identifiers. The server adds storage for this field when it starts and keeps existing reports. New clients send status-only results to older servers. The server acknowledges stored batches with HTTP 204 and ignores repeated report IDs. The UUID identifies the installation. Keep access restricted to the trusted LAN.

`GET /results` returns JSON with `version` set to `1` and a `reports` array of up to 20 checks from all clients, newest check time first. Each entry contains `checkedAt` and `checks`. Include the request header `X-NetworkCheck-Diagnostics: 1` to receive the optional `diagnostic` field. The response carries the same `X-NetworkCheck-Server-Id` header as the configuration. The **Home Service** page reads this history over the trusted LAN, where it is available without authentication.

## Measure the wired uplink

On a wired Linux host with `curl` and `ip` installed, you can log gateway, public IPv4, and public IPv6 reachability every 30 seconds. The systemd journal records the result and duration for each probe. Compare those timestamps with a phone report to differentiate a phone or Wi-Fi issue from an outage also visible on the wired network. An outage shorter than the interval can fall between samples.

```sh
sudo install -m 644 server/networkcheck-uplink.sh /usr/local/lib/networkcheck/
sudo install -m 644 server/networkcheck-uplink.service server/networkcheck-uplink.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now networkcheck-uplink.timer
journalctl -u networkcheck-uplink.service --since today
```
