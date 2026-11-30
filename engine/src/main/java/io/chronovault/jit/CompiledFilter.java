package io.chronovault.jit;

/** A predicate compiled to bytecode: writes the indices of selected rows into sel. */
public interface CompiledFilter {
  int filter(long[][] l, double[][] d, int n, int[] sel);
}
