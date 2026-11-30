package io.chronovault.integrity;

import io.chronovault.nativelib.Native;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/** Pure Java BLAKE3 (hash mode, 32-byte output), plus an optional native path. */
public final class Blake3 {
  private static final int[] IV = {
    0x6A09E667, 0xBB67AE85, 0x3C6EF372, 0xA54FF53A, 0x510E527F, 0x9B05688C, 0x1F83D9AB, 0x5BE0CD19
  };
  private static final int[] PERM = {2, 6, 3, 10, 7, 0, 4, 13, 1, 11, 12, 5, 9, 14, 15, 8};
  private static final int CHUNK_START = 1;
  private static final int CHUNK_END = 2;
  private static final int PARENT = 4;
  private static final int ROOT = 8;
  private static final int CHUNK_LEN = 1024;

  private Blake3() {}

  private static void g(int[] s, int a, int b, int c, int d, int x, int y) {
    s[a] = s[a] + s[b] + x;
    s[d] = Integer.rotateRight(s[d] ^ s[a], 16);
    s[c] = s[c] + s[d];
    s[b] = Integer.rotateRight(s[b] ^ s[c], 12);
    s[a] = s[a] + s[b] + y;
    s[d] = Integer.rotateRight(s[d] ^ s[a], 8);
    s[c] = s[c] + s[d];
    s[b] = Integer.rotateRight(s[b] ^ s[c], 7);
  }

  private static void compress(
      int[] cv, int[] block, long counter, int blockLen, int flags, int[] out, int[] s, int[] m, int[] t) {
    System.arraycopy(cv, 0, s, 0, 8);
    s[8] = IV[0];
    s[9] = IV[1];
    s[10] = IV[2];
    s[11] = IV[3];
    s[12] = (int) counter;
    s[13] = (int) (counter >>> 32);
    s[14] = blockLen;
    s[15] = flags;
    System.arraycopy(block, 0, m, 0, 16);
    for (int r = 0; r < 7; r++) {
      g(s, 0, 4, 8, 12, m[0], m[1]);
      g(s, 1, 5, 9, 13, m[2], m[3]);
      g(s, 2, 6, 10, 14, m[4], m[5]);
      g(s, 3, 7, 11, 15, m[6], m[7]);
      g(s, 0, 5, 10, 15, m[8], m[9]);
      g(s, 1, 6, 11, 12, m[10], m[11]);
      g(s, 2, 7, 8, 13, m[12], m[13]);
      g(s, 3, 4, 9, 14, m[14], m[15]);
      if (r < 6) {
        for (int i = 0; i < 16; i++) {
          t[i] = m[PERM[i]];
        }
        System.arraycopy(t, 0, m, 0, 16);
      }
    }
    for (int i = 0; i < 8; i++) {
      out[i] = s[i] ^ s[i + 8];
      out[i + 8] = s[i + 8] ^ cv[i];
    }
  }

  /** Streaming hasher over byte arrays. */
  public static final class Hasher {
    private final int[] cvStack = new int[54 * 8];
    private int sp;
    private final int[] cv = new int[8];
    private final byte[] buf = new byte[64];
    private int bufLen;
    private int blocksCompressed;
    private long chunkCounter;
    private final int[] block = new int[16];
    private final int[] out = new int[16];
    private final int[] s = new int[16];
    private final int[] m = new int[16];
    private final int[] t = new int[16];

    public Hasher() {
      reset();
    }

    public Hasher reset() {
      System.arraycopy(IV, 0, cv, 0, 8);
      sp = 0;
      bufLen = 0;
      blocksCompressed = 0;
      chunkCounter = 0;
      return this;
    }

    private int chunkLen() {
      return blocksCompressed * 64 + bufLen;
    }

    private void loadBlock() {
      for (int i = 0; i < 16; i++) {
        int o = i * 4;
        block[i] =
            (o < bufLen ? buf[o] & 0xFF : 0)
                | (o + 1 < bufLen ? (buf[o + 1] & 0xFF) << 8 : 0)
                | (o + 2 < bufLen ? (buf[o + 2] & 0xFF) << 16 : 0)
                | (o + 3 < bufLen ? (buf[o + 3] & 0xFF) << 24 : 0);
      }
    }

    public Hasher update(byte b) {
      return update(new byte[] {b}, 0, 1);
    }

    public Hasher update(byte[] in) {
      return update(in, 0, in.length);
    }

    public Hasher updateLong(long v) {
      byte[] b = new byte[8];
      for (int i = 0; i < 8; i++) {
        b[i] = (byte) (v >>> (8 * i));
      }
      return update(b, 0, 8);
    }

    public Hasher updateInt(int v) {
      return update(
          new byte[] {(byte) v, (byte) (v >>> 8), (byte) (v >>> 16), (byte) (v >>> 24)}, 0, 4);
    }

    public Hasher update(byte[] in, int off, int len) {
      while (len > 0) {
        if (chunkLen() == CHUNK_LEN) {
          // finish chunk
          loadBlock();
          int[] ccv = new int[8];
          compress(cv, block, chunkCounter, bufLen, CHUNK_END | (blocksCompressed == 0 ? CHUNK_START : 0), out, s, m, t);
          System.arraycopy(out, 0, ccv, 0, 8);
          long total = ++chunkCounter;
          while ((total & 1) == 0) {
            sp--;
            int[] blk = new int[16];
            System.arraycopy(cvStack, sp * 8, blk, 0, 8);
            System.arraycopy(ccv, 0, blk, 8, 8);
            compress(IV, blk, 0, 64, PARENT, out, s, m, t);
            System.arraycopy(out, 0, ccv, 0, 8);
            total >>>= 1;
          }
          System.arraycopy(ccv, 0, cvStack, sp * 8, 8);
          sp++;
          System.arraycopy(IV, 0, cv, 0, 8);
          bufLen = 0;
          blocksCompressed = 0;
        }
        if (bufLen == 64) {
          loadBlock();
          compress(cv, block, chunkCounter, 64, blocksCompressed == 0 ? CHUNK_START : 0, out, s, m, t);
          System.arraycopy(out, 0, cv, 0, 8);
          blocksCompressed++;
          bufLen = 0;
        }
        int want = Math.min(64 - bufLen, CHUNK_LEN - chunkLen());
        int take = Math.min(want, len);
        System.arraycopy(in, off, buf, bufLen, take);
        bufLen += take;
        off += take;
        len -= take;
      }
      return this;
    }

    public byte[] digest() {
      loadBlock();
      int[] ocv = cv.clone();
      int[] oblock = block.clone();
      long ocounter = chunkCounter;
      int olen = bufLen;
      int oflags = CHUNK_END | (blocksCompressed == 0 ? CHUNK_START : 0);
      int rem = sp;
      while (rem > 0) {
        rem--;
        compress(ocv, oblock, ocounter, olen, oflags, out, s, m, t);
        int[] blk = new int[16];
        System.arraycopy(cvStack, rem * 8, blk, 0, 8);
        System.arraycopy(out, 0, blk, 8, 8);
        ocv = IV.clone();
        oblock = blk;
        ocounter = 0;
        olen = 64;
        oflags = PARENT;
      }
      compress(ocv, oblock, 0, olen, oflags | ROOT, out, s, m, t);
      byte[] d = new byte[32];
      for (int i = 0; i < 8; i++) {
        d[4 * i] = (byte) out[i];
        d[4 * i + 1] = (byte) (out[i] >>> 8);
        d[4 * i + 2] = (byte) (out[i] >>> 16);
        d[4 * i + 3] = (byte) (out[i] >>> 24);
      }
      return d;
    }
  }

  public static byte[] hash(byte[] in) {
    return new Hasher().update(in).digest();
  }

  public static byte[] hash(byte[] in, int off, int len) {
    return new Hasher().update(in, off, len).digest();
  }

  /** Native C++ BLAKE3 over a byte array (falls back to Java). */
  public static byte[] hashNative(byte[] in) {
    if (!Native.available()) {
      return hash(in);
    }
    try (Arena a = Arena.ofConfined()) {
      MemorySegment src = a.allocate(Math.max(1, in.length));
      MemorySegment.copy(in, 0, src, ValueLayout.JAVA_BYTE, 0, in.length);
      MemorySegment out = a.allocate(32);
      Native.blake3(src, in.length, out);
      byte[] d = new byte[32];
      MemorySegment.copy(out, ValueLayout.JAVA_BYTE, 0, d, 0, 32);
      return d;
    }
  }

  /** Native hash of an existing memory segment region. */
  public static byte[] hashNative(MemorySegment seg, long off, long len) {
    try (Arena a = Arena.ofConfined()) {
      MemorySegment out = a.allocate(32);
      Native.blake3(seg.asSlice(off, len), len, out);
      byte[] d = new byte[32];
      MemorySegment.copy(out, ValueLayout.JAVA_BYTE, 0, d, 0, 32);
      return d;
    }
  }

  public static String hex(byte[] b) {
    StringBuilder sb = new StringBuilder(b.length * 2);
    for (byte x : b) {
      sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
    }
    return sb.toString();
  }

  public static byte[] unhex(String s) {
    byte[] b = new byte[s.length() / 2];
    for (int i = 0; i < b.length; i++) {
      b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return b;
  }
}
