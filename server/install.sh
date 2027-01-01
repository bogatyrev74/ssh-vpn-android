#!/bin/sh
# Installs or updates the UDP relay. Run as root from the directory holding these files.
set -eu
cd "$(dirname "$0")"
D=/opt/sshvpn-udp
install -d -m 755 "$D"
[ -x "$D/.venv/bin/python" ] || python3 -m venv "$D/.venv"
"$D/.venv/bin/pip" install -q --disable-pip-version-check --only-binary :all: uvloop || echo "uvloop unavailable, using plain asyncio"
install -m 644 udp_relay.py "$D/udp_relay.py"
install -m 644 sshvpn-udp.service /etc/systemd/system/sshvpn-udp.service
systemctl daemon-reload
systemctl enable -q sshvpn-udp
systemctl restart sshvpn-udp
sleep 1
systemctl --no-pager --lines=5 status sshvpn-udp
