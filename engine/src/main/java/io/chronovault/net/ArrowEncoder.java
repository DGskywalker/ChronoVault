package io.chronovault.net;

import io.chronovault.exec.OutCol;
import io.chronovault.plan.Session;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.TimeStampNanoTZVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowStreamWriter;

/** Encodes a query result as an Arrow IPC stream (one record batch per 64k rows). */
public final class ArrowEncoder {
  private static final int CHUNK = 65536;

  private ArrowEncoder() {}

  public static byte[] encode(Session.Result r) throws IOException {
    try (BufferAllocator alloc = new RootAllocator()) {
      List<FieldVector> vecs = new ArrayList<>();
      for (OutCol c : r.schema) {
        vecs.add(switch (c.type()) {
          case BOOL -> new BitVector(c.name(), alloc);
          case LONG -> new BigIntVector(c.name(), alloc);
          case DOUBLE -> new Float8Vector(c.name(), alloc);
          case TIMESTAMP -> new TimeStampNanoTZVector(c.name(), alloc, "UTC");
          case STRING, SYMBOL -> new VarCharVector(c.name(), alloc);
        });
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (VectorSchemaRoot root = new VectorSchemaRoot(vecs);
          ArrowStreamWriter w = new ArrowStreamWriter(root, null, Channels.newChannel(out))) {
        w.start();
        int n = r.size();
        int from = 0;
        do {
          int len = Math.min(CHUNK, n - from);
          for (FieldVector v : vecs) {
            v.reset();
            v.setInitialCapacity(Math.max(len, 1));
            v.allocateNew();
          }
          for (int c = 0; c < vecs.size(); c++) {
            FieldVector v = vecs.get(c);
            for (int i = 0; i < len; i++) {
              Object o = r.get(from + i, c);
              if (o == null) {
                v.setNull(i);
                continue;
              }
              switch (v) {
                case BitVector b -> b.setSafe(i, ((Boolean) o) ? 1 : 0);
                case BigIntVector b -> b.setSafe(i, ((Number) o).longValue());
                case Float8Vector b -> b.setSafe(i, ((Number) o).doubleValue());
                case TimeStampNanoTZVector b -> b.setSafe(i, ((Number) o).longValue());
                case VarCharVector b -> b.setSafe(i, o.toString().getBytes(StandardCharsets.UTF_8));
                default -> throw new IllegalStateException();
              }
            }
            v.setValueCount(len);
          }
          root.setRowCount(len);
          w.writeBatch();
          from += len;
        } while (from < n);
        w.end();
      }
      return out.toByteArray();
    }
  }
}
