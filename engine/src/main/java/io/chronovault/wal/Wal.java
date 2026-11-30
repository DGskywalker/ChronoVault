package io.chronovault.wal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

/**
 * Write-ahead log of checksummed frames: [magic u32][txn u64][len u32][crc32c u32][payload]. A
 * frame with a bad checksum or a torn tail ends replay of that segment.
 */
public final class Wal implements AutoCloseable {
  public static final int MAGIC = 0xC0DEC0DE;
  private static final long SEGMENT_BYTES = 64L << 20;
  private final Path dir;
  private final boolean fsync;
  private FileChannel ch;
  private long segId;
  private long segMaxTxn;

  public record Frame(long txn, byte[] payload) {}

  public Wal(Path dir, boolean fsync) {
    this.dir = dir;
    this.fsync = fsync;
    try {
      Files.createDirectories(dir);
      List<Long> ids = segments();
      segId = ids.isEmpty() ? 0 : ids.get(ids.size() - 1) + 1;
      open();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void open() throws IOException {
    ch =
        FileChannel.open(
            dir.resolve(segId + ".cvw"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND);
    segMaxTxn = 0;
  }

  private List<Long> segments() throws IOException {
    List<Long> ids = new ArrayList<>();
    try (Stream<Path> s = Files.list(dir)) {
      s.forEach(
          p -> {
            String n = p.getFileName().toString();
            if (n.endsWith(".cvw")) {
              ids.add(Long.parseLong(n.substring(0, n.length() - 4)));
            }
          });
    }
    ids.sort(Long::compare);
    return ids;
  }

  public synchronized void append(long txn, byte[] payload) {
    try {
      ByteBuffer bb = ByteBuffer.allocate(20 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
      CRC32C crc = new CRC32C();
      crc.update(payload);
      bb.putInt(MAGIC).putLong(txn).putInt(payload.length).putInt((int) crc.getValue());
      bb.put(payload).flip();
      while (bb.hasRemaining()) {
        ch.write(bb);
      }
      if (fsync) {
        ch.force(false);
      }
      segMaxTxn = Math.max(segMaxTxn, txn);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Called after the txn file is durable: rolls the segment if large and drops old ones. */
  public synchronized void checkpoint(long committedTxn) {
    try {
      if (ch.size() > SEGMENT_BYTES) {
        ch.close();
        segId++;
        open();
      }
      for (long id : segments()) {
        if (id < segId) {
          Path p = dir.resolve(id + ".cvw");
          long max = 0;
          for (Frame f : readSegment(p)) {
            max = Math.max(max, f.txn());
          }
          if (max <= committedTxn) {
            Files.deleteIfExists(p);
          }
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** All valid frames in all segments, in order. */
  public synchronized List<Frame> readAll() {
    List<Frame> out = new ArrayList<>();
    try {
      for (long id : segments()) {
        out.addAll(readSegment(dir.resolve(id + ".cvw")));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out;
  }

  static List<Frame> readSegment(Path p) throws IOException {
    List<Frame> out = new ArrayList<>();
    ByteBuffer bb = ByteBuffer.wrap(Files.readAllBytes(p)).order(ByteOrder.LITTLE_ENDIAN);
    while (bb.remaining() >= 20) {
      int magic = bb.getInt();
      long txn = bb.getLong();
      int len = bb.getInt();
      int crc = bb.getInt();
      if (magic != MAGIC || len < 0 || bb.remaining() < len) {
        break;
      }
      byte[] payload = new byte[len];
      bb.get(payload);
      CRC32C c = new CRC32C();
      c.update(payload);
      if ((int) c.getValue() != crc) {
        break;
      }
      out.add(new Frame(txn, payload));
    }
    return out;
  }

  @Override
  public synchronized void close() {
    try {
      ch.close();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
