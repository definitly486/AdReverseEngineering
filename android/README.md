# AdCoin Android client

Standalone Android client based on the API and integration findings in the parent repository.

The Android application ID is kept as `com.pavloffmedev.dcn`, matching the package found in the analyzed APK so the existing MAX app/ad-unit configuration can be used. Since the signing key is different, uninstall the official app before installing this debug APK; Android will not install it as an update over a differently signed package.

## Build

Requires JDK 17, Android SDK 35 and Gradle 8.9.

```bash
cd android
gradle --no-daemon assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Runtime configuration

Set these Gradle properties or environment variables when building:

- `APPLOVIN_SDK_KEY`
- `APPLOVIN_REWARDED_AD_UNIT_ID`

The MAX SDK key and rewarded ad-unit ID are intentionally not committed to source control. Configure them as GitHub Actions secrets for CI.

## GitHub Actions release

The workflow `.github/workflows/android.yml` builds and publishes a signed APK when
commits are pushed to `feature/fakestandby-overlay-protection` (it also retains the
existing release triggers for the other configured feature branches). It can also
be started manually from the Actions tab with **Run workflow**.

Configure these repository secrets under **Settings → Secrets and variables → Actions**:

Required for a signed release:

- `ANDROID_KEYSTORE_BASE64` — the complete release keystore file encoded as one Base64 string.
- `ANDROID_KEYSTORE_PASSWORD` — keystore password.
- `ANDROID_KEY_ALIAS` — key alias inside the keystore.
- `ANDROID_KEY_PASSWORD` — private-key password.

Recommended for MAX ads:

- `APPLOVIN_SDK_KEY` — MAX SDK key.
- `APPLOVIN_REWARDED_AD_UNIT_ID` — rewarded ad unit ID.

Create the Base64 value locally without adding the keystore to Git:

```sh
base64 < release.keystore | tr -d '\\n'
```

Copy the output into the `ANDROID_KEYSTORE_BASE64` secret. Keep the same keystore,
alias and passwords for every release; changing the signing identity prevents Android
from installing the new APK as an update over the previously installed signed build.

Each successful run uploads the APK and its SHA-256 checksum as a 30-day workflow
artifact and publishes a GitHub Release with a tag such as
`fakestandby-overlay-123`. Feature-branch releases are deliberately not marked as
the repository's latest stable release.

The workflow uses JDK 17, Gradle 8.9, Android SDK 35 and Build Tools 35.0.0.
The application version is generated from the Actions run number.

## Current integration boundary

Email-code login uses the confirmed `/login/sendCode` and `/login/validateCode` routes. Account data is read from `POST /adcoin/getUserData`, wallet state from `POST /adcoin/updateData`, and the withdrawal balance from `GET /withdrawal/methods/get/{token}`.

The reverse-engineering reports did not establish an AdCoin client-side reward-credit endpoint. The app therefore does not fabricate a claim request or locally increase the balance. After MAX's reward callback it polls the official wallet read endpoints and reports success only when the server balance increases.

MAX's server-to-server callback configuration is managed in the publisher's MAX dashboard and is not part of this client. The app sets MAX's user identifier to the AdCoin account ID when that ID is returned by the account API. If the profile response does not expose a usable ID, rewarded ads remain disabled rather than sending an access token as the user ID.

This is an initial implementation. Verify the API response schema and the publisher's MAX ad-unit configuration with a test account before production use.


## Launch directly in Android Freeform

On devices that support Freeform, use the repository-root `launch-freeform.sh`
script from a computer with ADB installed and the device connected with USB
debugging authorized:

```bash
sh ./launch-freeform.sh
```

The script enables Android's Freeform/resizable-activity settings and starts
`com.adcoin.client.MainActivity` with `--windowingMode 5`. MAX fullscreen
Activities then inherit the task's Freeform windowing mode, as long as Android
and the device firmware allow it.

Android does not expose a public app API that lets an ordinary third-party
application force its own launcher task into Freeform. Therefore, launching
the app by tapping its normal home-screen icon may still open it fullscreen;
use the ADB launcher script (or the device launcher's own “Freeform” action)
to start it in a floating window. No root access is required.

## Android 10 (API 29) compatibility

The Android module keeps its existing minimum SDK and can be installed on Android 10.
Android 10 does not provide `AccessibilityService.takeScreenshot()` (available from
Android 11 / API 30), so the MAX black-window detector uses the already-authorized
Shizuku shell's `screencap -p` command on API 29. Android 11 and newer continue to
use the Accessibility screenshot API. The detector still samples only the MAX
Freeform window bounds and retains the existing 60% / 3-second confirmation rule.
Shizuku authorization is required for both the Android 10 capture fallback and
the isolated MAX task removal.
