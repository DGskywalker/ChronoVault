package io.chronovault.exec;

import io.chronovault.core.ColumnType;
import io.chronovault.core.Nulls;
import io.chronovault.core.Schema;
import io.chronovault.core.Ts;
import io.chronovault.storage.MappedColumn;
import io.chronovault.storage.Partition;
import io.chronovault.storage.TableReader;
import io.chronovault.storage.TableSnapshot;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * Columnar table scan over memory-mapped partitions with valid-time and knowledge-time pruning,
 * the bitemporal visibility filter and optional symbol-index row lists.
 */
public final class ScanOp implements Op {
  public static final int KNOWN_TO = -2;

  public enum Mode { LATEST, AS_OF, VERSIONS }

  private final TableReader rd;
  private final String alias;
  private final int[] cols;
  private final List<OutCol> schema = new ArrayList<>();
  private final Mode mode;
  private final long k;
  private final long k2;
  private final long tsLo;
  private final long tsHi;
  private final int symCol;
  private final int[] symCodes;
  private final QueryContext ctx;
  private final List<TableSnapshot.PartRef> parts = new ArrayList<>();
  private final List<String> pruneNotes = new ArrayList<>();
  private int pi = -1;
  private int rowHi;
  private int cursor;
  private int[] rowList;
  private int rowListN;
  private int rowListPos;
  private final Batch out;
  private final long[] kfBuf = new long[Batch.SIZE];
  private final long[] ktBuf = new long[Batch.SIZE];
  private final byte[] opBuf = new byte[Batch.SIZE];
  private final int[] sel = new int[Batch.SIZE];
  private final int[] cand = new int[Batch.SIZE];
  private final int[] intBuf = new int[Batch.SIZE];
  private final byte[] byteBuf = new byte[Batch.SIZE];
  private final Schema ts;
  public int pruned;

  public ScanOp(TableReader rd, String alias, int[] cols, Mode mode, long k, long k2, long tsLo,
      long tsHi, int symCol, int[] symCodes, QueryContext ctx) {
    this.rd = rd;
    this.alias = alias;
    this.cols = cols;
    this.mode = mode;
    this.k = mode == Mode.LATEST ? rd.snap.lastKf() : k;
    this.k2 = k2;
    this.tsLo = tsLo;
    this.tsHi = tsHi;
    this.symCol = symCol;
    this.symCodes = symCodes;
    this.ctx = ctx;
    this.ts = rd.table.schema;
    Vec[] v = new Vec[cols.length];
    for (int i = 0; i < cols.length; i++) {
      int c = cols[i];
      if (c == KNOWN_TO) {
        schema.add(new OutCol("known_to", alias, DType.TIMESTAMP, null));
      } else {
        String[] dict = ts.get(c).type() == ColumnType.SYMBOL ? rd.symbols(c) : null;
        schema.add(new OutCol(ts.get(c).name(), alias, DType.of(ts.get(c).type()), dict));
      }
      v[i] = new Vec(schema.get(i).type(), Batch.SIZE);
      v[i].dict = schema.get(i).dict();
    }
    out = new Batch(v, 0);
    for (TableSnapshot.PartRef pr : rd.parts()) {
      Partition p = pr.p();
      if (pr.rows() == 0 || p.meta.maxTs < tsLo || p.meta.minTs >= tsHi) {
        pruneNotes.add(p.name + ":valid_ts");
        pruned++;
        continue;
      }
      if ((mode == Mode.AS_OF || mode == Mode.VERSIONS) && p.meta.minKf > (mode == Mode.VERSIONS ? k2 : this.k)) {
        pruneNotes.add(p.name + ":knowledge");
        pruned++;
        continue;
      }
      if (mode == Mode.VERSIONS && p.meta.maxKf < k) {
        pruneNotes.add(p.name + ":knowledge");
        pruned++;
        continue;
      }
      if (symCodes != null && symCodes.length > 0) {
        boolean any = false;
        for (int sc : symCodes) {
          any |= p.index(symCol).count(sc) > 0;
        }
        if (!any) {
          pruneNotes.add(p.name + ":symbol");
          pruned++;
          continue;
        }
      }
      parts.add(pr);
    }
    if (ctx != null) {
      ctx.partitionsPruned += pruned;
      ctx.partitionsScanned += parts.size();
    }
  }

  @Override
  public List<OutCol> schema() {
    return schema;
  }

  @Override
  public boolean timeOrdered() {
    return true;
  }

  private boolean nextPartition() {
    pi++;
    if (pi >= parts.size()) {
      return false;
    }
    TableSnapshot.PartRef pr = parts.get(pi);
    Partition p = pr.p();
    int lo = tsLo == Long.MIN_VALUE ? 0 : p.lowerBound(tsLo, pr.rows());
    int hi = tsHi == Long.MAX_VALUE ? pr.rows() : p.lowerBound(tsHi, pr.rows());
    cursor = lo;
    rowHi = hi;
    rowList = null;
    if (symCodes != null) {
      // merge sorted row lists of the requested symbols within [lo,hi)
      List<int[]> lists = new ArrayList<>();
      int total = 0;
      int[] cnt = new int[1];
      List<Integer> counts = new ArrayList<>();
      for (int sc : symCodes) {
        int[] r = p.index(symCol).rows(sc, pr.rows(), cnt);
        lists.add(r);
        counts.add(cnt[0]);
        total += cnt[0];
      }
      int[] all = new int[total];
      int n = 0;
      for (int li = 0; li < lists.size(); li++) {
        int[] r = lists.get(li);
        for (int j = 0; j < counts.get(li); j++) {
          if (r[j] >= lo && r[j] < hi) {
            all[n++] = r[j];
          }
        }
      }
      if (lists.size() > 1) {
        java.util.Arrays.sort(all, 0, n);
      }
      rowList = all;
      rowListN = n;
      rowListPos = 0;
    }
    return true;
  }

  @Override
  public Batch next() {
    while (true) {
      if (ctx != null) {
        ctx.check();
      }
      if (pi < 0 || pi >= parts.size() || exhausted()) {
        if (!nextPartition()) {
          return null;
        }
        continue;
      }
      Partition p = parts.get(pi).p();
      // candidate rows
      int nc;
      boolean contiguous = rowList == null;
      int base = 0;
      if (contiguous) {
        nc = Math.min(Batch.SIZE, rowHi - cursor);
        base = cursor;
        for (int i = 0; i < nc; i++) {
          cand[i] = base + i;
        }
        cursor += nc;
      } else {
        nc = Math.min(Batch.SIZE, rowListN - rowListPos);
        System.arraycopy(rowList, rowListPos, cand, 0, nc);
        rowListPos += nc;
      }
      if (ctx != null) {
        ctx.rowsScanned += nc;
      }
      // knowledge filter
      int ns = filterKnowledge(p, cand, nc, contiguous, base);
      if (ns == 0) {
        continue;
      }
      boolean all = ns == nc;
      for (int ci = 0; ci < cols.length; ci++) {
        read(p, cols[ci], out.cols[ci], cand, nc, contiguous && all, base, ns);
      }
      out.size = ns;
      return out;
    }
  }

  private boolean exhausted() {
    return rowList == null ? cursor >= rowHi : rowListPos >= rowListN;
  }

  /** Rewrites cand[] to hold the selected physical rows; returns count. */
  private int filterKnowledge(Partition p, int[] cand, int nc, boolean contiguous, int base) {
    MemorySegment kfs = p.seg(ts.knownFrom());
    MemorySegment kts = p.knownToSeg();
    MemorySegment ops = p.seg(ts.op());
    if (contiguous) {
      MemorySegment.copy(kfs, ValueLayout.JAVA_LONG_UNALIGNED, (long) base * 8, kfBuf, 0, nc);
      MemorySegment.copy(kts, ValueLayout.JAVA_LONG_UNALIGNED, (long) base * 8, ktBuf, 0, nc);
      MemorySegment.copy(ops, ValueLayout.JAVA_BYTE, base, opBuf, 0, nc);
    } else {
      for (int i = 0; i < nc; i++) {
        int r = cand[i];
        kfBuf[i] = kfs.get(MappedColumn.LONG, (long) r * 8);
        ktBuf[i] = kts.get(MappedColumn.LONG, (long) r * 8);
        opBuf[i] = ops.get(MappedColumn.BYTE, r);
      }
    }
    int m;
    if (mode == Mode.VERSIONS) {
      m = 0;
      for (int i = 0; i < nc; i++) {
        if (kfBuf[i] >= k && kfBuf[i] <= k2) {
          sel[m++] = i;
        }
      }
    } else {
      m = SimdKernels.visible(kfBuf, ktBuf, opBuf, nc, k, sel);
    }
    for (int i = 0; i < m; i++) {
      cand[i] = cand[sel[i]];
    }
    return m;
  }

  private void read(Partition p, int c, Vec v, int[] rows, int nc, boolean bulk, int base, int n) {
    if (c == KNOWN_TO) {
      MemorySegment s = p.knownToSeg();
      if (bulk) {
        MemorySegment.copy(s, ValueLayout.JAVA_LONG_UNALIGNED, (long) base * 8, v.l, 0, n);
      } else {
        for (int i = 0; i < n; i++) {
          v.l[i] = s.get(MappedColumn.LONG, (long) rows[i] * 8);
        }
      }
      for (int i = 0; i < n; i++) {
        if (v.l[i] == Long.MAX_VALUE) {
          v.l[i] = Nulls.LONG;
        }
      }
      return;
    }
    ColumnType t = ts.get(c).type();
    MemorySegment s = p.seg(c);
    switch (t) {
      case TIMESTAMP_NS, LONG -> {
        if (bulk) {
          MemorySegment.copy(s, ValueLayout.JAVA_LONG_UNALIGNED, (long) base * 8, v.l, 0, n);
        } else {
          for (int i = 0; i < n; i++) {
            v.l[i] = s.get(MappedColumn.LONG, (long) rows[i] * 8);
          }
        }
      }
      case DOUBLE -> {
        if (bulk) {
          MemorySegment.copy(s, ValueLayout.JAVA_DOUBLE_UNALIGNED, (long) base * 8, v.d, 0, n);
        } else {
          for (int i = 0; i < n; i++) {
            v.d[i] = s.get(MappedColumn.DOUBLE, (long) rows[i] * 8);
          }
        }
      }
      case INT, SYMBOL -> {
        if (bulk) {
          MemorySegment.copy(s, ValueLayout.JAVA_INT_UNALIGNED, (long) base * 4, intBuf, 0, n);
        } else {
          for (int i = 0; i < n; i++) {
            intBuf[i] = s.get(MappedColumn.INT, (long) rows[i] * 4);
          }
        }
        if (t == ColumnType.SYMBOL) {
          for (int i = 0; i < n; i++) {
            v.l[i] = intBuf[i];
          }
        } else {
          for (int i = 0; i < n; i++) {
            v.l[i] = intBuf[i] == Nulls.INT ? Nulls.LONG : intBuf[i];
          }
        }
      }
      case BOOLEAN, BYTE -> {
        if (bulk) {
          MemorySegment.copy(s, ValueLayout.JAVA_BYTE, base, byteBuf, 0, n);
        } else {
          for (int i = 0; i < n; i++) {
            byteBuf[i] = s.get(MappedColumn.BYTE, rows[i]);
          }
        }
        for (int i = 0; i < n; i++) {
          v.l[i] = t == ColumnType.BOOLEAN && byteBuf[i] == Nulls.BOOL ? Nulls.LONG : byteBuf[i];
        }
      }
      case VARCHAR -> {
        for (int i = 0; i < n; i++) {
          v.o[i] = p.getString(c, bulk ? base + i : rows[i]);
        }
      }
    }
  }

  @Override
  public String describe() {
    StringBuilder sb = new StringBuilder("Scan ").append(rd.table.name);
    if (alias != null && !alias.equals(rd.table.name)) {
      sb.append(" ").append(alias);
    }
    sb.append(" cols=").append(schema.stream().map(OutCol::name).toList());
    sb.append(" knowledge=").append(switch (mode) {
      case LATEST -> "latest(K=" + Ts.format(k) + ")";
      case AS_OF -> "AS OF " + Ts.format(k);
      case VERSIONS -> "VERSIONS " + Ts.format(k) + ".." + Ts.format(k2);
    });
    if (tsLo != Long.MIN_VALUE || tsHi != Long.MAX_VALUE) {
      sb.append(" valid_ts=[").append(tsLo == Long.MIN_VALUE ? "-inf" : Ts.format(tsLo)).append(", ")
          .append(tsHi == Long.MAX_VALUE ? "+inf" : Ts.format(tsHi)).append(")");
    }
    if (symCodes != null) {
      sb.append(" symbol_index=").append(ts.get(symCol).name()).append(" ids=").append(java.util.Arrays.toString(symCodes));
    }
    sb.append(" partitions=").append(parts.size()).append(" scanned/").append(pruned).append(" pruned");
    if (!pruneNotes.isEmpty() && pruneNotes.size() <= 8) {
      sb.append(" pruned_by=").append(pruneNotes);
    }
    return sb.toString();
  }

  @Override
  public List<Op> children() {
    return List.of();
  }
}
