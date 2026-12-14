"""Standalone calendar and completion-based reminders. No network or default paths."""

from datetime import date, datetime, time, timedelta, timezone
from hashlib import sha256
import sqlite3
from uuid import uuid4


def _key(*parts):
    return sha256("\0".join(parts).encode()).hexdigest()[:32]


def _day(value):
    if type(value) is not date:
        raise ValueError("Expected a calendar date")
    return value.isoformat()


def _instant(value):
    if not isinstance(value, datetime) or value.utcoffset() is None:
        raise ValueError("Expected a timezone-aware timestamp")
    return value.astimezone(timezone.utc).replace(microsecond=0).isoformat()


def _title(text):
    if not isinstance(text, str) or not text.strip():
        raise ValueError("A title is required")
    return text.strip()


class Calendar:
    def __init__(self, path=":memory:", *, zone=timezone.utc):
        self.zone = zone
        self.db = sqlite3.connect(path)
        self.db.row_factory = sqlite3.Row
        self.db.executescript("""
            CREATE TABLE IF NOT EXISTS events (
                id TEXT PRIMARY KEY, title TEXT NOT NULL, description TEXT NOT NULL,
                start_time TEXT NOT NULL, end_time TEXT NOT NULL, all_day INTEGER NOT NULL,
                remote_id TEXT UNIQUE);
            CREATE TABLE IF NOT EXISTS todos (
                id TEXT PRIMARY KEY, title TEXT NOT NULL, description TEXT NOT NULL,
                due_date TEXT NOT NULL, interval_days INTEGER NOT NULL, completed_at TEXT,
                successor TEXT UNIQUE, remote_id TEXT UNIQUE);
            CREATE INDEX IF NOT EXISTS pending ON todos(completed_at, due_date);
        """)

    def close(self):
        self.db.close()

    def get(self, kind, key):
        if kind not in ("events", "todos"):
            raise ValueError("Invalid record type")
        row = self.db.execute(f"SELECT * FROM {kind} WHERE id=?", (key,)).fetchone()
        if row is None:
            raise KeyError(key)
        return dict(row)

    def upsert_event(self, title, start, end, *, description="", key=None):
        """Use an exclusive end for both all-day and timed events."""
        all_day = type(start) is date
        encode = _day if all_day else _instant
        left, right = encode(start), encode(end)
        if right <= left:
            raise ValueError("Event must have a positive duration")
        key = key or _key(_title(title), left)
        with self.db:
            self.db.execute("""
                INSERT INTO events(id,title,description,start_time,end_time,all_day)
                VALUES (?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET
                    title=excluded.title, description=excluded.description,
                    start_time=excluded.start_time, end_time=excluded.end_time, all_day=excluded.all_day
            """, (key, _title(title), description, left, right, all_day))
        return key

    def query_events(self, start, end):
        """Find events intersecting [start, end) in the configured time zone."""
        if _day(start) >= _day(end):
            raise ValueError("Invalid date range")
        left, right = (_instant(datetime.combine(d, time.min, self.zone)) for d in (start, end))
        rows = self.db.execute("""
            SELECT * FROM events WHERE
                (all_day AND start_time < ? AND end_time > ?) OR
                (NOT all_day AND start_time < ? AND end_time > ?)
            ORDER BY start_time, id
        """, (end.isoformat(), start.isoformat(), right, left))
        return [dict(row) for row in rows]

    def create_todo(self, title, due, *, interval_days=0, description="", key=None):
        """Pass a stable key when replaying a source request; zero means one-off."""
        if type(interval_days) is not int or interval_days < 0:
            raise ValueError("Expected a nonnegative interval")
        key = key or uuid4().hex
        fields = (_title(title), description, _day(due), interval_days)
        with self.db:
            self.db.execute("""
                INSERT INTO todos(id,title,description,due_date,interval_days)
                VALUES (?,?,?,?,?) ON CONFLICT(id) DO NOTHING
            """, (key, *fields))
            saved = self.get("todos", key)
            if fields != tuple(saved[k] for k in ("title", "description", "due_date", "interval_days")):
                raise ValueError("Request key already used for another task")
        return key

    def complete(self, key, when):
        """Mark complete and enqueue exactly one successor in a single transaction."""
        instant = _instant(when)
        with self.db:
            changed = self.db.execute(
                "UPDATE todos SET completed_at=? WHERE id=? AND completed_at IS NULL",
                (instant, key),
            ).rowcount
            row = self.get("todos", key)
            if not changed or not row["interval_days"]:
                return row["successor"]
            due = when.astimezone(self.zone).date() + timedelta(days=row["interval_days"])
            successor = _key("next", key)
            self.db.execute("""
                INSERT INTO todos(id,title,description,due_date,interval_days) VALUES (?,?,?,?,?)
            """, (successor, row["title"], row["description"], due.isoformat(), row["interval_days"]))
            self.db.execute("UPDATE todos SET successor=? WHERE id=?", (successor, key))
            return successor

    def due(self, day):
        rows = self.db.execute("""
            SELECT * FROM todos WHERE completed_at IS NULL AND due_date<=? ORDER BY due_date,id
        """, (_day(day),))
        return [dict(row, overdue_days=(day - date.fromisoformat(row["due_date"])).days)
                for row in rows]

    def export_ics(self):
        now = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        lines = ["BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Agent//Calendar//EN"]
        for row in self.db.execute("SELECT * FROM events ORDER BY start_time,id"):
            lines.extend(["BEGIN:VEVENT", "UID:" + _escape(row["id"]), "DTSTAMP:" + now,
                          "SUMMARY:" + _escape(row["title"]), "DESCRIPTION:" + _escape(row["description"])])
            for field, attr in (("DTSTART", "start_time"), ("DTEND", "end_time")):
                if row["all_day"]:
                    lines.append(field + ";VALUE=DATE:" + row[attr].replace("-", ""))
                else:
                    lines.append(field + ":" + datetime.fromisoformat(row[attr]).strftime("%Y%m%dT%H%M%SZ"))
            lines.append("END:VEVENT")
        lines.append("END:VCALENDAR")
        return "".join(_fold(line) + "\r\n" for line in lines)


def _escape(s):
    return (s.replace("\\", "\\\\").replace("\r\n", "\n").replace("\r", "\n")
            .replace("\n", "\\n").replace(";", "\\;").replace(",", "\\,"))


def _fold(line):
    """RFC 5545 counts octets, including the continuation space."""
    result, used = [], 0
    for char in line:
        width = len(char.encode())
        if used + width > 75:
            result.append("\r\n ")
            used = 1
        result.append(char)
        used += width
    return "".join(result)
