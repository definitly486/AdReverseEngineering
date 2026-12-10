# Android release builds

GitHub Actions workflow: [Android Release](.github/workflows/android.yml).

## Что запускает сборку

- Push в поддерживаемые рабочие ветки — сборка подписанного Release APK и сохранение его в Actions Artifacts.
- Push тега вида `v1.2.3` — сборка APK и публикация GitHub Release с этим тегом.
- `workflow_dispatch` — ручная сборка выбранной в GitHub Actions ветки; APK появится в Artifacts.

Имя APK содержит короткий SHA исходного коммита:

`AdReverseEngineering-<7-char-commit>-release.apk`

## Обязательные GitHub Actions Secrets

Откройте **Settings → Secrets and variables → Actions → New repository secret** и добавьте:

| Secret | Значение |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | Keystore в Base64, без переносов строк |
| `ANDROID_KEYSTORE_PASSWORD` | Пароль keystore |
| `ANDROID_KEY_ALIAS` | Alias ключа подписи |
| `ANDROID_KEY_PASSWORD` | Пароль ключа |
| `APPLOVIN_SDK_KEY` | AppLovin SDK key приложения |
| `APPLOVIN_REWARDED_AD_UNIT_ID` | Rewarded ad unit ID |

Для получения Base64 из файла keystore:

```bash
base64 release.keystore | tr -d '\n'
```

Скопируйте вывод в Secret `ANDROID_KEYSTORE_BASE64`. Сам keystore и пароли не добавляйте в Git.

## Выпуск релиза

После добавления Secrets создайте и отправьте тег:

```bash
git tag v1.0.0
git push origin v1.0.0
```

После успешной сборки GitHub Actions создаст Release `v1.0.0` и приложит APK. Обычные push-сборки не создают отдельные GitHub Releases — их APK доступны в Artifacts соответствующего запуска.
