"""Feishu Open API mappings. The caller supplies an authenticated request callable."""

from datetime import date, datetime, time, timedelta, timezone
from hashlib import sha256
from urllib.parse import quote, urlencode


def _segment(value):
    if not value or value in (".", ".."):
        raise ValueError("Missing or invalid resource identifier")
    return quote(value, safe="")


class Feishu:
    def __init__(self, calendar, request, *, calendar_id="", tasklist_id="", assignee=""):
        self.calendar = calendar
        self.request = request
        self.calendar_id = calendar_id
        self.tasklist_id = tasklist_id
        self.assignee = assignee

    def _call(self, method, path, body=None):
        reply = self.request(method, path, body)
        if reply.get("code") != 0:
            raise RuntimeError("Feishu request failed, code=" + str(reply.get("code")))
        return reply.get("data") or {}

    def _bind(self, kind, key, remote):
        if not isinstance(remote, str) or not remote.strip():
            raise RuntimeError("Missing remote identifier")
        with self.calendar.db:
            self.calendar.db.execute(
                f"UPDATE {kind} SET remote_id=? WHERE id=? AND remote_id IS NULL", (remote, key))
            if self.calendar.get(kind, key)["remote_id"] != remote:
                raise RuntimeError("Remote mapping conflict")
        return remote

    def sync_calendar_item(self, key):
        row = self.calendar.get("events", key)
        body = {"summary": row["title"], "description": row["description"]}
        if row["all_day"]:
            # Feishu writes the last included day while local storage uses an exclusive end.
            body["start_time"] = {"date": row["start_time"]}
            last = date.fromisoformat(row["end_time"]) - timedelta(days=1)
            body["end_time"] = {"date": last.isoformat()}
        else:
            for name in ("start_time", "end_time"):
                seconds = int(datetime.fromisoformat(row[name]).timestamp())
                body[name] = {"timestamp": str(seconds), "timezone": "UTC"}
        path = "/calendar/v4/calendars/" + _segment(self.calendar_id) + "/events"
        remote = row["remote_id"]
        if remote:
            self._call("PATCH", path + "/" + _segment(remote), body)
            return remote
        query = urlencode({"idempotency_key": sha256(key.encode()).hexdigest()[:32]})
        event = self._call("POST", path + "?" + query, body).get("event") or {}
        return self._bind("events", key, event.get("event_id"))

    def sync_todo_item(self, key):
        row = self.calendar.get("todos", key)
        remote = row["remote_id"]
        path = "/task/v2/tasks"
        if row["completed_at"]:
            if remote:
                millis = int(datetime.fromisoformat(row["completed_at"]).timestamp()) * 1000
                self._call("PATCH", path + "/" + _segment(remote),
                           {"task": {"completed_at": str(millis)}, "update_fields": ["completed_at"]})
            return remote
        day = date.fromisoformat(row["due_date"])
        due = datetime.combine(day, time.min, self.calendar.zone)
        body = {"summary": row["title"], "description": row["description"],
                "due": {"timestamp": str(int(due.timestamp()) * 1000), "is_all_day": True}}
        if remote:
            self._call("PATCH", path + "/" + _segment(remote),
                       {"task": body, "update_fields": list(body)})
            return remote
        body["client_token"] = sha256(key.encode()).hexdigest()
        if self.tasklist_id:
            body["tasklists"] = [{"tasklist_guid": self.tasklist_id}]
        if self.assignee:
            body["members"] = [{"id": self.assignee, "type": "user", "role": "assignee"}]
        task = self._call("POST", path, body).get("task") or {}
        return self._bind("todos", key, task.get("guid"))

    def pull_completion(self, key):
        row = self.calendar.get("todos", key)
        if row["completed_at"]:
            return row["successor"]
        path = "/task/v2/tasks/" + _segment(row["remote_id"])
        task = self._call("GET", path).get("task") or {}
        if task.get("guid") != row["remote_id"] or "completed_at" not in task:
            raise RuntimeError("Inconsistent task response")
        millis = int(task["completed_at"])
        if millis < 0:
            raise ValueError("Invalid completion timestamp")
        if millis:
            return self.calendar.complete(key, datetime.fromtimestamp(millis / 1000, timezone.utc))
        return None

    def sync_pending(self):
        """Pull first. Unpublished successors are retried after failures on the next run."""
        db = self.calendar.db
        active = db.execute("SELECT id FROM todos WHERE completed_at IS NULL AND remote_id IS NOT NULL")
        for row in active.fetchall():
            self.pull_completion(row["id"])
        pending = db.execute("SELECT id FROM todos WHERE completed_at IS NULL AND remote_id IS NULL")
        return [self.sync_todo_item(row["id"]) for row in pending.fetchall()]
