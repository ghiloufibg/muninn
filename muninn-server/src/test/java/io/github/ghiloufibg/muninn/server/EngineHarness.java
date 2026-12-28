package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.persistence.ChunkedBuffer;
import io.github.ghiloufibg.muninn.persistence.ReplicationPosition;
import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.CommandParser;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** An engine without threads or sockets, with a fake clock and a recorded mutation log. */
final class EngineHarness {

  private final CommandParser parser = new CommandParser();
  private final List<String> log = new ArrayList<>();
  private long now = 1_000;
  private int lastPort = 50_000;
  private boolean writable = true;
  private boolean clockAdvancesWhenRead;
  private final Keyspace keyspace =
      new Keyspace(2, EncodingLimits.DEFAULT, this::readClock, new Random(1));
  private final CommandEngine engine =
      new CommandEngine(
          keyspace,
          ServerConfig.of(),
          new SnapshotManager(
              keyspace,
              new SnapshotFile(Path.of("unused")),
              SavePoints.parse(""),
              Runnable::run,
              Runnable::run),
          new RecordingLog(),
          Optional.empty(),
          new NoLinks(),
          () -> readClock().toEpochMilli() * 1_000_000);

  static final class NoLinks implements CommandEngine.Links {

    @Override
    public Replication.PrimaryLink openToPrimary(
        final Address primary, final Replication replication) {
      throw new UnsupportedOperationException("no network here");
    }

    @Override
    public Failover.Link openToMember(final Address member) {
      throw new UnsupportedOperationException("no network here");
    }

    @Override
    public void onExecutionThread(final Runnable task) {
      task.run();
    }
  }

  Client connect() {
    final Client client = new Client();
    engine.connect(client.session);
    return client;
  }

  Keyspace keyspace() {
    return keyspace;
  }

  CommandEngine engine() {
    return engine;
  }

  List<String> log() {
    return log;
  }

  void advanceMillis(final long millis) {
    now += millis;
    engine.releaseTimedOut();
    engine.endBatch();
  }

  /** Mimics time passing while a command runs. */
  void advanceClockWhenRead() {
    clockAdvancesWhenRead = true;
  }

  private Instant readClock() {
    return Instant.ofEpochMilli(clockAdvancesWhenRead ? now++ : now);
  }

  void refuseLogWrites() {
    writable = false;
  }

  final class Client implements ReplyChannel {

    private final List<Resp> replies = new ArrayList<>();
    private final List<Resp> pushed = new ArrayList<>();
    private final String address = "127.0.0.1:" + ++lastPort;
    private final Session session = new Session(this, address, "127.0.0.1:6379");
    private int skipped;
    private boolean closed;

    /** Returns the newest reply, which is an older command's if this one is still blocked. */
    Resp run(final String command) {
      final List<Bytes> arguments = Stream.of(command.split(" ")).map(Bytes::of).toList();
      engine.handle(session, new CommandEngine.Request(parser.parse(arguments), arguments));
      engine.endBatch();
      return replies.isEmpty() ? null : replies.getLast();
    }

    void disconnect() {
      engine.disconnect(session);
      engine.endBatch();
    }

    String address() {
      return address;
    }

    /** How many requests were left without a reply on purpose. */
    int skipped() {
      return skipped;
    }

    boolean isClosed() {
      return closed;
    }

    List<Resp> replies() {
      return replies;
    }

    List<Resp> pushed() {
      return pushed;
    }

    @Override
    public void reply(final Resp reply) {
      replies.add(reply);
    }

    @Override
    public void push(final Resp message) {
      pushed.add(message);
    }

    @Override
    public void useProtocol(final ProtocolVersion version) {}

    @Override
    public void skipReply() {
      skipped++;
    }

    @Override
    public void stream(final byte[] commands) {}

    @Override
    public void sendSnapshot(final ChunkedBuffer snapshot) {}

    @Override
    public void closeNow() {
      closed = true;
    }

    @Override
    public void closeAfterReplies() {
      closed = true;
    }
  }

  private final class RecordingLog implements MutationLog {

    @Override
    public void append(final int database, final List<Bytes> command) {
      log.add(
          database + " " + command.stream().map(Bytes::toString).collect(Collectors.joining(" ")));
    }

    @Override
    public void recordPositionsFrom(final Supplier<Optional<ReplicationPosition>> position) {}

    @Override
    public void flush() {}

    @Override
    public void tick() {}

    @Override
    public boolean isWritable() {
      return writable;
    }

    @Override
    public void rewrite() {}

    @Override
    public void startOver() {}

    @Override
    public Map<String, Object> describe() {
      return Map.of();
    }

    @Override
    public void close() {}
  }
}
