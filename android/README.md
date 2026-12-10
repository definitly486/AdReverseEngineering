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

The MAX SDK key and production rewarded ad-unit ID are intentionally not committed to source control. Configure them as GitHub Actions secrets for CI. The first QA slot uses the production `APPLOVIN_REWARDED_AD_UNIT_ID` through MAX. Additional QA slots use Google's official demo rewarded ad unit and sample AdMob app ID; they do not require a separate secret and never credit AdCoin.

## GitHub Actions signing

The workflow on branch `app` expects these repository secrets:

- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`
- `APPLOVIN_SDK_KEY`
- `APPLOVIN_REWARDED_AD_UNIT_ID`

Use the same keystore and alias for every build to preserve the APK signing identity.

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


## Multi-window test-ad QA

The first QA slot loads the production `APPLOVIN_REWARDED_AD_UNIT_ID` through AppLovin MAX and verifies a real reward against the selected AdCoin account balance. Every additional QA slot loads Google's official rewarded demo ad unit (`ca-app-pub-3940256099942544/5224354917`) using the Google Mobile Ads SDK and Google's sample app ID in the manifest. Google demo inventory is independent of MAX Test Mode, so the test slot can load while the MAX live slot remains configured for production traffic. The Google test reward callback is always ignored and never changes AdCoin balance.

The two SDKs can load their ads independently, but rewarded ads are fullscreen: do not attempt to display both fullscreen videos at the exact same time. The app reports separate load/show failures for each source.