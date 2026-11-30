package io.chronovault.wal;

/**
 * Crash points for fault-injection tests. When the system property or env var CV_FAULT equals the
 * point name, the JVM halts immediately (no shutdown hooks, no flushes) — like a kill -9.
 */
public final class FaultInjector {
  private static final String FAULT =
      System.getProperty("cv.fault", System.getenv().getOrDefault("CV_FAULT", ""));
  private static int countdown =
      Integer.parseInt(
          System.getProperty("cv.fault.after", System.getenv().getOrDefault("CV_FAULT_AFTER", "0")));

  private FaultInjector() {}

  public static void point(String name) {
    if (!FAULT.isEmpty() && FAULT.equals(name)) {
      if (countdown-- <= 0) {
        Runtime.getRuntime().halt(137);
      }
    }
  }
}
