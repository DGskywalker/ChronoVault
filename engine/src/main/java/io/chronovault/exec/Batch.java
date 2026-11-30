package io.chronovault.exec;

/** A batch of up to ~4096 rows passed between operators. */
public final class Batch {
  public static final int SIZE = 4096;
  public final Vec[] cols;
  public int size;

  public Batch(Vec[] cols, int size) {
    this.cols = cols;
    this.size = size;
  }
}
