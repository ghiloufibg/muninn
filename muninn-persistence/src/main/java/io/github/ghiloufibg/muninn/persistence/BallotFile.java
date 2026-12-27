package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

/** Remembers how a member of a failover group voted and how recent its data was. */
public final class BallotFile {

  private static final String HEADER = "muninn-ballot-1";
  private static final String NOBODY = "-";
  private static final int FIELDS = 5;

  /**
   * @param term the latest term this member knows of
   * @param votedFor whom it voted for in that term
   * @param dataTerm the term of the primary its data came from
   * @param fromPrimary whether it was that primary itself
   */
  public record Content(long term, Optional<String> votedFor, long dataTerm, boolean fromPrimary) {

    public static final Content NONE = new Content(0, Optional.empty(), 0, false);
  }

  private final Path path;

  public BallotFile(final Path path) {
    this.path = path;
  }

  public Content read() {
    if (!Files.exists(path)) {
      return Content.NONE;
    }
    try {
      final String[] fields = Files.readString(path).strip().split(" ");
      if (fields.length != FIELDS || !fields[0].equals(HEADER)) {
        throw damaged();
      }
      return new Content(
          number(fields[1]),
          Optional.of(fields[2]).filter(name -> !name.equals(NOBODY)),
          number(fields[3]),
          number(fields[4]) == 1);
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not read " + path, failure);
    }
  }

  /** Returns once the content is safely on disk. */
  public void write(final Content content) {
    final String line =
        String.join(
            " ",
            HEADER,
            Long.toString(content.term()),
            content.votedFor().orElse(NOBODY),
            Long.toString(content.dataTerm()),
            content.fromPrimary() ? "1" : "0");
    final Path temporary = AtomicFile.temporaryFor(path);
    try {
      try (FileChannel channel =
          FileChannel.open(
              temporary,
              StandardOpenOption.CREATE,
              StandardOpenOption.TRUNCATE_EXISTING,
              StandardOpenOption.WRITE)) {
        AtomicFile.writeFully(
            channel, ByteBuffer.wrap((line + "\n").getBytes(StandardCharsets.UTF_8)));
        channel.force(true);
      }
      AtomicFile.replace(temporary, path);
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not write " + path, failure);
    }
  }

  private long number(final String field) {
    return Numbers.parseLong(Bytes.of(field)).orElseThrow(this::damaged);
  }

  private MuninnPersistenceException damaged() {
    return new MuninnPersistenceException(path + " is damaged");
  }
}
