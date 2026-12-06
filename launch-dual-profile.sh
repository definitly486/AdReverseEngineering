#!/bin/sh
set -eu

PACKAGE="com.pavloffmedev.dcn"
ACTIVITY="com.adcoin.client.MainActivity"
OWNER_USER="0"

usage() {
    echo "Использование: $0 WORK_PROFILE_USER_ID [APK_PATH]" >&2
    echo "Пример: $0 10 ./AdReverse-release.apk" >&2
    echo "Сначала проверьте ID профиля командой: adb shell pm list users" >&2
}

if ! command -v adb >/dev/null 2>&1; then
    echo "Ошибка: adb не найден в PATH" >&2
    exit 1
fi

if ! adb get-state >/dev/null 2>&1; then
    echo "Ошибка: Android-устройство не подключено или не авторизовано" >&2
    exit 1
fi

if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
    usage
    exit 2
fi

WORK_USER="$1"
APK="${2:-}"

case "$WORK_USER" in
    ''|*[!0-9]*|0)
        echo "Ошибка: укажите числовой ID рабочего профиля, отличный от 0." >&2
        usage
        exit 2
        ;;
esac

if [ -n "$APK" ]; then
    if [ ! -f "$APK" ]; then
        echo "Ошибка: APK не найден: $APK" >&2
        exit 1
    fi

    echo "Установка/обновление APK в основном профиле (user $OWNER_USER)..."
    adb install --user "$OWNER_USER" -r "$APK"
fi

USERS="$(adb shell pm list users | tr -d '\r')"
if ! printf '%s\n' "$USERS" | grep -Fq "UserInfo{$WORK_USER:"; then
    echo "Ошибка: user $WORK_USER отсутствует. Список профилей:" >&2
    printf '%s\n' "$USERS" >&2
    exit 1
fi

echo "Проверка пакета в основном профиле..."
if ! adb shell pm list packages --user "$OWNER_USER" | tr -d '\r' | grep -qx "package:$PACKAGE"; then
    echo "Ошибка: $PACKAGE не установлен для user $OWNER_USER." >&2
    echo "Передайте путь к APK вторым аргументом." >&2
    exit 1
fi

echo "Подключение той же установки пакета к рабочему профилю (user $WORK_USER)..."
adb shell pm install-existing --user "$WORK_USER" "$PACKAGE"

if ! adb shell pm list packages --user "$WORK_USER" | tr -d '\r' | grep -qx "package:$PACKAGE"; then
    echo "Ошибка: пакет не доступен для рабочего профиля user $WORK_USER." >&2
    echo "Проверьте, что профиль создан, разблокирован и не ограничен политикой администратора." >&2
    exit 1
fi

echo "Включение поддержки Freeform..."
adb shell settings put global enable_freeform_support 1
adb shell settings put global force_resizable_activities 1

echo "Запуск основного профиля в Freeform..."
adb shell am start --user "$OWNER_USER" --windowingMode 5 -n "$PACKAGE/$ACTIVITY"

sleep 2

echo "Запуск рабочего профиля в Freeform..."
adb shell am start --user "$WORK_USER" --windowingMode 5 -n "$PACKAGE/$ACTIVITY"

echo
echo "Обе команды запуска отправлены."
echo "Проверьте фактический режим и видимость окон на устройстве:"
echo "  adb shell dumpsys activity activities"
echo "  adb shell dumpsys window"
echo
echo "Если рабочий профиль приостановлен или заблокирован, разблокируйте его и повторите запуск."
