#!/bin/bash
set -euo pipefail

project="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
site=/etc/nginx/conf.d/music.yuzusoft.cn.https.conf
snippet=/etc/nginx/snippets/musiccloud-android-updates.conf
include="    include $snippet;"
test -f "$site"

install -Dm0644 "$project/deployment/android/sync_updates.py" /usr/local/lib/musiccloud/sync_updates.py
install -Dm0644 "$project/deployment/public/musiccloud-android-updates.service" /etc/systemd/system/musiccloud-android-updates.service
install -Dm0644 "$project/deployment/public/musiccloud-android-updates.timer" /etc/systemd/system/musiccloud-android-updates.timer

backup="$(mktemp -d)"
trap 'rm -rf -- "$backup"' EXIT
cp -p "$site" "$backup/site"
if test -e "$snippet"; then cp -p "$snippet" "$backup/snippet"; fi
install -Dm0644 "$project/deployment/public/musiccloud-android-updates.conf" "$snippet"
if ! grep -Fxq "$include" "$site"; then
    if ! grep -Eq '^[[:space:]]+location / \{' "$site"; then
        rm -f -- "$snippet"
        if test -e "$backup/snippet"; then cp -p "$backup/snippet" "$snippet"; fi
        printf '%s\n' "Cannot locate the HTTPS proxy block in $site" >&2
        exit 1
    fi
    sed -i "/^[[:space:]]*location \/ {/i\\$include\n" "$site"
fi
if ! nginx -t || ! systemctl reload nginx; then
    cp -p "$backup/site" "$site"
    if test -e "$backup/snippet"; then cp -p "$backup/snippet" "$snippet"; else rm -f -- "$snippet"; fi
    exit 1
fi

systemctl daemon-reload
systemctl enable --now musiccloud-android-updates.timer
systemctl start musiccloud-android-updates.service
