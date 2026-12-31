"""Deterministic rollout analysis for the pipeline workers."""
from decimal import Decimal
from math import isfinite, sqrt

REGRESSION = "REGRESSION_DETECTED"
STABLE = "NO_REGRESSION_DETECTED"
INCONCLUSIVE = "INCONCLUSIVE"
CRITICAL_Z = 1.6448536269514722


def measurement(window, name):
    value = window.get(name) if isinstance(window, dict) else None
    return value if type(value) in (int, float) and isfinite(value) and value >= 0 else float("nan")


def difference(after, before):
    return float(Decimal(str(after)) - Decimal(str(before)))


def inconclusive(reason, **details):
    return {"status": INCONCLUSIVE, "reason": reason, **details}


def error_signal(before_count, after_count, before_rate, after_rate, threshold):
    if not (before_rate <= 1 and after_rate <= 1):
        return inconclusive("Server error rates are missing or invalid")
    delta = difference(after_rate, before_rate)
    material = delta > 0 and delta >= threshold
    pooled = (before_count * before_rate + after_count * after_rate) / (before_count + after_count)
    result = {"method": "ONE_SIDED_TWO_PROPORTION_Z_TEST", "alpha": 0.05,
              "criticalZ": CRITICAL_Z, "absoluteIncrease": delta, "minimumIncrease": threshold}
    expected = min(before_count, after_count) * min(pooled, 1 - pooled)
    if not isfinite(expected) or expected < 5:
        return {**result, "status": INCONCLUSIVE if material else STABLE,
                "reason": "Expected counts are too small for the normal approximation" if material
                else "Observed error increase is below the configured minimum"}
    z = delta / sqrt(pooled * (1 - pooled) * (1 / before_count + 1 / after_count))
    result.update(zScore=z, status=REGRESSION if material and z >= CRITICAL_Z else STABLE)
    if not material:
        result["reason"] = "Observed error increase is below the configured minimum"
    elif z < CRITICAL_Z:
        result["reason"] = "Observed error increase did not reach statistical significance"
    return result


def latency_signal(before, after, relative, absolute):
    baseline = measurement(before, "p95LatencySeconds")
    release = measurement(after, "p95LatencySeconds")
    if not (isfinite(baseline) and isfinite(release)):
        return inconclusive("Matched p95 latency histograms are unavailable")
    delta = difference(release, baseline)
    return {"status": REGRESSION if delta > 0 and delta >= max(absolute, baseline * relative) else STABLE,
            "method": "P95_THRESHOLD", "baselineSeconds": baseline, "releaseSeconds": release,
            "absoluteIncreaseSeconds": delta, "minimumIncreaseSeconds": absolute,
            "minimumRelativeIncrease": relative}


def compare_release(payload):
    telemetry, rules = payload["telemetry"], payload["rules"]
    minimum = rules["minimumRequests"]
    threshold = rules["errorRateIncrease"]
    relative = rules["latencyRelativeIncrease"]
    absolute = rules["latencyAbsoluteIncreaseSeconds"]
    if not all(type(value) in (int, float) and isfinite(value) for value in (minimum, threshold, relative, absolute)):
        raise ValueError("Rules must be finite numbers")
    if minimum < 1 or not 0 <= threshold <= 1 or min(relative, absolute) < 0:
        raise ValueError("Rules are out of range")
    source = telemetry.get("status", "UNKNOWN")
    if source != "COLLECTED":
        return inconclusive("Matched telemetry is unavailable", telemetryStatus=source)
    before, after = telemetry.get("before", {}), telemetry.get("after", {})
    counts = measurement(before, "requestCount"), measurement(after, "requestCount")
    if not all(map(isfinite, counts)):
        return inconclusive("Request counts are missing or invalid")
    traffic = dict(minimumRequests=minimum, beforeRequests=counts[0], afterRequests=counts[1])
    if min(counts) < minimum:
        return inconclusive("Traffic is below the configured minimum", **traffic)
    rates = measurement(before, "serverErrorRate"), measurement(after, "serverErrorRate")
    errors = error_signal(*counts, *rates, threshold)
    latency = latency_signal(before, after, relative, absolute)
    statuses = {errors["status"], latency["status"]}
    result = dict(status=REGRESSION if REGRESSION in statuses else STABLE, metric="serverErrorRate",
                  threshold=threshold, signals=dict(serverErrorRate=errors, p95Latency=latency), **traffic)
    if statuses == {INCONCLUSIVE}:
        result.update(inconclusive("Neither signal had enough evidence for a decision"))
    if all(rate <= 1 for rate in rates):
        result.update(baselineRate=rates[0], releaseRate=rates[1], absoluteIncrease=difference(rates[1], rates[0]))
    return result


def rank_candidates(payload):
    candidates = payload["candidates"]
    use_model = payload["useModel"]
    if type(use_model) is not bool or not isinstance(candidates, list) or len(candidates) > 1000:
        raise ValueError("Invalid candidate list")

    def order(index):
        candidate = candidates[index]
        return (-candidate["modelScore"] if use_model else 0,
                candidate["baselineTraceCount"] - candidate["releaseTraceCount"],
                candidate["operation"], candidate["signal"])

    return {"order": sorted(range(len(candidates)), key=order)}
