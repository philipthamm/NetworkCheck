# NetworkCheck home configuration server

The server publishes one JSON configuration for all NetworkCheck apps on the same local network. The app discovers `_networkcheck._tcp` over mDNS and requests `GET /config.json` over IPv4. Install one server per network. The client treats multiple advertisers as a conflict and uses local settings.

## Install on Debian or Ubuntu

Run these commands from the repository root on the Linux server.

```sh
sudo apt install python3 avahi-daemon
sudo ./server/install.sh
sudo systemctl status networkcheck.service
curl --fail http://127.0.0.1:8769/config.json
```

The installer registers a systemd service and an Avahi advertisement. The initial configuration uses `example.com` and an empty service list. Re-running the installer updates the server files and preserves the existing configuration. The server listens on TCP 8769. The phone needs IPv4 access to the server and mDNS on the same link. Keep both services on trusted LAN interfaces. Anyone on that network can read the configuration in plaintext and can advertise a competing service. Keep credentials, tokens, private keys, and sensitive values out of the JSON. Do not forward the service to the internet.

On the phone, open NetworkCheck or tap the home service icon in the header and choose **Scan**. A green dot on the icon means the app loaded a valid configuration. A red dot means the app is using local settings. The app refreshes periodically while open and restores local settings if the server is unavailable or Wi-Fi changes.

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
