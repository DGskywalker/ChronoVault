package io.chronovault.bitemporal;

/** Why data changed. */
public enum ReasonCode {
  NONE,
  BUSTED_TRADE,
  LATE_PRINT,
  VENDOR_RESTATEMENT,
  CORPORATE_ACTION,
  QUALITY_FIX;

  public static ReasonCode parse(String s) {
    return s == null || s.isBlank() ? NONE : valueOf(s.trim().toUpperCase());
  }
}
