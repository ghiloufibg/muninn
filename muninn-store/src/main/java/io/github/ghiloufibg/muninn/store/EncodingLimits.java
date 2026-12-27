package io.github.ghiloufibg.muninn.store;

/** Collections stay compact until they exceed any of these limits, then convert for good. */
public record EncodingLimits(
    int maxCompactEntries, int maxCompactValueBytes, int maxIntSetEntries) {

  public static final EncodingLimits DEFAULT = new EncodingLimits(128, 64, 512);

  boolean fitsCompact(final int entries, final int valueBytes) {
    return entries <= maxCompactEntries && valueBytes <= maxCompactValueBytes;
  }
}
