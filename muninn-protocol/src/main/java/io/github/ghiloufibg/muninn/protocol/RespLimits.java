package io.github.ghiloufibg.muninn.protocol;

/** Bounds on what a peer can make the decoder buffer. */
public record RespLimits(
    int maxLineBytes, int maxBulkBytes, int maxArrayElements, int maxDepth, long maxFrameBytes) {

  private static final int MEGABYTE = 1024 * 1024;

  public static final RespLimits DEFAULT = withMaxBulk(512 * MEGABYTE);

  /** Enough to log in, but not to exhaust memory. */
  public static final RespLimits UNAUTHENTICATED =
      new RespLimits(16 * 1024, 16 * 1024, 10, 1, 64 * 1024);

  public static RespLimits withMaxBulk(final int maxBulkBytes) {
    return new RespLimits(64 * 1024, maxBulkBytes, MEGABYTE, 8, 2L * maxBulkBytes);
  }
}
