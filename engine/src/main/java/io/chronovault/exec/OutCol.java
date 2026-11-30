package io.chronovault.exec;

/** Output column description: name, optional table qualifier, type and symbol dictionary. */
public record OutCol(String name, String qualifier, DType type, String[] dict) {
  public OutCol(String name, DType type) {
    this(name, null, type, null);
  }

  public OutCol withQualifier(String q) {
    return new OutCol(name, q, type, dict);
  }

  public OutCol withName(String n) {
    return new OutCol(n, qualifier, type, dict);
  }
}
