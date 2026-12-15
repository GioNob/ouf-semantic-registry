package it.comune.trieste.ouf.semantic.application;

/** Installation limits may only narrow the negotiated CSV contract. */
record RowModelLimits(int rows, int columns, int cells, int pageRows) {
  static final RowModelLimits CONTRACT = new RowModelLimits(10_000, 512, 2_000_000, 512);

  RowModelLimits {
    if (rows < 1 || rows > 10_000 || columns < 1 || columns > 512 || cells < 1 || cells > 2_000_000
        || pageRows < 1 || pageRows > 512) throw new IllegalArgumentException("CSV_LIMITS");
  }

  void check(long count, int width) {
    if (count < 0 || count > rows || width < 1 || width > columns || count * width > cells) throw new RowModelRemote.TooLarge();
  }
}
