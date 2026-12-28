package com.noesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class CronScheduleTest {
  private static final LocalDateTime MONDAY = LocalDateTime.parse("2026-12-28T10:30:15");

  private static LocalDateTime next(String cron) {
    return ExecutionSupportFeature.nextCronTime(cron.split(" "), MONDAY);
  }

  @Test void findsLaterToday() { assertEquals(LocalDateTime.parse("2026-12-28T18:00"), next("0 18 * * *")); }

  @Test void movesToTomorrowWhenTheTimeHasPassed() { assertEquals(LocalDateTime.parse("2026-12-29T06:00"), next("0 6 * * *")); }

  @Test void neverReturnsTheCurrentMinute() { assertEquals(LocalDateTime.parse("2026-12-29T10:30"), next("30 10 * * *")); }

  @Test void supportsStepsRangesAndLists() {
    assertEquals(LocalDateTime.parse("2026-12-28T10:45"), next("*/15 * * * *"));
    assertEquals(LocalDateTime.parse("2026-12-28T13:05"), next("5 13-15 * * 1-5"));
    assertEquals(LocalDateTime.parse("2026-12-30T09:00"), next("0 9 * * 3,5"));
  }

  @Test void supportsMonthlyAndYearlySchedules() {
    assertEquals(LocalDateTime.parse("2027-01-15T00:00"), next("0 0 15 * *"));
    assertEquals(LocalDateTime.parse("2027-06-01T06:00"), next("0 6 1 6 *"));
    assertEquals(LocalDateTime.parse("2028-02-29T00:00"), next("0 0 29 2 *"));
  }

  @Test void acceptsBothNumbersForSunday() {
    assertEquals(LocalDateTime.parse("2027-01-03T00:00"), next("0 0 * * 0"));
    assertEquals(LocalDateTime.parse("2027-01-03T00:00"), next("0 0 * * 7"));
  }

  @Test void rejectsDatesThatNeverHappen() {
    assertNull(next("0 0 31 2 *"));
    assertNull(next("0 25 * * *"));
  }
}
