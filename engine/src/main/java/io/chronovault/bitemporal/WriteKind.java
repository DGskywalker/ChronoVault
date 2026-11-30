package io.chronovault.bitemporal;

/** Kind of a committed batch. */
public enum WriteKind {
  INSERT,
  CORRECTION,
  RETRACTION,
  REPAIR
}
