
#!/usr/bin/env python3

import fcntl
import subprocess
import sys
import time

from datetime import datetime
from decimal import Decimal, InvalidOperation
from pathlib import Path


# ==========================================
# CONFIGURATION
# ==========================================

SCRIPT_DIR = Path(__file__).resolve().parent

LOGIN_SCRIPT = SCRIPT_DIR / "adcoin_login.py"
LOG_FILE = SCRIPT_DIR / "adcoin_balance.log"
LOCK_FILE = SCRIPT_DIR / "adcoin_balance.lock"

INTERVAL = 60
PERIOD_10MIN = 10
PERIOD_1HOUR = 60


# ==========================================
# SINGLE INSTANCE PROTECTION
# ==========================================

lock_handle = open(LOCK_FILE, "w")

try:
    fcntl.flock(
        lock_handle.fileno(),
        fcntl.LOCK_EX | fcntl.LOCK_NB
    )
except BlockingIOError:
    print(
        "AdCoin monitor is already running. Exiting.",
        file=sys.stderr
    )
    sys.exit(1)


# ==========================================
# COUNTERS
# ==========================================

previous_balance = None

earnings_10min = Decimal("0")
earnings_1hour = Decimal("0")

checks_10min = 0
checks_1hour = 0


# ==========================================
# LOGGING
# ==========================================

def log(message):
    timestamp = datetime.now().strftime(
        "%Y-%m-%d %H:%M:%S"
    )

    line = f"{timestamp} | {message}"

    print(line, flush=True)

    with LOG_FILE.open("a", encoding="utf-8") as file:
        file.write(line + "\n")
        file.flush()


# ==========================================
# GET ADBALANCE
# ==========================================

def get_balance():

    if not LOGIN_SCRIPT.exists():
        raise FileNotFoundError(
            f"Login script not found: {LOGIN_SCRIPT}"
        )

    result = subprocess.run(
        [
            "python3",
            str(LOGIN_SCRIPT),
            "balance"
        ],
        capture_output=True,
        text=True,
        timeout=50
    )

    if result.returncode != 0:
        error = result.stderr.strip()

        if not error:
            error = result.stdout.strip()

        raise RuntimeError(error or "Balance request failed")

    output = result.stdout.strip()

    if not output:
        raise RuntimeError("Empty balance response")

    try:
        return Decimal(output.splitlines()[-1].strip())
    except InvalidOperation:
        raise RuntimeError(
            f"Invalid balance response: {output}"
        )


# ==========================================
# MAIN MONITOR
# ==========================================

def main():

    global previous_balance
    global earnings_10min
    global earnings_1hour
    global checks_10min
    global checks_1hour

    log("==========================================")
    log("AdCoin balance monitor started")
    log("Interval: 60 seconds")
    log("10-minute statistics: 10 successful checks")
    log("Hourly statistics: 60 successful checks")
    log("==========================================")

    while True:

        started = time.monotonic()

        try:

            balance = get_balance()

            # First successful check
            if previous_balance is None:

                previous_balance = balance

                log(
                    f"Initial balance: {balance}"
                )

            else:

                # Earnings since previous check
                earned = balance - previous_balance

                previous_balance = balance

                # Accumulate earnings
                earnings_10min += earned
                earnings_1hour += earned

                checks_10min += 1
                checks_1hour += 1

                # Current statistics
                log(
                    f"Balance: {balance} | "
                    f"Last minute: {earned:+} | "
                    f"10 minutes: {earnings_10min:+} "
                    f"({checks_10min}/10) | "
                    f"1 hour: {earnings_1hour:+} "
                    f"({checks_1hour}/60)"
                )

                # Every 10 successful intervals
                if checks_10min >= PERIOD_10MIN:

                    log("------------------------------------------")
                    log(
                        f"TOTAL EARNED IN 10 MINUTES: "
                        f"{earnings_10min:+}"
                    )
                    log("------------------------------------------")

                    earnings_10min = Decimal("0")
                    checks_10min = 0

                # Every 60 successful intervals
                if checks_1hour >= PERIOD_1HOUR:

                    log("==========================================")
                    log(
                        f"TOTAL EARNED IN 1 HOUR: "
                        f"{earnings_1hour:+}"
                    )
                    log("==========================================")

                    earnings_1hour = Decimal("0")
                    checks_1hour = 0

        except subprocess.TimeoutExpired:
            log("ERROR: Balance request timed out")

        except KeyboardInterrupt:
            log("Monitor stopped by user")
            break

        except Exception as error:
            log(f"ERROR: {error}")

        # Keep approximately 60-second intervals
        elapsed = time.monotonic() - started

        sleep_time = max(
            0,
            INTERVAL - elapsed
        )

        time.sleep(sleep_time)


# ==========================================
# ENTRY POINT
# ==========================================

if __name__ == "__main__":

    try:
        main()

    except KeyboardInterrupt:
        log("Monitor interrupted")

    finally:
        log("AdCoin balance monitor stopped")
