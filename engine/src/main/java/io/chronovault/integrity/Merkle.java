package io.chronovault.integrity;

import java.util.ArrayList;
import java.util.List;

/** Binary Merkle tree with odd-node promotion (see docs/design/merkle.md). */
public final class Merkle {
  private Merkle() {}

  public record Step(byte[] hash, boolean siblingOnLeft) {}

  public static byte[] node(byte[] l, byte[] r) {
    return new Blake3.Hasher().update((byte) 1).update(l).update(r).digest();
  }

  public static byte[] emptyRoot() {
    return Blake3.hash(new byte[] {7});
  }

  public static byte[] root(List<byte[]> leaves) {
    if (leaves.isEmpty()) {
      return emptyRoot();
    }
    List<byte[]> level = leaves;
    while (level.size() > 1) {
      List<byte[]> next = new ArrayList<>((level.size() + 1) / 2);
      for (int i = 0; i < level.size(); i += 2) {
        next.add(i + 1 < level.size() ? node(level.get(i), level.get(i + 1)) : level.get(i));
      }
      level = next;
    }
    return level.get(0);
  }

  public static List<Step> path(List<byte[]> leaves, int index) {
    List<Step> out = new ArrayList<>();
    List<byte[]> level = leaves;
    int i = index;
    while (level.size() > 1) {
      int sib = (i % 2 == 0) ? i + 1 : i - 1;
      if (sib < level.size()) {
        out.add(new Step(level.get(sib), sib < i));
      }
      List<byte[]> next = new ArrayList<>((level.size() + 1) / 2);
      for (int k = 0; k < level.size(); k += 2) {
        next.add(k + 1 < level.size() ? node(level.get(k), level.get(k + 1)) : level.get(k));
      }
      level = next;
      i /= 2;
    }
    return out;
  }

  public static byte[] climb(byte[] leaf, List<Step> path) {
    byte[] h = leaf;
    for (Step s : path) {
      h = s.siblingOnLeft() ? node(s.hash(), h) : node(h, s.hash());
    }
    return h;
  }
}
