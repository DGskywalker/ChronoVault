package io.chronovault.cold;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Minimal object-store interface for the cold tier. */
public interface ObjectStore {
  void put(String key, byte[] data);

  byte[] get(String key);

  boolean exists(String key);

  void delete(String key);

  String describe();

  /** Filesystem-backed store (used when no S3 endpoint is configured, and in tests). */
  final class Local implements ObjectStore {
    private final Path root;

    public Local(Path root) {
      this.root = root;
    }

    private Path path(String key) {
      Path p = root.resolve(key).normalize();
      if (!p.startsWith(root)) {
        throw new IllegalArgumentException("bad key " + key);
      }
      return p;
    }

    @Override
    public void put(String key, byte[] data) {
      try {
        Path p = path(key);
        Files.createDirectories(p.getParent());
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
        Files.write(tmp, data);
        Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Override
    public byte[] get(String key) {
      try {
        return Files.readAllBytes(path(key));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Override
    public boolean exists(String key) {
      return Files.exists(path(key));
    }

    @Override
    public void delete(String key) {
      try {
        Files.deleteIfExists(path(key));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Override
    public String describe() {
      return "file://" + root.toAbsolutePath();
    }
  }
}
