package io.chronovault;

import io.chronovault.core.ColumnDef;
import io.chronovault.core.ColumnType;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class TestUtil {
  private TestUtil() {}

  public static Path tmp(String prefix) {
    try {
      return Files.createTempDirectory("cv-" + prefix);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  public static List<ColumnDef> tradeCols() {
    return List.of(
        new ColumnDef("symbol", ColumnType.SYMBOL),
        new ColumnDef("trade_id", ColumnType.LONG),
        new ColumnDef("price", ColumnType.DOUBLE),
        new ColumnDef("size", ColumnType.DOUBLE),
        new ColumnDef("side", ColumnType.VARCHAR));
  }
}
