package io.chronovault.integrity;

import io.chronovault.core.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Append-only, hash-chained (and optionally Ed25519-signed) commit log, one JSON entry per line. */
public final class CommitLog {
  public static final String GENESIS = "0".repeat(64);
  private final Path file;
  private final Signer signer;
  private long seq;
  private String head = GENESIS;

  public record Problem(long line, String reason) {}

  public CommitLog(Path file, Signer signer) {
    this.file = file;
    this.signer = signer;
    try {
      Files.createDirectories(file.getParent());
      if (Files.exists(file)) {
        for (String line : Files.readAllLines(file)) {
          if (line.isBlank()) {
            continue;
          }
          Map<String, Object> e = Json.parseObject(line);
          seq = ((Number) e.get("seq")).longValue();
          head = (String) e.get("hash");
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Appends an entry; fields are written in the given insertion order. Returns the entry hash. */
  public synchronized String append(String kind, long kf, Map<String, Object> fields) {
    Map<String, Object> e = new LinkedHashMap<>();
    e.put("seq", seq + 1);
    e.put("prev", head);
    e.put("kf", kf);
    e.put("kind", kind);
    e.putAll(fields);
    String body = Json.write(e);
    String h = Blake3.hex(Blake3.hash(body.getBytes(StandardCharsets.UTF_8)));
    e.put("hash", h);
    if (signer != null) {
      e.put("sig", signer.sign(h));
      e.put("pub", signer.publicKeyB64());
    }
    try {
      Files.writeString(
          file, Json.write(e) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException ex) {
      throw new UncheckedIOException(ex);
    }
    seq++;
    head = h;
    return h;
  }

  public synchronized String head() {
    return head;
  }

  public synchronized long seq() {
    return seq;
  }

  public Path file() {
    return file;
  }

  /** Re-verifies the whole chain: hashes, prev links, sequence numbers and signatures. */
  public List<Problem> verify() {
    List<Problem> out = new ArrayList<>();
    try {
      if (!Files.exists(file)) {
        return out;
      }
      String prev = GENESIS;
      long expectSeq = 1;
      long ln = 0;
      for (String line : Files.readAllLines(file)) {
        ln++;
        if (line.isBlank()) {
          continue;
        }
        Map<String, Object> e;
        try {
          e = Json.parseObject(line);
        } catch (RuntimeException ex) {
          out.add(new Problem(ln, "unparseable entry"));
          continue;
        }
        String hash = (String) e.remove("hash");
        String sig = (String) e.remove("sig");
        String pub = (String) e.remove("pub");
        String body = Json.write(e);
        String h = Blake3.hex(Blake3.hash(body.getBytes(StandardCharsets.UTF_8)));
        if (!h.equals(hash)) {
          out.add(new Problem(ln, "entry hash mismatch (content modified)"));
        }
        if (!prev.equals(e.get("prev"))) {
          out.add(new Problem(ln, "broken chain: prev does not match previous entry hash"));
        }
        long s = ((Number) e.get("seq")).longValue();
        if (s != expectSeq) {
          out.add(new Problem(ln, "sequence gap/reorder: expected " + expectSeq + " got " + s));
        }
        if (sig != null && !Signer.verify(pub, hash, sig)) {
          out.add(new Problem(ln, "bad signature"));
        }
        prev = hash;
        expectSeq = s + 1;
      }
    } catch (IOException ex) {
      throw new UncheckedIOException(ex);
    }
    return out;
  }
}
