package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.function.Consumer;

sealed interface Sequence permits ListPack, QuickList {

  int size();

  Bytes get(int index);

  void insert(int index, Bytes value);

  void set(int index, Bytes value);

  Bytes remove(int index);

  /** Visits indexes from {@code from} (inclusive) to {@code to} (exclusive). */
  void forEach(int from, int to, Consumer<Bytes> action);

  long sizeInBytes();
}
