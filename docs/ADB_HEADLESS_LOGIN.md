# ADB login without using the phone display

The launcher accepts one-time ADB intents. No email, verification code, or access token is written to app logs or persisted as plain text.

## Interactive helper

From the repository root, with the phone connected and authorized over ADB:

```sh
chmod +x scripts/adb-login.sh
./scripts/adb-login.sh
```

The helper asks for the AdCoin email, sends the code request, then asks for the one-time code with terminal echo disabled. After successful verification and wallet synchronization, the app automatically enables infinite viewing and starts the first available MAX rewarded ad.

## Manual commands

Send the email:

```sh
adb shell am start -n com.pavloffmedev.dcn/com.adcoin.client.MainActivity \
  --ez adb_mode true --es adb_email 'you@example.com'
```

After receiving the email, enter the code locally (do not put it in a shared log or chat):

```sh
read -rsp 'Verification code: ' ADB_CODE; printf '\\n'
adb shell am start -n com.pavloffmedev.dcn/com.adcoin.client.MainActivity \
  --ez adb_mode true --es adb_code "$ADB_CODE"
unset ADB_CODE
```

If the account is already authorized and only the automatic viewing session needs to be started:

```sh
adb shell am start -n com.pavloffmedev.dcn/com.adcoin.client.MainActivity \
  --ez adb_mode true --ez adb_start true
```

The activity uses `singleTop`, so the second command is delivered to the existing launcher activity. ADB mode also suppresses the automatic Shizuku Freeform relaunch, which would otherwise interrupt a headless login sequence.

The app still requires a valid MAX SDK key/ad unit and a server-returned AdCoin user ID. Android accessibility permission may also be needed for automatic ad closing.
