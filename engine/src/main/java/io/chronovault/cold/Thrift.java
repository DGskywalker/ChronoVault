package io.chronovault.cold;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal Thrift compact protocol: a struct writer and a generic struct reader. */
final class Thrift {
  static final int BOOL_TRUE = 1;
  static final int BOOL_FALSE = 2;
  static final int BYTE = 3;
  static final int I16 = 4;
  static final int I32 = 5;
  static final int I64 = 6;
  static final int DOUBLE = 7;
  static final int BINARY = 8;
  static final int LIST = 9;
  static final int STRUCT = 12;

  private Thrift() {}

  /** Streaming compact-protocol writer. */
  static final class Writer {
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final Deque<Integer> lastIds = new ArrayDeque<>();
    private int lastId;

    void varint(long v) {
      while ((v & ~0x7FL) != 0) {
        out.write((int) ((v & 0x7F) | 0x80));
        v >>>= 7;
      }
      out.write((int) v);
    }

    static long zigzag(long v) {
      return (v << 1) ^ (v >> 63);
    }

    private void header(int id, int type) {
      int delta = id - lastId;
      if (delta > 0 && delta <= 15) {
        out.write((delta << 4) | type);
      } else {
        out.write(type);
        varint(zigzag(id));
      }
      lastId = id;
    }

    Writer i32(int id, int v) {
      header(id, I32);
      varint(zigzag(v));
      return this;
    }

    Writer i64(int id, long v) {
      header(id, I64);
      varint(zigzag(v));
      return this;
    }

    Writer i8(int id, int v) {
      header(id, BYTE);
      out.write(v);
      return this;
    }

    Writer bool(int id, boolean v) {
      header(id, v ? BOOL_TRUE : BOOL_FALSE);
      return this;
    }

    Writer string(int id, String s) {
      header(id, BINARY);
      byte[] b = s.getBytes(StandardCharsets.UTF_8);
      varint(b.length);
      out.write(b, 0, b.length);
      return this;
    }

    Writer beginStruct(int id) {
      header(id, STRUCT);
      lastIds.push(lastId);
      lastId = 0;
      return this;
    }

    Writer endStruct() {
      out.write(0);
      lastId = lastIds.pop();
      return this;
    }

    /** Begins a list field; then call {@link #listStruct()}/{@link #listI32}/{@link #listString}. */
    Writer beginList(int id, int elemType, int size) {
      header(id, LIST);
      if (size < 15) {
        out.write((size << 4) | elemType);
      } else {
        out.write(0xF0 | elemType);
        varint(size);
      }
      return this;
    }

    Writer listI32(int v) {
      varint(zigzag(v));
      return this;
    }

    Writer listString(String s) {
      byte[] b = s.getBytes(StandardCharsets.UTF_8);
      varint(b.length);
      out.write(b, 0, b.length);
      return this;
    }

    /** Begins a struct element inside a list. */
    Writer listStruct() {
      lastIds.push(lastId);
      lastId = 0;
      return this;
    }

    Writer stop() {
      out.write(0);
      return this;
    }

    byte[] bytes() {
      return out.toByteArray();
    }
  }

  /** Generic reader producing {@code Map<Integer, Object>} structs and {@code List} lists. */
  static final class Reader {
    final byte[] b;
    int p;

    Reader(byte[] b, int p) {
      this.b = b;
      this.p = p;
    }

    long varint() {
      long v = 0;
      int shift = 0;
      while (true) {
        int x = b[p++] & 0xFF;
        v |= (long) (x & 0x7F) << shift;
        if ((x & 0x80) == 0) {
          return v;
        }
        shift += 7;
        if (shift > 63) {
          throw new IllegalStateException("varint too long");
        }
      }
    }

    long zz() {
      long v = varint();
      return (v >>> 1) ^ -(v & 1);
    }

    Map<Integer, Object> struct() {
      Map<Integer, Object> m = new LinkedHashMap<>();
      int last = 0;
      while (true) {
        int h = b[p++] & 0xFF;
        if (h == 0) {
          return m;
        }
        int type = h & 0x0F;
        int delta = h >>> 4;
        int id = delta != 0 ? last + delta : (int) zz();
        last = id;
        m.put(id, value(type));
      }
    }

    Object value(int type) {
      return switch (type) {
        case BOOL_TRUE -> Boolean.TRUE;
        case BOOL_FALSE -> Boolean.FALSE;
        case BYTE -> (long) b[p++];
        case I16, I32, I64 -> zz();
        case DOUBLE -> {
          long bits = 0;
          for (int i = 0; i < 8; i++) {
            bits |= (long) (b[p++] & 0xFF) << (8 * i);
          }
          yield Double.longBitsToDouble(bits);
        }
        case BINARY -> {
          int n = (int) varint();
          byte[] v = java.util.Arrays.copyOfRange(b, p, p + n);
          p += n;
          yield v;
        }
        case LIST, 10 -> {
          int h = b[p++] & 0xFF;
          int size = h >>> 4;
          int et = h & 0x0F;
          if (size == 15) {
            size = (int) varint();
          }
          List<Object> l = new ArrayList<>(size);
          for (int i = 0; i < size; i++) {
            l.add(et == BOOL_TRUE || et == BOOL_FALSE ? (b[p++] == 1) : value(et));
          }
          yield l;
        }
        case STRUCT -> struct();
        default -> throw new IllegalStateException("unsupported thrift type " + type);
      };
    }
  }

  static String str(Object o) {
    return new String((byte[]) o, StandardCharsets.UTF_8);
  }

  static long num(Map<Integer, Object> m, int id) {
    Object o = m.get(id);
    if (o == null) {
      throw new IllegalStateException("missing thrift field " + id);
    }
    return (Long) o;
  }
}
