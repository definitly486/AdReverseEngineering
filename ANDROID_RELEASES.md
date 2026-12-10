# Android release builds

GitHub Actions workflow: [Android Release](.github/workflows/android.yml).

## What triggers a release

- Push to `experiment/disable-webview-max-process` — build a signed Release APK and publish it as a GitHub Release. The workflow moves the repository's **Latest** release pointer to this build.
- Push to other configured development branches — build and retain the APK as a GitHub Actions Artifact.
- Push a tag matching `v*` — build an APK and publish a GitHub Release using that tag.
- `workflow_dispatch` — manually build the selected branch. For this experimental branch, the APK is also published as the latest GitHub Release.

The APK filename contains the short source commit SHA:

`AdReverseEngineering-<7-char-commit>-release.apk`

## Required GitHub Actions Secrets

Open **Settings → Secrets and variables → Actions → New repository secret** and add:

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | Signing keystore encoded as Base64, without line breaks |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | Signing key alias |
| `ANDROID_KEY_PASSWORD` | Signing key password |
| `APPLOVIN_SDK_KEY` | AppLovin SDK key |
| `APPLOVIN_REWARDED_AD_UNIT_ID` | Rewarded ad unit ID |

Generate the Base64 value locally:

```bash
base64 release.keystore | tr -d '\n'
```

Copy the output into `ANDROID_KEYSTORE_BASE64`. Never commit the keystore or passwords to Git.

## Manual release

After adding the required Secrets, open **Actions → Android Release → Run workflow** and select `experiment/disable-webview-max-process`. A successful run publishes the signed APK as the latest GitHub Release.

For a tagged release, create and push a tag:

```bash
git tag v1.0.0
git push origin v1.0.0
```
