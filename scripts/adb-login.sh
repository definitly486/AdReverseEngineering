#!/bin/sh
set -eu

PACKAGE="com.pavloffmedev.dcn"
ADB_BIN="${ADB:-adb}"

if ! command -v "$ADB_BIN" >/dev/null 2>&1; then
    echo "adb не найден. Установите Android Platform Tools или задайте ADB=/path/to/adb." >&2
    exit 1
fi

"$ADB_BIN" wait-for-device

# Resolve the installed app's actual launcher activity instead of assuming
# that the installed APK matches the source tree.
RESOLVE_OUTPUT=$("$ADB_BIN" shell cmd package resolve-activity --brief \
    -a android.intent.action.MAIN \
    -c android.intent.category.LAUNCHER \
    -p "$PACKAGE" 2>&1 || true)
ACTIVITY=$(printf '%s\n' "$RESOLVE_OUTPUT" | tr -d '\r' | tail -n 1)

case "$ACTIVITY" in
    */*) ;;
    *)
        echo "Не удалось найти launcher Activity пакета $PACKAGE." >&2
        echo "Ответ Android: $RESOLVE_OUTPUT" >&2
        echo "Проверьте установленный APK: adb shell pm path $PACKAGE" >&2
        exit 1
        ;;
esac

printf "Найдена Activity: %s\n" "$ACTIVITY"

printf "Email AdCoin: "
IFS= read -r EMAIL
if [ -z "$EMAIL" ]; then
    echo "Email не может быть пустым." >&2
    exit 1
fi

START_OUTPUT=$("$ADB_BIN" shell am start -n "$ACTIVITY" \
    --ez adb_mode true \
    --es adb_email "$EMAIL" 2>&1 || true)
unset EMAIL
printf '%s\n' "$START_OUTPUT"
if printf '%s\n' "$START_OUTPUT" | grep -Eq 'Error type|Error:'; then
    echo "Не удалось запустить приложение. Запрос кода не отправлен." >&2
    exit 1
fi

printf "\nПриложение получило команду с email. Доставка письма ещё не подтверждена.\n"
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

CODE_OUTPUT=$("$ADB_BIN" shell am start -n "$ACTIVITY" \
    --ez adb_mode true \
    --es adb_code "$CODE" 2>&1 || true)
unset CODE
printf '%s\n' "$CODE_OUTPUT"
if printf '%s\n' "$CODE_OUTPUT" | grep -Eq 'Error type|Error:'; then
    echo "Не удалось передать код приложению." >&2
    exit 1
fi

echo "Код передан приложению. Проверьте результат авторизации в приложении."
