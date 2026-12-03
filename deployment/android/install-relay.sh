#!/usr/bin/env bash
set -euo pipefail

if [[ "$#" != 1 ]]; then
    echo "usage: sudo bash install-relay.sh PATH_TO_RELAY_EXPORT" >&2
    exit 2
fi
script_dir="$(cd -- "$(dirname -- "$BASH_SOURCE")" && pwd)"
bundle="$1"
python="$(printenv MUSICCLOUD_RELAY_PYTHON || echo python3)"
"$python" -c 'import sys; assert sys.version_info >= (3, 10), "Python 3.10 or later is required"'

getent group musiccloud-relay >/dev/null || groupadd --system musiccloud-relay
id -u musiccloud-relay >/dev/null 2>&1 || useradd --system --gid musiccloud-relay --no-create-home --shell /sbin/nologin musiccloud-relay
install -d -m 0755 /opt/musiccloud-android
install -d -m 0750 -o root -g musiccloud-relay /etc/musiccloud-android
install -m 0644 "$script_dir/relay.py" "$script_dir/requirements-relay.txt" /opt/musiccloud-android/
# Allow the unprivileged service to read its Python environment.
umask 022
venv=/opt/musiccloud-android/venv
"$python" -m venv --without-pip "$venv"
if ! "$venv/bin/python" -m pip --version >/dev/null 2>&1; then
    if ! "$venv/bin/python" -m ensurepip --upgrade; then
        bootstrap="$(mktemp -d)"
        trap 'rm -f -- "$bootstrap/get-pip.py"; rmdir -- "$bootstrap"' EXIT
        curl -fsSL --max-time 35 https://bootstrap.pypa.io/get-pip.py -o "$bootstrap/get-pip.py"
        "$venv/bin/python" "$bootstrap/get-pip.py" --disable-pip-version-check
    fi
fi
"$venv/bin/python" -m pip install --disable-pip-version-check -r /opt/musiccloud-android/requirements-relay.txt
if ! runuser -u musiccloud-relay -- "$venv/bin/python" -W ignore::DeprecationWarning -c 'import asyncssh'; then
    [[ "$(realpath -e "$venv")" == "$venv" ]]
    chmod -R a+rX -- "$venv"
    runuser -u musiccloud-relay -- "$venv/bin/python" -W ignore::DeprecationWarning -c 'import asyncssh'
fi
for file in relay.json ca.pem home.pub relay-token; do
    install -m 0640 -o root -g musiccloud-relay "$bundle/$file" "/etc/musiccloud-android/$file"
done
host_key=/etc/musiccloud-android/ssh_host_ecdsa_key
if [[ ! -f "$host_key" ]]; then
    ssh-keygen -q -t ecdsa -b 256 -f "$host_key" -N '' -C musiccloud-android-relay
fi
chown root:musiccloud-relay "$host_key"
chmod 0640 "$host_key"
install -m 0644 "$script_dir/musiccloud-android-relay.service" /etc/systemd/system/
systemctl daemon-reload
systemctl enable musiccloud-android-relay.service
systemctl restart musiccloud-android-relay.service
port=$("$venv/bin/python" -c 'import json, sys; print(int(json.load(open(sys.argv[1]))["ssh_port"]))' "$bundle/relay.json")
for attempt in {1..10}; do
    pid=$(systemctl show -p MainPID --value musiccloud-android-relay.service)
    if [[ "$pid" -gt 0 ]] && ss -H -ltnp "sport = :$port" | grep -F "pid=$pid,"; then
        cat "$host_key.pub"
        exit 0
    fi
    sleep 1
done
journalctl -u musiccloud-android-relay.service --no-pager -n 15 >&2
echo "MusicCloud SSH relay did not start listening on TCP port $port." >&2
exit 1
