package io.chronovault.exec;

import java.util.List;

/** A physical operator in the pull-based, batch-at-a-time pipeline. */
public interface Op extends AutoCloseable {
  List<OutCol> schema();

  /** Next batch, or null at end of stream. */
  Batch next();

  /** One-line description for EXPLAIN. */
  String describe();

  List<Op> children();

  /** True if output is ordered by valid_ts (enables merge ASOF join). */
  default boolean timeOrdered() {
    return false;
  }

  @Override
  default void close() {
    for (Op c : children()) {
      c.close();
    }
  }
}
