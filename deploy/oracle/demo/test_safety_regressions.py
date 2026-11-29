"""서울 시각 경계/순수 계획의 결정성 및 보호 조건 회귀 검사."""
from collections import Counter
from datetime import datetime, timedelta
import json
import unittest
from unittest.mock import patch

import dataset
from safety import SafetyError, digest, validate, validate_temporal


def resolved_rows(plan):
    import demo
    rows = {table: [] for table in demo.load_contract()["tables"]}
    ids = {}
    for number, node in enumerate(plan["nodes"], 1):
        values = dict(id=number)
        for field, value in node["values"].items():
            if isinstance(value, tuple):
                value = ids[value[1]] if value[0] == "ref" else "hash-placeholder"
            elif isinstance(value, (list, dict)):
                value = json.dumps(value, ensure_ascii=False)
            if field in {"is_busy", "is_all_day", "is_read", "is_pinned", "is_default"}:
                value = bytes([value])
            values[field] = value
        if node["table"] == "workspace_members":
            values["active_user_id"] = values["user_id"]
        rows[node["table"]].append(values)
        ids[node["key"]] = number
    return rows


class TemporalSafety(unittest.TestCase):
    def test_midnight_day_month_leap_and_year_boundaries(self):
        samples = ["2026-11-29T00:00:00+09:00", "2026-11-29T08:59:59+09:00", "2026-11-29T09:05:00+09:00", "2026-11-29T15:30:00+09:00", "2026-11-29T16:00:00+09:00", "2026-11-29T23:59:59.999999+09:00", "2026-01-01T00:00:00+09:00", "2026-03-01T00:00:00+09:00", "2028-02-29T00:00:00+09:00", "2026-12-31T23:59:59+09:00"]
        for stamp in samples:
            with self.subTest(as_of=stamp):
                cutoff = dataset.parse_as_of(stamp).replace(tzinfo=None)
                plan = dataset.build("coffininess-demo-v1", cutoff.date().isoformat(), stamp)
                rows = resolved_rows(plan)
                validate_temporal(rows, cutoff)
                validate(rows)
                self.assertEqual(sum(dataset.report(plan)["counts"].values()), 1397)
                self.assertEqual(Counter(r["interview_status"] for r in rows["interview_schedules"]), {"COMPLETED": 12, "CANCELLED": 6, "CONFIRMED": 12})
                self.assertEqual(dataset.report(plan)["counts"], dataset.report(dataset.build(plan["dataset"], plan["anchor"], revision=1))["counts"])

    def test_snapshot_plan_and_equivalent_timezone_are_deterministic(self):
        plan = dataset.build("coffininess-demo-v1", "2026-11-29", "2026-11-29T00:00:00+09:00")
        equivalent = dataset.build("coffininess-demo-v1", "2026-11-29", "2026-11-28T15:00:00+00:00")
        self.assertEqual(digest(plan), digest(equivalent))
        with patch.object(dataset, "now_seoul", return_value=datetime(2026, 12, 2, tzinfo=dataset.SEOUL)):
            self.assertEqual(digest(plan), digest(dataset.build(plan["dataset"], plan["anchor"], plan["as_of"])))

    def test_workspace_accounts_and_reference_keys_are_unchanged(self):
        old = dataset.build("coffininess-demo-v1", "2026-11-29", revision=1)
        new = dataset.build("coffininess-demo-v1", "2026-11-29", "2026-11-29T00:00:00+09:00")
        self.assertEqual(new["tenant"], "16f608ee-c91d-5ff1-a788-da19ef49d81b")
        self.assertEqual(dataset.report(new)["accounts"], {"HR": "hr.16f608eec91d@example.invalid", "INTERVIEWER": "interviewer.16f608eec91d@example.invalid"})
        self.assertEqual([(n["table"], n["key"]) for n in old["nodes"]], [(n["table"], n["key"]) for n in new["nodes"]])
        for before, after in zip(old["nodes"], new["nodes"]):
            self.assertEqual({k: v for k, v in before["values"].items() if isinstance(v, tuple)}, {k: v for k, v in after["values"].items() if isinstance(v, tuple)})

    def test_future_or_naive_snapshot_and_future_anchor_are_rejected(self):
        current = datetime(2026, 11, 29, 0, tzinfo=dataset.SEOUL)
        with patch.object(dataset, "now_seoul", return_value=current):
            self.assertEqual(dataset.freeze_as_of(), current.isoformat())
            with self.assertRaises(SafetyError):
                dataset.freeze_as_of(current + timedelta(microseconds=1))
            with self.assertRaises(SafetyError):
                dataset.freeze_as_of("2026-11-29T00:00:00")
        with self.assertRaises(SafetyError):
            dataset.build("coffininess-demo-v1", "2026-11-30", current.isoformat())

    def test_validator_rejects_future_history_read_and_incomplete_interview(self):
        cutoff = datetime(2026, 11, 29, 0)
        for field in ("created_at", "updated_at", "occurred_at", "responded_at", "read_at"):
            with self.subTest(field=field), self.assertRaises(SafetyError):
                validate_temporal({"sample": [{field: cutoff + timedelta(microseconds=1)}]}, cutoff)
        with self.assertRaises(SafetyError):
            validate_temporal({"interview_schedules": [{"interview_status": "COMPLETED", "scheduled_at": cutoff - timedelta(minutes=30), "duration_minutes": 60}]}, cutoff)
        with self.assertRaises(SafetyError):
            validate_temporal({"notifications": [{"created_at": cutoff, "updated_at": cutoff, "read_at": cutoff - timedelta(minutes=1)}]}, cutoff)


if __name__ == "__main__":
    unittest.main(verbosity=2)
