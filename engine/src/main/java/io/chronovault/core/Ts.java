package io.chronovault.core;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** Nanosecond timestamp helpers (UTC). */
public final class Ts {
  public static final long NS_PER_US = 1_000L;
  public static final long NS_PER_MS = 1_000_000L;
  public static final long NS_PER_S = 1_000_000_000L;
  public static final long NS_PER_DAY = 86_400L * NS_PER_S;
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

  private Ts() {}

  public static long parse(String s) {
    String t = s.trim();
    if (t.matches("-?\\d+")) {
      return Long.parseLong(t);
    }
    if (t.length() == 10) {
      return LocalDate.parse(t).atStartOfDay().toEpochSecond(ZoneOffset.UTC) * NS_PER_S;
    }
    t = t.replace(' ', 'T');
    Instant inst;
    if (t.endsWith("Z") || t.matches(".*[+-]\\d\\d:\\d\\d$")) {
      inst = java.time.OffsetDateTime.parse(t).toInstant();
    } else {
      inst = LocalDateTime.parse(t).toInstant(ZoneOffset.UTC);
    }
    return inst.getEpochSecond() * NS_PER_S + inst.getNano();
  }

  public static String format(long ns) {
    if (ns == Nulls.LONG) {
      return null;
    }
    long sec = Math.floorDiv(ns, NS_PER_S);
    long nano = Math.floorMod(ns, NS_PER_S);
    LocalDateTime dt = LocalDateTime.ofEpochSecond(sec, 0, ZoneOffset.UTC);
    return String.format(
        "%04d-%02d-%02dT%02d:%02d:%02d.%09dZ",
        dt.getYear(),
        dt.getMonthValue(),
        dt.getDayOfMonth(),
        dt.getHour(),
        dt.getMinute(),
        dt.getSecond(),
        nano);
  }

  public static long dayStart(long ns) {
    return Math.floorDiv(ns, NS_PER_DAY) * NS_PER_DAY;
  }

  public static String dayName(long ns) {
    return LocalDate.ofEpochDay(Math.floorDiv(ns, NS_PER_DAY)).format(DAY);
  }

  public static long dayFromName(String name) {
    return LocalDate.parse(name).toEpochDay() * NS_PER_DAY;
  }

  /** Parses intervals such as 500ms, 1s, 1m, 15m, 1h, 1d, 100us, 10ns. */
  public static long parseInterval(String s) {
    String t = s.trim().toLowerCase();
    int i = 0;
    while (i < t.length() && (Character.isDigit(t.charAt(i)) || t.charAt(i) == '.')) {
      i++;
    }
    double n = Double.parseDouble(t.substring(0, i));
    String u = t.substring(i).trim();
    long mult =
        switch (u) {
          case "ns" -> 1L;
          case "us", "u" -> NS_PER_US;
          case "ms", "t" -> NS_PER_MS;
          case "s", "sec", "second", "seconds" -> NS_PER_S;
          case "m", "min", "minute", "minutes" -> 60 * NS_PER_S;
          case "h", "hour", "hours" -> 3600 * NS_PER_S;
          case "d", "day", "days" -> NS_PER_DAY;
          default -> throw new IllegalArgumentException("bad interval " + s);
        };
    return Math.round(n * mult);
  }

  public static long nowNs() {
    Instant i = Instant.now();
    return i.getEpochSecond() * NS_PER_S + i.getNano();
  }
}
