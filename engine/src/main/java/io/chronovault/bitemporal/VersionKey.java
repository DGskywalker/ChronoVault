package io.chronovault.bitemporal;

import java.util.Arrays;
import java.util.Objects;

/** Encoded logical-row key (symbol ids / longs / double bits, plus varchar text). */
public final class VersionKey {
  private final long[] nums;
  private final String text;
  private final int hash;

  public VersionKey(long[] nums, String text) {
    this.nums = nums;
    this.text = text;
    this.hash = 31 * Arrays.hashCode(nums) + Objects.hashCode(text);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof VersionKey k
        && hash == k.hash
        && Arrays.equals(nums, k.nums)
        && Objects.equals(text, k.text);
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public String toString() {
    return Arrays.toString(nums) + (text == null ? "" : "|" + text);
  }
}
