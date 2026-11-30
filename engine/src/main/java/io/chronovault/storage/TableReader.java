package io.chronovault.storage;

import java.util.List;

/** A reference-counted read view; close() releases the partition versions. */
public final class TableReader implements AutoCloseable {
  public final Table table;
  public final TableSnapshot snap;
  private boolean closed;

  TableReader(Table table, TableSnapshot snap) {
    this.table = table;
    this.snap = snap;
  }

  public List<TableSnapshot.PartRef> parts() {
    return snap.parts();
  }

  public String[] symbols(int col) {
    return snap.symbols()[col];
  }

  @Override
  public void close() {
    if (!closed) {
      closed = true;
      for (TableSnapshot.PartRef r : snap.parts()) {
        r.p().release();
      }
    }
  }
}
