package it.comune.trieste.ouf.semantic.application;

/** The CSV contract. An installation applies its own limits, never above these. A count from another module follows the contract. */
record RowModelLimits(int rows, int columns, int cells, int pageRows) {
  static final RowModelLimits CONTRACT = new RowModelLimits(1_000_000, 512, 2_000_000, 8192);

  RowModelLimits {
    if (rows < 1 || rows > 1_000_000 || columns < 1 || columns > 512 || cells < 1 || cells > 2_000_000
        || pageRows < 1 || pageRows > 32768) throw new IllegalArgumentException("CSV_LIMITS");
  }

  void check(long count, int width) {
    checkWidth(width);
    if (count < 0 || count > rows || count * width > cells) throw new RowModelRemote.TooLarge();
  }

  void checkWidth(int width) {
    if (width < 1 || width > columns) throw new RowModelRemote.TooLarge();
  }
}
