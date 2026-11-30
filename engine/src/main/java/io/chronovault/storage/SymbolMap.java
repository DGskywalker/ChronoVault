package io.chronovault.storage;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Append-only per-table symbol dictionary for one SYMBOL column. */
public final class SymbolMap {
  private final Path file;
  private final List<String> values = new ArrayList<>();
  private final Map<String, Integer> ids = new HashMap<>();
  private volatile String[] snapshot = new String[0];
  private int persisted;

  public SymbolMap(Path file) {
    this.file = file;
    try {
      if (Files.exists(file)) {
        ByteBuffer bb = ByteBuffer.wrap(Files.readAllBytes(file));
        while (bb.remaining() >= 4) {
          int len = bb.getInt();
          if (len < 0 || bb.remaining() < len) {
            break; // torn tail
          }
          byte[] b = new byte[len];
          bb.get(b);
          add(new String(b, StandardCharsets.UTF_8));
        }
        persisted = values.size();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    publish();
  }

  private int add(String s) {
    int id = values.size();
    values.add(s);
    ids.put(s, id);
    return id;
  }

  public synchronized int idOf(String s) {
    if (s == null) {
      return -1;
    }
    Integer id = ids.get(s);
    return id == null ? add(s) : id;
  }

  /** Returns the id or -2 if absent (does not insert). */
  public synchronized int lookup(String s) {
    Integer id = ids.get(s);
    return id == null ? -2 : id;
  }

  /** Persists new entries and publishes the reader snapshot. */
  public synchronized void flush() {
    if (persisted < values.size()) {
      try (DataOutputStream out =
          new DataOutputStream(
              new java.io.BufferedOutputStream(
                  Files.newOutputStream(
                      file, StandardOpenOption.CREATE, StandardOpenOption.APPEND)))) {
        for (int i = persisted; i < values.size(); i++) {
          byte[] b = values.get(i).getBytes(StandardCharsets.UTF_8);
          out.writeInt(b.length);
          out.write(b);
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      persisted = values.size();
    }
    publish();
  }

  private void publish() {
    snapshot = values.toArray(new String[0]);
  }

  /** Immutable view for readers (id → value). */
  public String[] values() {
    return snapshot;
  }

  public synchronized int size() {
    return values.size();
  }
}
