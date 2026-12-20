#!/bin/sh
set -eu

probe() {
    label=$1
    family=$2
    url=$3
    if metrics=$(curl --noproxy '*' "$family" --head --silent --output /dev/null \
        --connect-timeout 2 --max-time 4 --write-out 'http=%{http_code} seconds=%{time_total}' "$url"); then
        printf '%s ok %s\n' "$label" "$metrics"
    else
        code=$?
        printf '%s failed curl=%s %s\n' "$label" "$code" "$metrics"
    fi
}

gateway=$(ip -4 route show default | awk '$2 == "via" {print $3; exit}')
if [ -n "$gateway" ]; then
    probe gateway -4 "http://$gateway/" &
else
    printf '%s\n' 'gateway unavailable (no IPv4 default route)'
fi
probe ipv4 -4 'https://1.1.1.1/' &
probe ipv6 -6 'https://[2606:4700:4700::1111]/' &
wait
