# AdCoin Android client

Android client with one application identity shared by Android's primary and managed (work) profiles.

## One APK, two isolated profiles

The APK uses the same package name in both profiles:

- Package: `com.pavloffmedev.dcn`
- AppLovin MAX SDK: `13.7.0`
- SDK key and rewarded ad-unit ID: the same build-time configuration in both profiles.

Android keeps application data, app processes, and profile-scoped settings separate between users. Install the same signed APK in the primary profile and in the managed profile. Do not install a second `com.pavloffmedev.dcn.copy` package: that separate package is not eligible to use the original MAX app/ad-unit configuration.

A managed/work profile must already exist and be unlocked. Create or enable it using Android's supported work-profile setup or your device's profile-management app. This project does not create a managed profile and cannot silently bypass the device's profile-owner policies.

## Build

Requires JDK 17, Android SDK 35 and Gradle 8.9.

```bash
cd android
gradle --no-daemon assembleRelease
```

The release APK is written to `app/build/outputs/apk/release/app-release.apk`.

## Install and launch in both profiles

Connect the device with USB debugging authorized. Find the work-profile user ID:

```bash
adb shell pm list users
```

The output normally contains user `0` (Owner) and a non-zero ID for `Work profile`. Pass that ID and the APK path to the helper script:

```bash
sh ./launch-dual-profile.sh WORK_PROFILE_USER_ID /path/to/AdReverse.apk
```

The script installs/updates the APK for the owner, enables the same package for the work-profile user, and starts both profile instances with Android Freeform windowing mode. If the APK is already installed in both profiles, the APK path can be omitted:

```bash
sh ./launch-dual-profile.sh WORK_PROFILE_USER_ID
```

To launch only one profile manually:

```bash
adb shell am start --user 0 --windowingMode 5 -n com.pavloffmedev.dcn/com.adcoin.client.MainActivity
adb shell am start --user WORK_PROFILE_USER_ID --windowingMode 5 -n com.pavloffmedev.dcn/com.adcoin.client.MainActivity
```

Freeform support and simultaneous visibility of windows from separate Android users depend on the device firmware and its multi-window implementation. The script requests Freeform; it cannot force firmware that disables multi-window or work-profile task display to support it.

Accessibility is configured per Android profile. Enable “AdReverse — кнопка закрытия рекламы” separately in the primary and work-profile accessibility settings if the device allows that service in the managed profile. Profile-owner policy may restrict it.

## Runtime configuration

Set these Gradle properties or environment variables when building:

- `APPLOVIN_SDK_KEY`
- `APPLOVIN_REWARDED_AD_UNIT_ID`

The MAX SDK key and rewarded ad-unit ID are not committed to source control. Configure them as GitHub Actions secrets. Both profile installations receive the same values because they use the same APK.

## GitHub Actions signing

The release workflow expects these repository secrets:

- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`
- `APPLOVIN_SDK_KEY`
- `APPLOVIN_REWARDED_AD_UNIT_ID`

Use the same keystore and alias for every build to preserve the APK signing identity.

## MAX and AdCoin account data

The two Android profiles have separate app data. Sign in to AdCoin in each profile as required. The MAX package identity and rewarded ad-unit ID are the same, but ad delivery and simultaneous ad playback are still subject to AppLovin eligibility, frequency controls, account/device policy, and the device's ability to keep both profile tasks visible.

The app sets MAX's user identifier to the AdCoin account ID when the account API returns a usable ID. If the profile response does not expose a usable ID, rewarded ads remain disabled rather than sending an access token as the user ID.

## Android 10 (API 29) compatibility

The Android module keeps its existing minimum SDK and can be installed on Android 10. Android 10 does not provide `AccessibilityService.takeScreenshot()` (available from Android 11 / API 30), so the MAX black-window detector uses the already-authorized Shizuku shell's `screencap -p` command on API 29. Android 11 and newer continue to use the Accessibility screenshot API. The detector samples only the MAX window bounds and retains the existing 60% / 3-second confirmation rule. Shizuku authorization is required for the Android 10 capture fallback and isolated MAX task removal.
