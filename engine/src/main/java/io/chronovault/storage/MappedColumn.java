package io.chronovault.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * A memory-mapped, append-capable file backed by the FFM API. The mapping grows by doubling;
 * retired mappings stay valid until {@link #close()} so concurrent readers never fault.
 */
public final class MappedColumn implements AutoCloseable {
  public static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED;
  public static final ValueLayout.OfDouble DOUBLE = ValueLayout.JAVA_DOUBLE_UNALIGNED;
  public static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT_UNALIGNED;
  public static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;
  private static final long MIN_CAP = 1 << 16;

  private final Path path;
  private final FileChannel ch;
  private final boolean writable;
  private final List<Arena> arenas = new ArrayList<>();
  private volatile MemorySegment seg;
  private long size;
  private long capacity;

  private MappedColumn(Path path, boolean writable) throws IOException {
    this.path = path;
    this.writable = writable;
    this.ch =
        writable
            ? FileChannel.open(
                path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
            : FileChannel.open(path, StandardOpenOption.READ);
    this.size = ch.size();
    this.capacity = 0;
    remap(Math.max(size, writable ? MIN_CAP : 0));
  }

  public static MappedColumn open(Path path, boolean writable) {
    try {
      if (!writable && !Files.exists(path)) {
        Files.createFile(path);
      }
      return new MappedColumn(path, writable);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void remap(long cap) throws IOException {
    if (cap == 0) {
      seg = MemorySegment.NULL;
      capacity = 0;
      return;
    }
    if (writable && ch.size() < cap) {
      // extend sparse file; logical size is tracked separately
      ch.write(java.nio.ByteBuffer.wrap(new byte[] {0}), cap - 1);
    }
    long mapLen = writable ? cap : Math.min(cap, ch.size());
    Arena a = Arena.ofShared();
    seg =
        ch.map(
            writable ? FileChannel.MapMode.READ_WRITE : FileChannel.MapMode.READ_ONLY,
            0,
            mapLen,
            a);
    arenas.add(a);
    capacity = mapLen;
  }

  public void ensure(long bytes) {
    if (bytes <= capacity) {
      return;
    }
    long c = Math.max(capacity, MIN_CAP);
    while (c < bytes) {
      c <<= 1;
    }
    try {
      remap(c);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public MemorySegment segment() {
    return seg;
  }

  public long size() {
    return size;
  }

  public void setSize(long s) {
    ensure(s);
    this.size = s;
  }

  public Path path() {
    return path;
  }

  public void putLong(long off, long v) {
    ensure(off + 8);
    seg.set(LONG, off, v);
  }

  public long getLong(long off) {
    return seg.get(LONG, off);
  }

  public void appendBytes(byte[] b, int off, int len) {
    ensure(size + len);
    MemorySegment.copy(b, off, seg, BYTE, size, len);
    size += len;
  }

  public void force() {
    if (writable && seg != null && seg != MemorySegment.NULL) {
      seg.force();
    }
  }

  /** Truncates the backing file to the logical size (on close / seal). */
  public void truncateToSize() {
    try {
      force();
      if (writable) {
        // remap at exact size so the old larger mapping is no longer the active one
        for (Arena a : arenas) {
          a.close();
        }
        arenas.clear();
        ch.truncate(size);
        capacity = 0;
        remap(Math.max(size, 0));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public void close() {
    try {
      force();
      for (Arena a : arenas) {
        a.close();
      }
      arenas.clear();
      if (writable) {
        ch.truncate(size);
      }
      ch.close();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
