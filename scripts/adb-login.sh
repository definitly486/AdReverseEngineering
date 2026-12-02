#!/bin/sh
set -eu

PACKAGE="com.pavloffmedev.dcn"
ACTIVITY="com.pavloffmedev.dcn/com.adcoin.client.MainActivity"
ADB_BIN="${ADB:-adb}"

if ! command -v "$ADB_BIN" >/dev/null 2>&1; then
    echo "adb не найден. Установите Android Platform Tools или задайте ADB=/path/to/adb." >&2
    exit 1
fi

"$ADB_BIN" wait-for-device

printf "Email AdCoin: "
IFS= read -r EMAIL
if [ -z "$EMAIL" ]; then
    echo "Email не может быть пустым." >&2
    exit 1
fi

"$ADB_BIN" shell am start -n "$ACTIVITY" \
    --ez adb_mode true \
    --es adb_email "$EMAIL"
unset EMAIL

printf "\nКод отправлен. Получите письмо на другом устройстве.\n"
printf "Код подтверждения: "
if [ -t 0 ]; then
    stty -echo
    trap 'stty echo' EXIT HUP INT TERM
fi
IFS= read -r CODE
if [ -t 0 ]; then
    stty echo
    trap - EXIT HUP INT TERM
fi
printf "\n"

if [ -z "$CODE" ]; then
    echo "Код не может быть пустым." >&2
    exit 1
fi

"$ADB_BIN" shell am start -n "$ACTIVITY" \
    --ez adb_mode true \
    --es adb_code "$CODE"
unset CODE

echo "Команда авторизации отправлена. После синхронизации аккаунта приложение включит бесконечный просмотр."
