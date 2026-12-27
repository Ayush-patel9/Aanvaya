"""Drive a constant checkout request rate. Every fourth call exercises /checkout/fail."""

import argparse
import time
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from urllib.error import HTTPError
from urllib.request import urlopen


def drive(url, seconds, rate=12):
    def hit(index):
        path = "/checkout/fail" if index % 4 == 0 else "/checkout"
        try:
            with urlopen(url.rstrip("/") + path, timeout=4) as response:
                return response.status
        except HTTPError as error:
            with error:
                return error.code

    started = time.monotonic()
    with ThreadPoolExecutor(max_workers=max(rate * 2, 8)) as pool:
        calls = []
        for index in range(seconds * rate):
            time.sleep(max(0, started + index / rate - time.monotonic()))
            calls.append(pool.submit(hit, index))
        return Counter(call.result() for call in calls)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("url")
    parser.add_argument("--seconds", type=int, default=90)
    parser.add_argument("--rate", type=int, default=12)
    args = parser.parse_args()
    result = drive(args.url, args.seconds, args.rate)
    print(dict(result))
    if result.keys() - {200, 503}:
        raise SystemExit("Unexpected HTTP statuses")
