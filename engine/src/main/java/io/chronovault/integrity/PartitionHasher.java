package io.chronovault.integrity;

import io.chronovault.core.ColumnType;
import io.chronovault.core.Schema;
import io.chronovault.storage.Partition;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Hashes the knowledge projection of a partition into 16 KiB-chunk Merkle leaves. */
public final class PartitionHasher {
  public static final int CHUNK = 16 * 1024;

  private PartitionHasher() {}

  /** A logical committed stream (VARCHAR has two: offsets then bytes). */
  public record Stream(String name, int column, boolean varBytes) {}

  public static List<Stream> streams(Schema s) {
    List<Stream> out = new ArrayList<>();
    for (int c = 0; c < s.size(); c++) {
      if (s.get(c).type() == ColumnType.VARCHAR) {
        out.add(new Stream(s.get(c).name() + ".o", c, false));
        out.add(new Stream(s.get(c).name() + ".v", c, true));
      } else {
        out.add(new Stream(s.get(c).name(), c, false));
      }
    }
    return out;
  }

  public static final class Projection {
    public final int[] rows; // physical row ids included (null = all rows [0,n))
    public final int count;
    public final List<byte[]> leaves = new ArrayList<>();
    public final List<int[]> leafIds = new ArrayList<>(); // {stream, chunk}
    public byte[] treeRoot;
    public byte[] root;
    public int[] maxSymbol; // per column, max symbol id + 1

    Projection(int[] rows, int count) {
      this.rows = rows;
      this.count = count;
    }
  }

  /** Physical row ids of the projection at K (rows [0,rowLimit) with known_from <= K). */
  public static int[] select(Partition p, int rowLimit, long k, int[] countOut) {
    int[] sel = new int[rowLimit];
    int n = 0;
    boolean all = true;
    for (int r = 0; r < rowLimit; r++) {
      if (p.knownFrom(r) <= k) {
        sel[n++] = r;
      } else {
        all = false;
      }
    }
    countOut[0] = n;
    return all ? null : sel;
  }

  /** Materialises the canonical bytes of one stream of the projection. */
  public static byte[] streamBytes(Partition p, Stream st, int[] sel, int count) {
    Schema s = p.schema;
    ColumnType t = s.get(st.column()).type();
    MemorySegment seg = p.seg(st.column());
    if (t != ColumnType.VARCHAR) {
      int w = t.width;
      byte[] out = new byte[count * w];
      if (sel == null) {
        MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0, out, 0, out.length);
      } else {
        for (int i = 0; i < count; i++) {
          MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, (long) sel[i] * w, out, i * w, w);
        }
      }
      return out;
    }
    // VARCHAR: re-encode offsets/bytes for the selected rows (identical to raw when all selected)
    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
    byte[] offs = new byte[count * 8];
    long end = 0;
    for (int i = 0; i < count; i++) {
      int r = sel == null ? i : sel[i];
      String v = p.getString(st.column(), r);
      long e;
      if (v == null) {
        e = end | Partition.VARCHAR_NULL;
      } else {
        byte[] b = v.getBytes(StandardCharsets.UTF_8);
        bytes.write(b, 0, b.length);
        end += b.length;
        e = end;
      }
      for (int k = 0; k < 8; k++) {
        offs[i * 8 + k] = (byte) (e >>> (8 * k));
      }
    }
    return st.varBytes() ? bytes.toByteArray() : offs;
  }

  public static byte[] leaf(int stream, int chunk, byte[] data, int off, int len) {
    return new Blake3.Hasher().update((byte) 0).updateInt(stream).updateInt(chunk).update(data, off, len).digest();
  }

  public static byte[] partitionRoot(String name, long rows, byte[] treeRoot) {
    byte[] nb = name.getBytes(StandardCharsets.UTF_8);
    return new Blake3.Hasher()
        .update((byte) 2)
        .update(new byte[] {(byte) nb.length, (byte) (nb.length >>> 8)})
        .update(nb)
        .updateLong(rows)
        .update(treeRoot)
        .digest();
  }

  public static Projection hash(Partition p, int rowLimit, long k) {
    int[] cnt = new int[1];
    int[] sel = select(p, rowLimit, k, cnt);
    Projection pr = new Projection(sel, cnt[0]);
    Schema s = p.schema;
    pr.maxSymbol = new int[s.size()];
    List<Stream> sts = streams(s);
    for (int si = 0; si < sts.size(); si++) {
      Stream st = sts.get(si);
      byte[] data = streamBytes(p, st, sel, pr.count);
      for (int off = 0, ch = 0; off < data.length; off += CHUNK, ch++) {
        pr.leaves.add(leaf(si, ch, data, off, Math.min(CHUNK, data.length - off)));
        pr.leafIds.add(new int[] {si, ch});
      }
      if (s.get(st.column()).type() == ColumnType.SYMBOL) {
        int mx = 0;
        for (int i = 0; i + 4 <= data.length; i += 4) {
          int id = (data[i] & 0xFF) | (data[i + 1] & 0xFF) << 8 | (data[i + 2] & 0xFF) << 16 | (data[i + 3]) << 24;
          mx = Math.max(mx, id + 1);
        }
        pr.maxSymbol[st.column()] = mx;
      }
    }
    pr.treeRoot = Merkle.root(pr.leaves);
    pr.root = partitionRoot(p.name, pr.count, pr.treeRoot);
    return pr;
  }

  public static byte[] symbolDictHash(int column, String[] values, int n) {
    Blake3.Hasher h = new Blake3.Hasher().update((byte) 6).updateInt(column);
    for (int i = 0; i < n; i++) {
      byte[] b = values[i].getBytes(StandardCharsets.UTF_8);
      h.updateInt(b.length).update(b);
    }
    return h.digest();
  }

  public static byte[] tableRoot(String name, byte[] merkleRoot) {
    byte[] nb = name.getBytes(StandardCharsets.UTF_8);
    return new Blake3.Hasher()
        .update((byte) 3)
        .update(new byte[] {(byte) nb.length, (byte) (nb.length >>> 8)})
        .update(nb)
        .update(merkleRoot)
        .digest();
  }

  public static byte[] dbRoot(byte[] merkleRoot) {
    return new Blake3.Hasher().update((byte) 4).update(merkleRoot).digest();
  }

  public static byte[] snapshotHash(long k, byte[] dbRoot) {
    return new Blake3.Hasher().update((byte) 5).updateLong(k).update(dbRoot).digest();
  }
}
