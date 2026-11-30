package io.chronovault.storage;

/** Database-wide, strictly monotonic knowledge clock (ns). */
public interface KnowledgeClock {
  long next();

  void observe(long kf);
}
