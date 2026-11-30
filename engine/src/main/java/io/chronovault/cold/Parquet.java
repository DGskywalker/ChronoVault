package io.chronovault.cold;

import io.chronovault.core.ColumnType;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Hand-written Parquet writer/reader for flat schemas: one row group, OPTIONAL columns, PLAIN
 * encoding, RLE definition levels, uncompressed data pages of at most {@code pageRows} (2^20) values and
 * a Thrift compact footer. Readable by DuckDB, pyarrow and polars.
 */
public final class Parquet {
  static int pageRows = 1 << 20;
  static final byte[] MAGIC = "PAR1".getBytes(StandardCharsets.US_ASCII);

  // parquet physical types
  static final int BOOLEAN = 0;
  static final int INT32 = 1;
  static final int INT64 = 2;
  static final int DOUBLE = 5;
  static final int BYTE_ARRAY = 6;

  private Parquet() {}

  /** Logical column kinds understood by this codec. */
  public enum Kind {
    TIMESTAMP_NS(Parquet.INT64),
    INT64(Parquet.INT64),
    INT32(Parquet.INT32),
    INT8(Parquet.INT32),
    DOUBLE(Parquet.DOUBLE),
    BOOLEAN(Parquet.BOOLEAN),
    STRING(Parquet.BYTE_ARRAY);

    final int physical;

    Kind(int physical) {
      this.physical = physical;
    }

    public static Kind of(ColumnType t) {
      return switch (t) {
        case TIMESTAMP_NS -> TIMESTAMP_NS;
        case LONG -> INT64;
        case INT -> INT32;
        case BYTE -> INT8;
        case DOUBLE -> DOUBLE;
        case BOOLEAN -> BOOLEAN;
        case VARCHAR, SYMBOL -> STRING;
      };
    }
  }

  /**
   * A column to write: values are {@code long[]} (TIMESTAMP_NS/INT64/INT32/INT8, booleans as 0/1),
   * {@code double[]} or {@code String[]}; {@code nulls[i]} marks NULL.
   */
  public record Column(String name, Kind kind, Object values, boolean[] nulls) {}

  public static byte[] write(List<Column> cols, int rows, String createdBy) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(MAGIC);
    long[] chunkOffset = new long[cols.size()];
    long[] chunkSize = new long[cols.size()];
    for (int c = 0; c < cols.size(); c++) {
      Column col = cols.get(c);
      chunkOffset[c] = out.size();
      int pages = Math.max(1, (rows + pageRows - 1) / pageRows);
      for (int pg = 0; pg < pages; pg++) {
        int from = pg * pageRows;
        int to = Math.min(rows, from + pageRows);
        byte[] page = pageData(col, from, to);
        Thrift.Writer h = new Thrift.Writer();
        h.i32(1, 0).i32(2, page.length).i32(3, page.length);
        h.beginStruct(5).i32(1, to - from).i32(2, 0).i32(3, 3).i32(4, 3).endStruct();
        h.stop();
        out.writeBytes(h.bytes());
        out.writeBytes(page);
      }
      chunkSize[c] = out.size() - chunkOffset[c];
    }
    Thrift.Writer f = new Thrift.Writer();
    f.i32(1, 1);
    f.beginList(2, Thrift.STRUCT, cols.size() + 1);
    f.listStruct().string(4, "schema").i32(5, cols.size()).endStruct();
    for (Column col : cols) {
      f.listStruct().i32(1, col.kind().physical).i32(3, 1).string(4, col.name());
      switch (col.kind()) {
        case STRING -> f.i32(6, 0).beginStruct(10).beginStruct(1).endStruct().endStruct();
        case TIMESTAMP_NS -> f.beginStruct(10).beginStruct(8).bool(1, true)
            .beginStruct(2).beginStruct(3).endStruct().endStruct().endStruct().endStruct();
        case INT8 -> f.i32(6, 15).beginStruct(10).beginStruct(10).i8(1, 8).bool(2, true).endStruct().endStruct();
        default -> {}
      }
      f.endStruct();
    }
    f.i64(3, rows);
    long total = 0;
    for (long s : chunkSize) {
      total += s;
    }
    f.beginList(4, Thrift.STRUCT, 1);
    f.listStruct();
    f.beginList(1, Thrift.STRUCT, cols.size());
    for (int c = 0; c < cols.size(); c++) {
      Column col = cols.get(c);
      f.listStruct().i64(2, chunkOffset[c]);
      f.beginStruct(3);
      f.i32(1, col.kind().physical);
      f.beginList(2, Thrift.I32, 2).listI32(0).listI32(3);
      f.beginList(3, Thrift.BINARY, 1).listString(col.name());
      f.i32(4, 0).i64(5, rows).i64(6, chunkSize[c]).i64(7, chunkSize[c]).i64(9, chunkOffset[c]);
      f.endStruct();
      f.endStruct();
    }
    f.i64(2, total).i64(3, rows);
    f.endStruct();
    f.string(6, createdBy);
    f.stop();
    byte[] footer = f.bytes();
    out.writeBytes(footer);
    out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(footer.length).array());
    out.writeBytes(MAGIC);
    return out.toByteArray();
  }

  private static byte[] pageData(Column col, int from, int to) {
    ByteArrayOutputStream def = new ByteArrayOutputStream();
    // RLE runs of definition levels (bit width 1)
    int i = from;
    while (i < to) {
      boolean nul = col.nulls()[i];
      int j = i;
      while (j < to && col.nulls()[j] == nul) {
        j++;
      }
      writeVarint(def, (long) (j - i) << 1);
      def.write(nul ? 0 : 1);
      i = j;
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(def.size()).array());
    out.writeBytes(def.toByteArray());
    int nonNull = 0;
    for (int r = from; r < to; r++) {
      if (!col.nulls()[r]) {
        nonNull++;
      }
    }
    switch (col.kind()) {
      case BOOLEAN -> {
        long[] v = (long[]) col.values();
        byte[] bits = new byte[(nonNull + 7) / 8];
        int k = 0;
        for (int r = from; r < to; r++) {
          if (!col.nulls()[r]) {
            if (v[r] != 0) {
              bits[k >> 3] |= (byte) (1 << (k & 7));
            }
            k++;
          }
        }
        out.writeBytes(bits);
      }
      case INT32, INT8 -> {
        long[] v = (long[]) col.values();
        ByteBuffer bb = ByteBuffer.allocate(nonNull * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int r = from; r < to; r++) {
          if (!col.nulls()[r]) {
            bb.putInt((int) v[r]);
          }
        }
        out.writeBytes(bb.array());
      }
      case INT64, TIMESTAMP_NS -> {
        long[] v = (long[]) col.values();
        ByteBuffer bb = ByteBuffer.allocate(nonNull * 8).order(ByteOrder.LITTLE_ENDIAN);
        for (int r = from; r < to; r++) {
          if (!col.nulls()[r]) {
            bb.putLong(v[r]);
          }
        }
        out.writeBytes(bb.array());
      }
      case DOUBLE -> {
        double[] v = (double[]) col.values();
        ByteBuffer bb = ByteBuffer.allocate(nonNull * 8).order(ByteOrder.LITTLE_ENDIAN);
        for (int r = from; r < to; r++) {
          if (!col.nulls()[r]) {
            bb.putDouble(v[r]);
          }
        }
        out.writeBytes(bb.array());
      }
      case STRING -> {
        String[] v = (String[]) col.values();
        byte[] len = new byte[4];
        for (int r = from; r < to; r++) {
          if (!col.nulls()[r]) {
            byte[] b = v[r].getBytes(StandardCharsets.UTF_8);
            ByteBuffer.wrap(len).order(ByteOrder.LITTLE_ENDIAN).putInt(0, b.length);
            out.writeBytes(len);
            out.writeBytes(b);
          }
        }
      }
    }
    return out.toByteArray();
  }

  static void writeVarint(ByteArrayOutputStream o, long v) {
    while ((v & ~0x7FL) != 0) {
      o.write((int) ((v & 0x7F) | 0x80));
      v >>>= 7;
    }
    o.write((int) v);
  }

  /** Decoded file: columns in file order with their logical kind. */
  public record Table(int rows, List<Column> columns) {
    public Column column(String name) {
      for (Column c : columns) {
        if (c.name().equals(name)) {
          return c;
        }
      }
      return null;
    }
  }

  @SuppressWarnings("unchecked")
  public static Table read(byte[] file) {
    int n = file.length;
    if (n < 12 || !java.util.Arrays.equals(file, 0, 4, MAGIC, 0, 4) || !java.util.Arrays.equals(file, n - 4, n, MAGIC, 0, 4)) {
      throw new IllegalArgumentException("not a parquet file");
    }
    int flen = ByteBuffer.wrap(file, n - 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    Map<Integer, Object> fm = new Thrift.Reader(file, n - 8 - flen).struct();
    int rows = (int) Thrift.num(fm, 3);
    List<Object> schema = (List<Object>) fm.get(2);
    List<Object> rgs = (List<Object>) fm.get(4);
    if (rgs.size() != 1) {
      throw new IllegalArgumentException("expected one row group, found " + rgs.size());
    }
    List<Object> chunks = (List<Object>) ((Map<Integer, Object>) rgs.get(0)).get(1);
    List<Column> out = new ArrayList<>();
    for (int c = 0; c < chunks.size(); c++) {
      Map<Integer, Object> se = (Map<Integer, Object>) schema.get(c + 1);
      String name = Thrift.str(se.get(4));
      int phys = (int) Thrift.num(se, 1);
      Kind kind = kindOf(phys, se);
      Map<Integer, Object> md = (Map<Integer, Object>) ((Map<Integer, Object>) chunks.get(c)).get(3);
      if (Thrift.num(md, 4) != 0) {
        throw new IllegalArgumentException("compressed column chunks are not supported");
      }
      long pos = Thrift.num(md, 9);
      boolean[] nulls = new boolean[rows];
      Object vals = switch (kind) {
        case DOUBLE -> new double[rows];
        case STRING -> new String[rows];
        default -> new long[rows];
      };
      int done = 0;
      while (done < rows) {
        Thrift.Reader r = new Thrift.Reader(file, (int) pos);
        Map<Integer, Object> ph = r.struct();
        if (Thrift.num(ph, 1) != 0) {
          throw new IllegalArgumentException("only v1 data pages are supported");
        }
        int size = (int) Thrift.num(ph, 3);
        Map<Integer, Object> dh = (Map<Integer, Object>) ph.get(5);
        int nv = (int) Thrift.num(dh, 1);
        decodePage(file, r.p, size, kind, nv, done, nulls, vals);
        done += nv;
        pos = r.p + size;
      }
      out.add(new Column(name, kind, vals, nulls));
    }
    return new Table(rows, out);
  }

  @SuppressWarnings("unchecked")
  private static Kind kindOf(int phys, Map<Integer, Object> se) {
    Map<Integer, Object> lt = (Map<Integer, Object>) se.get(10);
    return switch (phys) {
      case BOOLEAN -> Kind.BOOLEAN;
      case INT32 -> lt != null && lt.containsKey(10) ? Kind.INT8 : Kind.INT32;
      case INT64 -> lt != null && lt.containsKey(8) ? Kind.TIMESTAMP_NS : Kind.INT64;
      case DOUBLE -> Kind.DOUBLE;
      case BYTE_ARRAY -> Kind.STRING;
      default -> throw new IllegalArgumentException("unsupported physical type " + phys);
    };
  }

  private static void decodePage(byte[] f, int p, int size, Kind kind, int nv, int base, boolean[] nulls, Object vals) {
    ByteBuffer bb = ByteBuffer.wrap(f, p, size).order(ByteOrder.LITTLE_ENDIAN);
    int dlen = bb.getInt();
    int dend = bb.position() + dlen;
    int k = 0;
    while (k < nv && bb.position() < dend) {
      long h = 0;
      int shift = 0;
      while (true) {
        int x = bb.get() & 0xFF;
        h |= (long) (x & 0x7F) << shift;
        if ((x & 0x80) == 0) {
          break;
        }
        shift += 7;
      }
      if ((h & 1) == 0) {
        int cnt = (int) (h >>> 1);
        boolean nul = bb.get() == 0;
        for (int i = 0; i < cnt && k < nv; i++) {
          nulls[base + k++] = nul;
        }
      } else {
        int groups = (int) (h >>> 1);
        for (int g = 0; g < groups; g++) {
          int bits = bb.get() & 0xFF;
          for (int i = 0; i < 8 && k < nv; i++) {
            nulls[base + k++] = ((bits >> i) & 1) == 0;
          }
        }
      }
    }
    bb.position(dend);
    int bitIdx = 0;
    byte cur = 0;
    for (int i = 0; i < nv; i++) {
      int r = base + i;
      if (nulls[r]) {
        continue;
      }
      switch (kind) {
        case BOOLEAN -> {
          if ((bitIdx & 7) == 0) {
            cur = bb.get();
          }
          ((long[]) vals)[r] = (cur >> (bitIdx & 7)) & 1;
          bitIdx++;
        }
        case INT32, INT8 -> ((long[]) vals)[r] = bb.getInt();
        case INT64, TIMESTAMP_NS -> ((long[]) vals)[r] = bb.getLong();
        case DOUBLE -> ((double[]) vals)[r] = bb.getDouble();
        case STRING -> {
          int len = bb.getInt();
          ((String[]) vals)[r] = new String(f, bb.position(), len, StandardCharsets.UTF_8);
          bb.position(bb.position() + len);
        }
      }
    }
  }
}
