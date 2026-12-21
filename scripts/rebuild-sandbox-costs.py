"""Reconstruct missing A-D inputs in verified global-plan exports, without changing the ledger."""

import argparse
import json
import math
from collections import defaultdict
from datetime import datetime
from pathlib import Path


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_equal(actual, expected, name):
    require(math.isclose(actual, expected, rel_tol=1e-8, abs_tol=1e-7),
            f"{name}: {actual} != {expected}")


def hours(start, end):
    seconds = (datetime.fromisoformat(end) - datetime.fromisoformat(start)).total_seconds()
    require(seconds >= 0, "Negative wait")
    return seconds / 3600


def ratio(value, base):
    return value / base if base > 0 else 0.0


def trip_cost(km, empty_km, rated, carried, driving, wait):
    require(0 <= carried <= rated + 1e-6, "Inconsistent payload")
    return dict(totalMileage=km, totalMileageWithoutThings=empty_km,
                totalTheoryCapacity=rated, totalRealityCapacity=carried,
                totalTransportTime=driving, totalWaitingTime=wait,
                worstTheoryRealityCapacity=rated - carried,
                worstWaitingTransportTime=ratio(wait, driving),
                worstLoss=0.5 * ratio(carried, rated) + 0.3 * (wait + driving))


def dispatch_cost(assignment, legs, vehicle, wait):
    # DataInitializer's multi-stop cost counts the pickup approach separately.
    legs = sorted(legs, key=lambda leg: leg["sequence_index"])
    require(legs and [leg["sequence_index"] for leg in legs] == list(range(len(legs))),
            "Missing or duplicate leg")
    require(legs[0]["load_state"] == "EMPTY", "Missing pickup approach")
    empty = legs[0]["distance_meters"] / 1000
    km = sum(leg["distance_meters"] for leg in legs[1:]) / 1000
    seconds = sum(leg["driving_seconds"] for leg in legs)
    check_equal((km + empty) * 1000, assignment["total_distance_meters"], "Planned distance")
    check_equal(seconds, assignment["total_driving_seconds"], "Planned driving seconds")
    carried = sum(leg["current_load_tonnes"] * leg["distance_meters"] for leg in legs) / 1000
    return trip_cost(km, empty, km * vehicle["max_load_capacity"], carried, seconds / 3600, wait)


def executed_cost(segments, wait):
    km = sum(s["distance_meters"] for s in segments) / 1000
    empty = sum(s["distance_meters"] for s in segments if s["load_state"] == "EMPTY") / 1000
    rated = sum(s["capacity_tonnes"] * s["distance_meters"] for s in segments
                if s["load_state"] == "LOADED") / 1000
    carried = sum(s["load_tonnes"] * s["distance_meters"] for s in segments) / 1000
    driving = sum(s["driving_seconds"] for s in segments) / 3600
    return trip_cost(km, empty, rated, carried, driving, wait)


def aggregate(trips):
    totals = {}
    for field in trip_cost(0, 0, 0, 0, 0, 0):
        values = (trip[field] for trip in trips)
        totals[field] = max(values, default=0) if field.startswith("worst") else sum(values)
    return totals


def score(totals, saved, item_count, p95):
    # All original accumulators are checked for zero before reusing B/D's idle terms.
    wait = totals["totalWaitingTime"]
    drive = totals["totalTransportTime"]
    empty = totals["totalMileageWithoutThings"]
    rated = totals["totalTheoryCapacity"]
    carried = totals["totalRealityCapacity"]
    a = 0.5 * (wait + empty)
    b = (0.4 * ratio(empty, totals["totalMileage"]) + 0.35 * ratio(wait, drive)
         + 0.1 * totals["worstWaitingTransportTime"] + saved["costB"])
    c = 0.9 * (rated - carried) + 0.1 * totals["worstTheoryRealityCapacity"]
    d = (0.5 * ratio(carried, rated) + 0.2 * (wait + drive)
         + 0.2 * totals["worstLoss"] + saved["costD"])
    values = dict(zip("abcde", [a, b, c, d, saved["costE"]]))
    result = {"cost" + key.upper(): value for key, value in values.items()}
    result["allCost"] = sum(values.values()) / 5
    if item_count:
        normalized = {k: v / (item_count if k in "acd" else 1) / p95[k] for k, v in values.items()}
        result["experimentalOriginalP95"] = sum(normalized.values()) / 5
        result["normalizedComponents"] = normalized
    return {"costAccumulators": totals, "costs": result}


def group_by_assignment(rows):
    grouped = defaultdict(list)
    for row in rows:
        grouped[row["assignment_id"]].append(row)
    return grouped


def rebuild(ledger, p95):
    require(ledger["status"] == "COMPLETED" and ledger["integrity"] == "VERIFIED",
            "Expected completed export marked VERIFIED")
    require(len(ledger["ticks"]) == ledger["requestedLoops"] == ledger["completedLoops"],
            "Incomplete horizon")
    dispatched, last_dispatch, rows = {}, {}, []
    start = ledger["ticks"][0]["tick"]["tickStart"]
    for index, tick in enumerate(ledger["ticks"]):
        require(index == tick["tick"]["loopIndex"] == tick["evaluation"]["loopIndex"], "Tick mismatch")
        runtime = tick["facts"]["runtime"]
        db = tick["facts"]["database"]
        saved = runtime["costs"]
        require(len(runtime["costAccumulators"]) == 9 and all(v == 0 for v in runtime["costAccumulators"].values()),
                "This repair only applies to missing (all-zero) global plan accumulators")
        require(saved["costA"] == saved["costC"] == 0 and "planExecution" in runtime, "Unexpected cost source")
        check_equal(sum(saved["cost" + k] for k in "ABCDE") / 5, saved["allCost"], "Original AllCost")
        vehicles = {v["id"]: v for v in db["vehicle"]}
        assignments = {a["id"]: a for a in db["assignment"]}
        require(len(assignments) == len(db["assignment"]) and dispatched.keys() <= assignments.keys(),
                "Duplicate or disappearing assignments")
        legs = group_by_assignment(db["assignment_leg"])
        segments = group_by_assignment(db["transport_execution_segment"])
        require(segments.keys() <= assignments.keys(), "Orphan execution segment")
        waits = {(e["vehicle_id"], e["ended_sim_time"]): hours(e["started_sim_time"], e["ended_sim_time"])
                 for e in db["vehicle_wait_episode"] if e["end_reason"] == "ASSIGNMENT_CONFIRMED"}
        executed = []
        for aid, assignment in assignments.items():
            vehicle_id = assignment["vehicle_id"]
            at = assignment["created_time"]
            if aid not in dispatched:
                require(at == tick["tick"]["tickStart"], "Dispatch time differs from first observation")
                wait = hours(last_dispatch.get(vehicle_id, start), at)
                dispatched[aid] = dispatch_cost(assignment, legs[aid], vehicles[vehicle_id], wait)
                last_dispatch[vehicle_id] = at
            require((vehicle_id, at) in waits, f"Missing vehicle wait for assignment {aid}")
            executed.append(executed_cost(segments[aid], waits[vehicle_id, at]))
        actual = aggregate(executed)
        metrics = tick["evaluation"]["metrics"]
        for field, key in [("totalMileage", "vehicleTotalExecutedDistanceKm"),
                           ("totalMileageWithoutThings", "vehicleEmptyExecutedDistanceKm"),
                           ("totalRealityCapacity", "cargoExecutedTonneKm")]:
            check_equal(actual[field], metrics[key]["value"], key)
        if actual["totalTheoryCapacity"] > 0:
            check_equal(1 - actual["totalRealityCapacity"] / actual["totalTheoryCapacity"],
                        metrics["capacityWasteRatio"]["value"], "Capacity waste")
        count = len(db["shipment_item"])
        rows.append(dict(loopIndex=index, tickEnd=tick["tick"]["tickEnd"], itemCount=count,
                         dispatchCount=len(dispatched), original=saved,
                         dispatch=score(aggregate(dispatched.values()), saved, count, p95),
                         executed=score(actual, saved, count, p95)))
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("job", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--baseline", type=Path, default=Path("target/cost-baseline/baseline-result.json"))
    args = parser.parse_args()
    p95 = json.loads(args.baseline.read_bytes())["strategies"]["ORIGINAL"]["p95"]
    require(all(p95[k] > 0 for k in "abcde"), "Invalid ORIGINAL P95")
    search = json.loads((args.job / "search.json").read_bytes())
    steps = {s["executionId"]: s for s in search["steps"] if s["status"] == "SCORED_INPUT"}
    result = dict(job=args.job.name, originalP95=p95, selected=search["selected"]["executionId"],
                  baseline=search["baseline"]["executionId"], attempts=[])
    for path in sorted(args.job.glob("attempt-*/execution.json")):
        ledger = json.loads(path.read_bytes())
        eid = ledger["executionId"]
        require(path.with_name("execution-id.txt").read_text().strip() == eid, "Execution ID mismatch")
        step = steps.pop(eid)
        rows = rebuild(ledger, p95)
        result["attempts"].append(dict(attempt=path.parent.name, executionId=eid,
                                       lastTickSha256=ledger["lastTickSha256"], operator=step["operator"],
                                       gaScore=step["totalScore"], ticks=rows))
        del ledger
    require(not steps and result["attempts"], "Missing scored execution exports")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("x", encoding="utf-8") as output:
        json.dump(result, output, ensure_ascii=False, indent=2, allow_nan=False)


if __name__ == "__main__":
    main()
