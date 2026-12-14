import unittest
from datetime import datetime, time, timedelta, timezone
from unittest.mock import Mock
from uuid import uuid4

from calendar_lib import Calendar
from feishu_sink import Feishu


DAY = timedelta(days=1)


class CalendarTests(unittest.TestCase):
    def setUp(self):
        self.zone = timezone(timedelta(hours=3))
        self.local = Calendar(zone=self.zone)
        self.addCleanup(self.local.close)
        self.day = datetime.now(self.zone).date()
        self.when = datetime.combine(self.day, time(23), timezone.utc)
        self.send = Mock()
        self.remote = Feishu(self.local, self.send, calendar_id=uuid4().hex)

    def test_intersection_and_ics(self):
        start = self.day - DAY
        key = self.local.upsert_event("demo", start, self.day)
        self.assertEqual(self.local.query_events(self.day, self.day + DAY), [])
        self.local.upsert_event("测试" * 30, start, self.day + DAY, key=key, description="a,\nb")
        self.assertEqual(len(self.local.query_events(self.day, self.day + DAY)), 1)
        text = self.local.export_ics()
        self.assertIn("a\\,\\nb", text)
        self.assertTrue(all(len(line.encode()) <= 75 for line in text.splitlines()))

    def test_feishu_exclusive_end_and_patch(self):
        key = self.local.upsert_event("demo", self.day, self.day + DAY)
        remote = uuid4().hex
        self.send.return_value = {"code": 0, "data": {"event": {"event_id": remote}}}
        self.remote.sync_calendar_item(key)
        self.assertEqual(self.send.call_args.args[2]["end_time"], {"date": self.day.isoformat()})
        self.local.upsert_event("demo", self.when, self.when + DAY, key=key)
        self.remote.sync_calendar_item(key)
        method, path, body = self.send.call_args.args
        self.assertEqual(method, "PATCH")
        self.assertTrue(path.endswith("/" + remote))
        self.assertEqual(body["start_time"]["timestamp"], str(int(self.when.timestamp())))

    def test_late_completion_and_replay(self):
        key = self.local.create_todo("demo", self.day - DAY, interval_days=3)
        self.assertEqual(self.local.due(self.day)[0]["overdue_days"], 1)
        successor = self.local.complete(key, self.when)
        self.assertEqual(self.local.complete(key, self.when + DAY), successor)
        self.assertEqual(self.local.due(self.day + DAY * 3), [])
        self.assertEqual([row["id"] for row in self.local.due(self.day + DAY * 4)], [successor])

    def test_one_off_and_rejected_input(self):
        key = self.local.create_todo("demo", self.day)
        with self.assertRaises(ValueError):
            self.local.create_todo("other", self.day, key=key)
        with self.assertRaises(ValueError):
            self.local.complete(key, self.when.replace(tzinfo=None))
        self.assertIsNone(self.local.complete(key, self.when))
        self.assertEqual(self.local.due(self.day + DAY), [])

    def test_remote_completion_and_retry(self):
        key = self.local.create_todo("demo", self.day, interval_days=2)
        first, second = uuid4().hex, uuid4().hex

        def response(guid, completed="0"):
            return {"code": 0, "data": {"task": {"guid": guid, "completed_at": completed}}}

        self.send.side_effect = [response(first), response(first, str(int(self.when.timestamp()) * 1000)),
                                 {"code": -1}, response(second), response(second)]
        self.assertEqual(self.remote.sync_pending(), [first])
        with self.assertRaises(RuntimeError):
            self.remote.sync_pending()
        self.assertEqual(self.remote.sync_pending(), [second])
        self.assertEqual(self.send.call_args_list[2], self.send.call_args_list[3])
        self.assertEqual(self.remote.sync_pending(), [])
        successor = self.local.get("todos", key)["successor"]
        self.assertEqual(self.local.get("todos", successor)["due_date"], (self.day + DAY * 3).isoformat())

    def test_invalid_receipt_never_marks_done(self):
        key = self.local.create_todo("demo", self.day)
        self.send.return_value = {"code": 0, "data": {"task": {"guid": uuid4().hex}}}
        self.remote.sync_todo_item(key)
        with self.assertRaises(RuntimeError):
            self.remote.pull_completion(key)
        self.assertIsNone(self.local.get("todos", key)["completed_at"])


if __name__ == "__main__":
    unittest.main()
