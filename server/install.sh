#!/bin/sh
set -eu

if [ "$(id -u)" -ne 0 ]; then
    printf '%s\n' 'Run this installer as root.' >&2
    exit 1
fi

if [ ! -x /usr/bin/python3 ] || ! command -v avahi-daemon >/dev/null; then
    printf '%s\n' 'Install Python 3 and Avahi before running this installer.' >&2
    exit 1
fi

cd "$(dirname "$0")"
install -d -m 755 /usr/local/lib/networkcheck /etc/networkcheck
install -m 644 networkcheck-server.py /usr/local/lib/networkcheck/networkcheck-server.py
install -m 644 networkcheck.service /etc/systemd/system/networkcheck.service
install -m 644 networkcheck-avahi.service /etc/avahi/services/networkcheck.service
if [ ! -e /etc/networkcheck/config.json ]; then
    (umask 022; printf '%s\n' '{"version":1,"dnsName":"example.com","services":[]}' > /etc/networkcheck/config.json)
fi

systemctl daemon-reload
systemctl enable --now avahi-daemon.service networkcheck.service
systemctl restart networkcheck.service
systemctl reload avahi-daemon.service
printf '%s\n' 'NetworkCheck is installed. Edit /etc/networkcheck/config.json on this server.'
