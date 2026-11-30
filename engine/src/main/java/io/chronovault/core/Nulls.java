package io.chronovault.core;

/** NULL sentinels shared by storage and execution. */
public final class Nulls {
  public static final long LONG = Long.MIN_VALUE;
  public static final int INT = Integer.MIN_VALUE;
  public static final int SYMBOL = -1;
  public static final byte BOOL = 2;

  private Nulls() {}

  public static boolean isNull(double d) {
    return Double.isNaN(d);
  }
}
