package io.github.ghiloufibg.muninn.protocol;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;

/** Protocol values. Maps and sets degrade to arrays when encoded as RESP2. */
public sealed interface Resp {

  Resp OK = new SimpleString("OK");

  record SimpleString(String value) implements Resp {}

  record ErrorReply(String message) implements Resp {}

  record IntegerReply(long value) implements Resp {}

  record BulkString(Bytes value) implements Resp {}

  record ArrayReply(List<Resp> elements) implements Resp {}

  /** Keys at even positions, each followed by its value. */
  record MapReply(List<Resp> keysAndValues) implements Resp {}

  record SetReply(List<Resp> members) implements Resp {}

  /** RESP2 distinguishes a missing string from a missing array. */
  enum NullReply implements Resp {
    BULK,
    ARRAY
  }

  static Resp integer(final long value) {
    return new IntegerReply(value);
  }

  static Resp integer(final boolean value) {
    return new IntegerReply(value ? 1 : 0);
  }

  /** A null value becomes a null reply. */
  static Resp bulk(final Bytes value) {
    return value == null ? NullReply.BULK : new BulkString(value);
  }

  static Resp bulk(final String value) {
    return new BulkString(Bytes.of(value));
  }

  static Resp array(final Resp... elements) {
    return new ArrayReply(List.of(elements));
  }

  static Resp bulkArray(final List<Bytes> values) {
    return new ArrayReply(values.stream().map(Resp::bulk).toList());
  }

  static Resp error(final String code, final String message) {
    return new ErrorReply(code + " " + message);
  }
}
