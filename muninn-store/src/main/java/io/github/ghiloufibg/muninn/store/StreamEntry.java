package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.StreamId;
import java.util.List;

/** An entry of a stream. Its fields alternate between names and values. */
public record StreamEntry(StreamId id, List<Bytes> fields) {}
