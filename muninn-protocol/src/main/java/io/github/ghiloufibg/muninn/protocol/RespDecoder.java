package io.github.ghiloufibg.muninn.protocol;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

/**
 * Incremental decoder for RESP2 and the RESP3 types that Redis replies with. Bytes arrive in
 * arbitrary chunks through {@link #feed}; {@link #next} returns a value once one is complete.
 * Progress on a partial frame is kept, so no byte is parsed twice however finely the input is
 * split.
 */
public final class RespDecoder {

  private static final int INITIAL_CAPACITY = 1024;
  private static final int NONE = -1;
  private static final int CRLF_LENGTH = 2;
  private static final int TEXT_FORMAT_LENGTH = "txt:".length();

  private static final class PartialArray {
    private final char type;
    private final int expected;
    private final List<Resp> elements = new ArrayList<>();

    private PartialArray(final char type, final int expected) {
      this.type = type;
      this.expected = expected;
    }

    private Resp complete() {
      final List<Resp> values = List.copyOf(elements);
      return switch (type) {
        case '%' -> new Resp.MapReply(values);
        case '~' -> new Resp.SetReply(values);
        case '>' -> new Resp.PushMessage(values);
        default -> new Resp.ArrayReply(values);
      };
    }
  }

  private RespLimits limits;
  private final Deque<PartialArray> openArrays = new ArrayDeque<>();

  private byte[] buffer = new byte[INITIAL_CAPACITY];
  private int start;
  private int end;
  private int scanned;
  private int pendingBulkLength = NONE;
  private boolean pendingBulkIsText;
  private long frameBytes;
  private long consumedBytes;

  public RespDecoder(final RespLimits limits) {
    this.limits = limits;
  }

  /** Applies from the next value on, so it must not be called while one is partly read. */
  void useLimits(final RespLimits newLimits) {
    limits = newLimits;
  }

  public void feed(final byte[] source, final int offset, final int length) {
    makeRoom(length);
    System.arraycopy(source, offset, buffer, end, length);
    end += length;
  }

  public Optional<Resp> next() {
    while (true) {
      final Resp value = readValue();
      if (value == null) {
        return Optional.empty();
      }
      final Resp completed = attach(value);
      if (completed != null) {
        finishValue();
        return Optional.of(completed);
      }
    }
  }

  void finishValue() {
    frameBytes = 0;
  }

  /** Total bytes parsed so far, which is the end of the last value whenever none is partial. */
  public long consumedBytes() {
    return consumedBytes;
  }

  public boolean isBetweenValues() {
    return start == end && openArrays.isEmpty() && pendingBulkLength == NONE;
  }

  boolean isAtValueStart() {
    return openArrays.isEmpty() && pendingBulkLength == NONE;
  }

  /** First unread byte, or -1 if there is none. */
  int peek() {
    return start == end ? NONE : Byte.toUnsignedInt(buffer[start]);
  }

  /** Adds a value to the innermost open array, closing every array this completes. */
  private Resp attach(final Resp value) {
    Resp current = value;
    while (!openArrays.isEmpty()) {
      final PartialArray innermost = openArrays.peek();
      innermost.elements.add(current);
      if (innermost.elements.size() < innermost.expected) {
        return null;
      }
      openArrays.pop();
      current = innermost.complete();
    }
    return current;
  }

  private Resp readValue() {
    while (true) {
      if (pendingBulkLength != NONE) {
        return readBulkBody();
      }
      final String line = readLine();
      if (line == null) {
        return null;
      }
      if (line.isEmpty()) {
        throw new MuninnProtocolException("unexpected empty line");
      }
      final String body = line.substring(1);
      switch (line.charAt(0)) {
        case '+' -> {
          return new Resp.SimpleString(body);
        }
        case '-' -> {
          return new Resp.ErrorReply(body);
        }
        case ':' -> {
          return new Resp.IntegerReply(parseInteger(body));
        }
        case ',' -> {
          return new Resp.DoubleReply(parseDouble(body));
        }
        case '_' -> {
          return Resp.NullReply.BULK;
        }
        case '$', '=' -> {
          pendingBulkIsText = line.charAt(0) == '=';
          final int length = parseLength(body, limits.maxBulkBytes(), "bulk");
          if (length == NONE) {
            return Resp.NullReply.BULK;
          }
          checkFrameSize(length);
          pendingBulkLength = length;
        }
        case '*', '%', '~', '>' -> {
          final char type = line.charAt(0);
          final int announced = parseLength(body, limits.maxArrayElements(), "multibulk");
          final int length = type == '%' ? Math.multiplyExact(announced, 2) : announced;
          if (announced == NONE) {
            return Resp.NullReply.ARRAY;
          }
          if (length == 0) {
            return new PartialArray(type, 0).complete();
          }
          if (openArrays.size() == limits.maxDepth()) {
            throw new MuninnProtocolException("arrays nested too deeply");
          }
          openArrays.push(new PartialArray(type, length));
        }
        default ->
            throw new MuninnProtocolException(
                "unexpected type byte 0x" + Integer.toHexString(line.charAt(0)));
      }
    }
  }

  private Resp readBulkBody() {
    if (end - start < (long) pendingBulkLength + CRLF_LENGTH) {
      return null;
    }
    final int bodyEnd = start + pendingBulkLength;
    if (buffer[bodyEnd] != '\r' || buffer[bodyEnd + 1] != '\n') {
      throw new MuninnProtocolException("bulk string is not terminated by CRLF");
    }
    final Bytes body = Bytes.wrap(Arrays.copyOfRange(buffer, start, bodyEnd));
    consume(pendingBulkLength + CRLF_LENGTH);
    pendingBulkLength = NONE;
    if (pendingBulkIsText) {
      if (body.length() < TEXT_FORMAT_LENGTH) {
        throw new MuninnProtocolException("text without a format");
      }
      return new Resp.TextReply(body.slice(TEXT_FORMAT_LENGTH, body.length()));
    }
    return new Resp.BulkString(body);
  }

  /** Reads up to CRLF or a bare LF, resuming the search where the previous attempt stopped. */
  String readLine() {
    int position = start + scanned;
    while (position < end && buffer[position] != '\n') {
      position++;
    }
    scanned = position - start;
    if (scanned > limits.maxLineBytes()) {
      throw new MuninnProtocolException("too big line");
    }
    if (position == end) {
      return null;
    }
    final int lineEnd = position > start && buffer[position - 1] == '\r' ? position - 1 : position;
    final String line = new String(buffer, start, lineEnd - start, StandardCharsets.ISO_8859_1);
    consume(scanned + 1);
    return line;
  }

  private void consume(final int length) {
    checkFrameSize(length);
    frameBytes += length;
    consumedBytes += length;
    start += length;
    scanned = 0;
  }

  private void checkFrameSize(final int additional) {
    if (frameBytes + additional > limits.maxFrameBytes()) {
      throw new MuninnProtocolException("frame exceeds the maximum size");
    }
  }

  private void makeRoom(final int length) {
    if (end + length <= buffer.length) {
      return;
    }
    final int unread = end - start;
    final int needed = Math.addExact(unread, length);
    // The array only grows as bytes arrive, never on the strength of an announced length.
    final boolean oversized = buffer.length > INITIAL_CAPACITY && needed < buffer.length / 4;
    final byte[] destination;
    if (needed > buffer.length || oversized) {
      destination =
          new byte[Math.max(INITIAL_CAPACITY, (int) Math.min(needed * 2L, Integer.MAX_VALUE - 8))];
    } else {
      destination = buffer;
    }
    System.arraycopy(buffer, start, destination, 0, unread);
    buffer = destination;
    start = 0;
    end = unread;
  }

  private static long parseInteger(final String text) {
    return Numbers.parseLong(Bytes.of(text))
        .orElseThrow(() -> new MuninnProtocolException("invalid integer"));
  }

  private static double parseDouble(final String text) {
    return Numbers.parseDouble(Bytes.of(text))
        .orElseThrow(() -> new MuninnProtocolException("invalid double"));
  }

  private static int parseLength(final String text, final int maximum, final String kind) {
    final long length =
        Numbers.parseLong(Bytes.of(text))
            .orElseThrow(() -> new MuninnProtocolException("invalid " + kind + " length"));
    if (length < NONE || length > maximum) {
      throw new MuninnProtocolException("invalid " + kind + " length");
    }
    return (int) length;
  }
}
