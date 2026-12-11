#!/usr/bin/env python3

import fcntl
import os
import signal
import subprocess
import sys
import time

from datetime import datetime
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from pathlib import Path


# ==========================================
# CONFIGURATION
# ==========================================

SCRIPT_DIR = Path(__file__).resolve().parent

LOGIN_SCRIPT = SCRIPT_DIR / "adcoin_login.py"
LOG_FILE = SCRIPT_DIR / "adcoin_balance.log"
LOCK_FILE = SCRIPT_DIR / "adcoin_balance.lock"
PID_FILE = SCRIPT_DIR / "adcoin_balance.pid"

INTERVAL = 60
PERIOD_10MIN = 10
PERIOD_1HOUR = 60

# 1 AdCoin unit = 0.009 RUB
COIN_TO_RUB = Decimal("0.009")
RUBLE = Decimal("0.01")

lock_handle = None


# ==========================================
# SINGLE INSTANCE PROTECTION
# ==========================================

def acquire_instance_lock():
    global lock_handle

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
# PID / PROCESS MANAGEMENT
# ==========================================

def read_pid():
    try:
        return int(PID_FILE.read_text(encoding="utf-8").strip())
    except (OSError, ValueError):
        return None


def process_is_running(pid):
    if pid is None or pid <= 0:
        return False

    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True


def remove_own_pid_file():
    try:
        if read_pid() == os.getpid():
            PID_FILE.unlink(missing_ok=True)
    except OSError:
        pass


def start_background():
    existing_pid = read_pid()

    if process_is_running(existing_pid):
        print(f"AdCoin monitor is already running (PID {existing_pid}).")
        return 0

    PID_FILE.unlink(missing_ok=True)

    process = subprocess.Popen(
        [sys.executable, str(Path(__file__).resolve()), "foreground"],
        cwd=str(SCRIPT_DIR),
        stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        start_new_session=True,
        close_fds=True
    )

    # The child creates the PID file only after acquiring the lock.
    for _ in range(30):
        time.sleep(0.1)

        if process.poll() is not None:
            print("Failed to start AdCoin monitor. Check the log file.")
            return 1

        pid = read_pid()
        if pid == process.pid and process_is_running(pid):
            print(f"AdCoin monitor started in background (PID {pid}).")
            print(f"Log: {LOG_FILE}")
            return 0

    print("Monitor process was started, but its PID file was not created.")
    print(f"Check the log file: {LOG_FILE}")
    return 1


def stop_background():
    pid = read_pid()

    if not process_is_running(pid):
        PID_FILE.unlink(missing_ok=True)
        print("AdCoin monitor is not running.")
        return 0

    try:
        os.kill(pid, signal.SIGTERM)
    except ProcessLookupError:
        PID_FILE.unlink(missing_ok=True)
        print("AdCoin monitor is not running.")
        return 0

    print(f"Stop signal sent to AdCoin monitor (PID {pid}).")
    return 0


def show_status():
    pid = read_pid()

    if process_is_running(pid):
        print(f"AdCoin monitor is running (PID {pid}).")
        print(f"Log: {LOG_FILE}")
    else:
        PID_FILE.unlink(missing_ok=True)
        print("AdCoin monitor is not running.")

    return 0


# ==========================================
# COUNTERS
# ==========================================

previous_balance = None

earnings_10min = Decimal("0")
earnings_1hour = Decimal("0")

checks_10min = 0
checks_1hour = 0


# ==========================================
# CURRENCY FORMATTING
# ==========================================

def to_rubles(amount):
    return (amount * COIN_TO_RUB).quantize(RUBLE, rounding=ROUND_HALF_UP)


def format_rubles(amount, signed=False):
    value = to_rubles(amount)
    if signed:
        return f"{value:+.2f} ₽"
    return f"{value:.2f} ₽"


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
            sys.executable,
            str(LOGIN_SCRIPT),
            "balance"
        ],
        capture_output=True,
        text=True,
        timeout=50,
        cwd=str(SCRIPT_DIR)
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

def handle_shutdown_signal(signum, frame):
    raise KeyboardInterrupt


def main():

    global previous_balance
    global earnings_10min
    global earnings_1hour
    global checks_10min
    global checks_1hour

    acquire_instance_lock()

    PID_FILE.write_text(
        str(os.getpid()) + "\n",
        encoding="utf-8"
    )

    signal.signal(signal.SIGTERM, handle_shutdown_signal)
    signal.signal(signal.SIGHUP, handle_shutdown_signal)

    log("==========================================")
    log("AdCoin balance monitor started")
    log("Interval: 60 seconds")
    log("10-minute statistics: 10 successful checks")
    log("Hourly statistics: 60 successful checks")
    log(f"Conversion rate: 1 AdCoin = {COIN_TO_RUB} RUB")
    log("==========================================")

    while True:

        started = time.monotonic()

        try:

            balance = get_balance()

            if previous_balance is None:

                previous_balance = balance

                log(
                    f"Initial balance: {balance} AdCoin | "
                    f"{format_rubles(balance)}"
                )

            else:

                earned = balance - previous_balance
                previous_balance = balance

                earnings_10min += earned
                earnings_1hour += earned

                checks_10min += 1
                checks_1hour += 1

                log(
                    f"Balance: {balance} AdCoin ({format_rubles(balance)}) | "
                    f"Last minute: {format_rubles(earned, signed=True)} | "
                    f"10 minutes: {format_rubles(earnings_10min, signed=True)} "
                    f"({checks_10min}/10) | "
                    f"1 hour: {format_rubles(earnings_1hour, signed=True)} "
                    f"({checks_1hour}/60)"
                )

                if checks_10min >= PERIOD_10MIN:

                    log("------------------------------------------")
                    log(
                        f"TOTAL EARNED IN 10 MINUTES: "
                        f"{format_rubles(earnings_10min, signed=True)}"
                    )
                    log("------------------------------------------")

                    earnings_10min = Decimal("0")
                    checks_10min = 0

                if checks_1hour >= PERIOD_1HOUR:

                    log("==========================================")
                    log(
                        f"TOTAL EARNED IN 1 HOUR: "
                        f"{format_rubles(earnings_1hour, signed=True)}"
                    )
                    log("==========================================")

                    earnings_1hour = Decimal("0")
                    checks_1hour = 0

        except subprocess.TimeoutExpired:
            log("ERROR: Balance request timed out")

        except KeyboardInterrupt:
            log("Monitor shutdown requested")
            break

        except Exception as error:
            log(f"ERROR: {error}")

        elapsed = time.monotonic() - started
        sleep_time = max(0, INTERVAL - elapsed)

        try:
            time.sleep(sleep_time)
        except KeyboardInterrupt:
            log("Monitor shutdown requested")
            break


# ==========================================
# ENTRY POINT
# ==========================================

if __name__ == "__main__":

    command = sys.argv[1].lower() if len(sys.argv) > 1 else "foreground"

    if len(sys.argv) > 2:
        print("Usage: adcoin_balance_monitor.py [start|stop|status|foreground]")
        sys.exit(2)

    if command == "start":
        sys.exit(start_background())

    if command == "stop":
        sys.exit(stop_background())

    if command == "status":
        sys.exit(show_status())

    if command != "foreground":
        print("Usage: adcoin_balance_monitor.py [start|stop|status|foreground]")
        sys.exit(2)

    try:
        main()

    except KeyboardInterrupt:
        log("Monitor interrupted")

    finally:
        log("AdCoin balance monitor stopped")
        remove_own_pid_file()
