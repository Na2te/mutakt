"""Resolve equal JUnit XML display names using the test events that produced that same report."""
from collections import Counter, defaultdict
import json


def resolve(xml_rows, descriptor_file):
    groups = defaultdict(list)
    for row in xml_rows:
        groups[(row["class"], row["name"])].append(row)
    duplicate_groups = {key for key, entries in groups.items() if len(entries) > 1}
    records = []
    if duplicate_groups:
        with descriptor_file.open(encoding="utf-8") as stream:
            records = [json.loads(line) for line in stream]
    resolved, evidence = [], []
    for (cls, label), entries in groups.items():
        if len(entries) == 1:
            resolved.append((cls + "|" + label, entries[0]))
            continue
        logical = [r for r in records if r["className"] == cls and label in (r["name"], r["displayName"])]
        if Counter(x["status"] for x in logical) != Counter(x["status"] for x in entries):
            raise ValueError("descriptor outcomes disagree with XML for " + cls + "|" + label)
        used = set()
        pending_failures = [x for x in entries if x["status"] == "FAILURE"]
        for event in logical:
            ancestry = [*event["parents"], event["name"]]
            # JSON retains delimiters and escaping of arbitrary JUnit display/descriptor names.
            key = cls + "|" + label + "|" + json.dumps(ancestry, ensure_ascii=False, separators=(",", ":"))
            if key in used:
                raise ValueError("ambiguous Gradle descriptor " + key)
            used.add(key)
            row = {"status": event["status"]}
            if event["status"] == "FAILURE":
                # Gradle may deserialize a worker exception as a placeholder. Only infer a type when
                # every remaining XML failure has the same type or the worker's original type matches.
                types = {r["failure"]["type"] for r in pending_failures}
                if "originalFailureType" in event:
                    error_type = event["originalFailureType"]
                else:
                    error_type = next(iter(types)) if len(types) == 1 else event["errorType"]
                match = next((r for r in pending_failures if r["failure"]["type"] == error_type), None)
                if match is None:
                    raise ValueError("ambiguous failure type for " + key)
                pending_failures.remove(match)
                row["failure"] = {"type": error_type, "details": event["message"] or ""}
            resolved.append((key, row))
            evidence.append({"identity": key, **event})
    return resolved, evidence
