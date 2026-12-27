package io.github.ghiloufibg.muninn.protocol;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;

/** Protocol values. Those that RESP2 does not have degrade to their closest equivalent. */
public sealed interface Resp {

  Resp OK = new SimpleString("OK");

  record SimpleString(String value) implements Resp {}

  record ErrorReply(String message) implements Resp {}

  record IntegerReply(long value) implements Resp {}

  record BulkString(Bytes value) implements Resp {}

  record ArrayReply(List<Resp> elements) implements Resp {}

  /** Keys at even positions, each followed by its value. */
  record MapReply(List<Resp> keysAndValues) implements Resp {}

  /** Alternates keys and values. A map in RESP3, and an array of pairs in RESP2. */
  record KeyedReply(List<Resp> keysAndValues) implements Resp {}

  record SetReply(List<Resp> members) implements Resp {}

  /** Members and scores in turn, which RESP3 groups in arrays of two. */
  record PairsReply(List<Resp> elements) implements Resp {}

  /** A string in RESP2. */
  record DoubleReply(double value) implements Resp {}

  /** Text meant for people rather than programs. A plain string in RESP2. */
  record TextReply(Bytes value) implements Resp {}

  /** A message that does not answer a request. An array in RESP2. */
  record PushMessage(List<Resp> elements) implements Resp {}

  /** RESP2 distinguishes a missing string from a missing array, but RESP3 does not. */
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

  static Resp push(final Resp... elements) {
    return new PushMessage(List.of(elements));
  }

  static Resp error(final String code, final String message) {
    return new ErrorReply(code + " " + message);
  }
}
