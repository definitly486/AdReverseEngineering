# Multi-window QA plan

This branch is reserved for validating Android Freeform window behavior with isolated QA sessions. It does not automate rewarded-ad viewing across multiple AdCoin accounts or route production rewards to multiple accounts.

## Current baseline

- Base branch: `fix/work-profile-accessibility-bridge`
- MAX SDK dependency: `com.applovin:applovin-sdk:13.7.0`
- Current `MaxRewardedController` obtains the MAX rewarded object with `MaxRewardedAd.getInstance(adUnitId, activity)` and registers a listener on that object.
- The current app session and background viewing service are designed around one active account/session.

## Proposed QA-only implementation stages

1. Add a dedicated QA multi-window launcher that opens a bounded number of Freeform test activities.
2. Give every QA window a stable `windowId` and independent lifecycle/logging state.
3. Keep test-ad callbacks scoped to the window that initiated the test. Do not treat test callbacks as AdCoin rewards.
4. Keep the existing production login, token storage, reward verification, and background viewing flow unchanged.
5. Add diagnostics for task ID, activity instance, window bounds, ad-unit identifier (redacted/hashed in logs), load/display/hidden callbacks, and callback ownership.
6. Verify behavior on Android 10 and Android 12+ separately. If the device or MAX SDK does not support concurrent test placements in one process, report that limitation instead of silently sharing callbacks.

## Acceptance criteria

- Two or three QA windows can be launched and independently resized/moved in Freeform.
- Closing one QA window does not close or mutate another QA window.
- Callback ownership is unambiguous; a callback cannot be attributed to the wrong window.
- No production AdCoin token, reward, balance, or viewing counter is changed by QA sessions.
- Existing single-window production behavior remains unchanged.

## Important SDK investigation

The current source uses the MAX singleton accessor for the configured ad unit. Before implementing concurrent test placements, verify the exact behavior observed on the target device and SDK build: whether multiple Activity instances in the same process receive independent callbacks or share a singleton listener. The implementation must not assume independence based only on multiple controller objects.
