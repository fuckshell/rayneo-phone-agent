import com.zeyu.phoneai.assistant.RhythmPolicy;
import java.util.Calendar;
import java.util.TimeZone;

public final class RhythmPolicyTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        TimeZone shanghai = TimeZone.getTimeZone("Asia/Shanghai");
        Calendar clock = Calendar.getInstance(shanghai);
        clock.clear(); clock.set(2026, Calendar.OCTOBER, 4, 21, 0);
        long tonight = RhythmPolicy.baselineAt(clock.getTimeInMillis(), shanghai);
        clock.set(2026, Calendar.OCTOBER, 4, 22, 30);
        check(tonight == clock.getTimeInMillis(), "before 22:30 should schedule tonight");
        long tomorrow = RhythmPolicy.baselineAt(clock.getTimeInMillis(), shanghai);
        clock.add(Calendar.DAY_OF_MONTH, 1);
        check(tomorrow == clock.getTimeInMillis(), "at 22:30 should schedule tomorrow");
        TimeZone utc = TimeZone.getTimeZone("UTC");
        check(RhythmPolicy.baselineAt(tonight - 1, utc) != tonight,
              "baseline must use the supplied local timezone");
        long departure = tonight + 10 * 60 * 60 * 1000L;
        check(RhythmPolicy.departureReminderAt(departure) == departure - 20 * 60 * 1000L,
              "departure reminder must arrive 20 minutes before leaving");
        check(RhythmPolicy.backgroundSampleDue(1_000_000L, 0),
              "first background location sample must be due");
        check(!RhythmPolicy.backgroundSampleDue(1_000_000L, 990_000L),
              "a recent sample must not be repeated");
        check(RhythmPolicy.backgroundSampleDue(1_000_000L, 1_000_000L - 30 * 60 * 1000L),
              "sample should be due after 30 minutes");
        check(RhythmPolicy.backgroundSleepDue(100_000_000L, 0),
              "first background sleep read must be due");
        check(!RhythmPolicy.backgroundSleepDue(100_000_000L, 100_000_000L - 5 * 60 * 60 * 1000L),
              "sleep must not be read repeatedly during the day");
        check(RhythmPolicy.backgroundSleepDue(100_000_000L, 100_000_000L - 6 * 60 * 60 * 1000L),
              "sleep must be rechecked after six hours");
        check(RhythmPolicy.backgroundSleepDue(100_000_000L, 100_000_001L),
              "clock changes must not suppress sleep reads");
        check(RhythmPolicy.shouldQueueSleep("night-2", "night-1"),
              "a new sleep summary must be queued");
        check(!RhythmPolicy.shouldQueueSleep("night-2", "night-2"),
              "the same sleep summary must not be queued twice");
        check(!RhythmPolicy.shouldQueueSleep("", "night-1"),
              "an empty summary must not be queued");
        String missingSleep = RhythmPolicy.sleepStatusMessage("no_records");
        check(missingSleep.contains("健康数据共享") && missingSleep.contains("COROS"),
              "empty Health Connect results must name the source and not deny COROS records");
        check(!missingSleep.contains("没有睡眠记录"),
              "empty Health Connect results must not claim the user has no sleep records");
        clock.clear(); clock.set(2026, Calendar.OCTOBER, 5, 6, 30);
        long beforeWeather = clock.getTimeInMillis();
        clock.set(2026, Calendar.OCTOBER, 5, 7, 0);
        long morningWeather = clock.getTimeInMillis();
        check(RhythmPolicy.weatherFallbackAt(beforeWeather, shanghai) == morningWeather,
              "before 07:00 must schedule today's weather");
        clock.set(2026, Calendar.OCTOBER, 5, 7, 10);
        long lateWeather = clock.getTimeInMillis();
        check(RhythmPolicy.weatherFallbackAt(lateWeather, shanghai) == lateWeather + 1000,
              "late morning must catch up immediately");
        check(RhythmPolicy.weatherDeliveryAllowed(lateWeather, morningWeather, shanghai),
              "same-day morning catch-up is allowed");
        clock.set(2026, Calendar.OCTOBER, 5, 12, 0);
        long noon = clock.getTimeInMillis();
        check(!RhythmPolicy.weatherDeliveryAllowed(noon, morningWeather, shanghai),
              "weather must not catch up after noon");
        clock.set(2026, Calendar.OCTOBER, 5, 14, 0);
        long afternoonWeather = clock.getTimeInMillis();
        check(RhythmPolicy.weatherDeliveryAllowed(afternoonWeather, afternoonWeather, shanghai),
              "an afternoon departure forecast must be delivered on time");
        check(!RhythmPolicy.weatherDeliveryAllowed(afternoonWeather + 30 * 60000L,
              afternoonWeather, shanghai), "a missed afternoon forecast must not catch up");
        check(RhythmPolicy.weatherScheduleAt(noon, afternoonWeather, false, shanghai)
              == afternoonWeather, "an afternoon departure forecast must remain scheduled");
        clock.add(Calendar.DAY_OF_MONTH, 1); clock.set(Calendar.HOUR_OF_DAY, 7);
        check(RhythmPolicy.weatherFallbackAt(noon, shanghai) == clock.getTimeInMillis(),
              "noon must schedule tomorrow's weather");
        check(!RhythmPolicy.weatherDeliveryAllowed(clock.getTimeInMillis(), morningWeather, shanghai),
              "yesterday's weather must not be delivered today");
        check(RhythmPolicy.weatherScheduleAt(beforeWeather, morningWeather - 45 * 60000L,
              false, shanghai) == beforeWeather + 1000L,
              "missed planned weather must catch up in the morning");
        check(RhythmPolicy.weatherScheduleAt(beforeWeather, morningWeather - 45 * 60000L,
              true, shanghai) == morningWeather + 86400000L,
              "already delivered weather must not repeat today");
        check(RhythmPolicy.weatherFresh(beforeWeather, beforeWeather - 3600000L,
              beforeWeather + 3600000L), "recent forecast may be shown");
        check(!RhythmPolicy.weatherFresh(beforeWeather, beforeWeather - 25 * 3600000L,
              beforeWeather + 3600000L), "old forecast must not be shown");
        check(RhythmPolicy.weatherFresh(beforeWeather, beforeWeather - 3600000L,
              beforeWeather + 3600000L, morningWeather),
              "forecast refreshed shortly before morning target may be shown");
        check(RhythmPolicy.weatherFresh(beforeWeather, beforeWeather - 6 * 3600000L,
              beforeWeather + 3600000L, morningWeather),
              "overnight forecast remains valid through its target window");
        check(!RhythmPolicy.weatherFresh(beforeWeather, beforeWeather - 25 * 3600000L,
              beforeWeather + 3600000L, morningWeather),
              "forecast older than one day must not be shown");
        clock.clear(); clock.set(2026, Calendar.NOVEMBER, 8, 12, 20);
        long weatherNow = clock.getTimeInMillis();
        clock.set(2026, Calendar.NOVEMBER, 9, 7, 0);
        long nextMorning = clock.getTimeInMillis();
        long nextExpiry = nextMorning + 3600000L;
        long todayMorning = nextMorning - 86400000L;
        check(!RhythmPolicy.weatherVisibleRefreshAllowed(weatherNow, todayMorning,
              nextMorning, false, shanghai), "background sync must not replace today's alert with tomorrow's forecast");
        check(!RhythmPolicy.weatherVisibleRefreshAllowed(weatherNow, -1,
              nextMorning, true, shanghai), "legacy notification without a target must not become a tomorrow preview");
        check(!RhythmPolicy.weatherVisibleRefreshAllowed(weatherNow, todayMorning,
              nextMorning, true, shanghai), "even a manual preview must keep its original target on periodic sync");
        check(RhythmPolicy.weatherVisibleRefreshAllowed(weatherNow, nextMorning,
              nextMorning, true, shanghai), "an explicit manual preview may refresh the same target silently");
        check(!RhythmPolicy.weatherVisibleRefreshAllowed(weatherNow, nextMorning,
              nextMorning, false, shanghai), "scheduled alert may not refresh as an unsolicited tomorrow preview");
        check(RhythmPolicy.weatherVisibleRefreshAllowed(nextMorning, nextMorning,
              nextMorning, false, shanghai), "today's same-target alert may refresh silently");
        check(!RhythmPolicy.weatherDeliveryAllowed(weatherNow, nextMorning, shanghai),
              "an old alarm must not send a refreshed plan for tomorrow");
        check(RhythmPolicy.weatherDisplayFresh(weatherNow, weatherNow - 60000L,
              nextExpiry, nextMorning, true, shanghai),
              "manual preview after noon must accept a freshly fetched tomorrow forecast");
        check(!RhythmPolicy.weatherDisplayFresh(weatherNow, weatherNow - 60000L,
              nextExpiry, nextMorning, false, shanghai),
              "tomorrow preview must not become today's scheduled weather alert");
        check("明日 07:00".equals(RhythmPolicy.weatherTargetLabel(weatherNow, nextMorning, shanghai)),
              "tomorrow forecast must show the target day and hour");
        check("今日 07:00".equals(RhythmPolicy.weatherTargetLabel(nextMorning, nextMorning, shanghai)),
              "forecast title must change to today on the target date");
        check(!RhythmPolicy.weatherDisplayFresh(weatherNow, weatherNow - 25 * 3600000L,
              nextExpiry, nextMorning, true, shanghai),
              "manual preview must still reject an abandoned cache");
        check(!RhythmPolicy.weatherDisplayFresh(nextExpiry + 1, weatherNow,
              nextExpiry, nextMorning, true, shanghai),
              "manual preview must still reject an expired target window");
        check(!RhythmPolicy.weatherDisplayFresh(weatherNow, weatherNow,
              nextExpiry, nextMorning + 86400000L, true, shanghai),
              "manual preview must reject a target outside the forecast validity");
        check(!RhythmPolicy.weatherDisplayFresh(weatherNow, weatherNow,
              nextExpiry, -1, true, shanghai), "missing target must not be labelled fresh");
        clock.clear(); clock.set(2026, Calendar.DECEMBER, 31, 23, 50);
        long yearEnd = clock.getTimeInMillis();
        clock.set(2027, Calendar.JANUARY, 1, 7, 0);
        check("明日 07:00".equals(RhythmPolicy.weatherTargetLabel(yearEnd,
              clock.getTimeInMillis(), shanghai)), "tomorrow label must work across year boundaries");
        check("今日 23:00".equals(RhythmPolicy.weatherTargetLabel(weatherNow, nextMorning, utc)),
              "forecast display must use the supplied local timezone");
    }
}
