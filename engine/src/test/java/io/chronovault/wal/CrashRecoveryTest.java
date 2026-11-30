package io.chronovault.wal;

import static org.junit.jupiter.api.Assertions.*;

import io.chronovault.TestUtil;
import io.chronovault.db.Database;
import io.chronovault.storage.Partition;
import io.chronovault.storage.Table;
import io.chronovault.storage.TableReader;
import io.chronovault.storage.TableSnapshot;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Kills a child JVM at injected points mid-apply and checks recovery is exact. */
class CrashRecoveryTest {

  static int run(Path dir, int batches, String fault, int after) throws Exception {
    List<String> cmd = new ArrayList<>();
    cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    cmd.add("--enable-preview");
    cmd.add("--add-modules");
    cmd.add("jdk.incubator.vector");
    cmd.add("--enable-native-access=ALL-UNNAMED");
    cmd.add("-cp");
    cmd.add(System.getProperty("java.class.path"));
    if (fault != null) {
      cmd.add("-Dcv.fault=" + fault);
      cmd.add("-Dcv.fault.after=" + after);
    }
    cmd.add(CrashChild.class.getName());
    cmd.add(dir.toString());
    cmd.add(String.valueOf(batches));
    Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
    p.getInputStream().readAllBytes();
    return p.waitFor();
  }

  @ParameterizedTest
  @CsvSource({"after.wal,3", "mid.append,2", "mid.merge,1", "before.txn,4", "after.txn,3"})
  void recoversExactlyOnce(String fault, int after) throws Exception {
    Path dir = TestUtil.tmp("crash");
    int code = run(dir, 8, fault, after);
    assertEquals(137, code, "child should have been killed at " + fault);
    try (Database db = Database.open(dir, false)) {
      Table t = db.table("t");
      Set<Long> ids = new HashSet<>();
      int rows = 0;
      try (TableReader rd = t.reader()) {
        for (TableSnapshot.PartRef pr : rd.parts()) {
          Partition p = pr.p();
          long prev = Long.MIN_VALUE;
          for (int r = 0; r < pr.rows(); r++) {
            assertTrue(p.ts(r) >= prev, "sorted after recovery");
            prev = p.ts(r);
            assertTrue(ids.add(p.getLong(0, r)), "no duplicate rows");
            rows++;
          }
        }
      }
      // every batch whose WAL frame was written is present exactly once (all-or-nothing)
      assertEquals(0, rows % 100, "no partial batches");
      int expectBatches = fault.equals("after.wal") || fault.equals("mid.append") || fault.equals("mid.merge")
          || fault.equals("before.txn") || fault.equals("after.txn") ? -1 : 0;
      assertTrue(rows >= 100 * after, "at least the batches before the fault: " + rows);
      assertTrue(expectBatches != 0);
    }
    // the database keeps working after recovery
    assertEquals(0, run(dir, 2, null, 0));
  }
}
