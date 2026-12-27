package io.github.ghiloufibg.muninn.protocol;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/** Decodes client requests: arrays of bulk strings, or inline commands typed over telnet. */
public final class RequestDecoder {

  private final RespDecoder decoder;

  public RequestDecoder(final RespLimits limits) {
    this.decoder = new RespDecoder(flat(limits));
  }

  /** Must be called between requests. */
  public void useLimits(final RespLimits limits) {
    decoder.useLimits(flat(limits));
  }

  // Requests are flat, so nesting is refused as soon as it appears.
  private static RespLimits flat(final RespLimits limits) {
    return new RespLimits(
        limits.maxLineBytes(),
        limits.maxBulkBytes(),
        limits.maxArrayElements(),
        1,
        limits.maxFrameBytes());
  }

  public void feed(final byte[] source, final int offset, final int length) {
    decoder.feed(source, offset, length);
  }

  /** Returns the next command name and arguments. Empty requests are skipped, as in Redis. */
  public Optional<List<Bytes>> next() {
    while (true) {
      final Optional<List<Bytes>> request = isInline() ? readInline() : readArray();
      if (request.isEmpty() || !request.get().isEmpty()) {
        return request;
      }
    }
  }

  public long consumedBytes() {
    return decoder.consumedBytes();
  }

  public boolean isBetweenRequests() {
    return decoder.isBetweenValues();
  }

  private boolean isInline() {
    return decoder.isAtValueStart() && decoder.peek() >= 0 && decoder.peek() != '*';
  }

  private Optional<List<Bytes>> readInline() {
    final String line = decoder.readLine();
    if (line == null) {
      return Optional.empty();
    }
    decoder.finishValue();
    return Optional.of(
        Arrays.stream(line.trim().split("\\s+"))
            .filter(word -> !word.isEmpty())
            .map(word -> Bytes.wrap(word.getBytes(StandardCharsets.ISO_8859_1)))
            .toList());
  }

  private Optional<List<Bytes>> readArray() {
    return decoder.next().map(RequestDecoder::toArguments);
  }

  private static List<Bytes> toArguments(final Resp value) {
    return switch (value) {
      case Resp.ArrayReply array ->
          array.elements().stream().map(RequestDecoder::toArgument).toList();
      case Resp.NullReply _ -> List.of();
      default -> throw new MuninnProtocolException("expected an array of bulk strings");
    };
  }

  private static Bytes toArgument(final Resp element) {
    if (element instanceof Resp.BulkString bulk) {
      return bulk.value();
    }
    throw new MuninnProtocolException("expected '$' in request array");
  }
}
