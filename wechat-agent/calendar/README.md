# 日历与循环待办

Python 3.10+，仅依赖标准库。仓库根目录运行 `python -B -m unittest discover -s wechat-agent/calendar -v`。测试使用内存数据库和模拟回执。

在本目录运行以下示例：

```python
from datetime import datetime, timedelta, timezone
from calendar_lib import Calendar

calendar = Calendar(zone=timezone.utc)
now = datetime.now(calendar.zone)
calendar.upsert_event("示例", now, now + timedelta(hours=1))
print(calendar.export_ics())
task = calendar.create_todo("复查", now.date(), interval_days=3)
print(calendar.due(now.date()))
next_task = calendar.complete(task, now)
calendar.close()
```

- 持久化时给 `Calendar(path, zone=...)` 传入独立的 SQLite 文件路径和固定的业务时区。全天日程传入两个日期，定时日程传入带时区的时间，两者都不包含结束边界。`query_events(start, end)` 按日期范围查询。
- 同一上游请求重试时传入相同的 `key`。待办默认单次，正整数 `interval_days` 表示按完成当天顺延的天数。未完成时仍返回原条目和 `overdue_days`，不会逐日新增任务。
- `feishu_sink.Feishu(calendar, request, calendar_id=..., tasklist_id=..., assignee=...)` 通过调用方的 `request(method, path, body)` 访问飞书。路径相对于 Open API 根地址，回调负责授权和超时，返回解析后的响应字典。库不读取账号配置。
- `sync_calendar_item(key)` 发布或更新指定日程。本地完成已同步的待办后，调用 `sync_todo_item(key)` 回传完成时间。定时执行 `sync_pending()` 可拉取已关联待办的完成时间并发布尚未同步的条目，包括未到期的下一期。外部调度器负责定时执行及根据 `due(day)` 发送通知。
