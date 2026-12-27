package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.persistence.BallotFile;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.DataPosition;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.MemberMessage;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;

/**
 * Turns the outcome of elections into this server's role, and keeps track of how recent its data
 * is. Confined to the execution thread.
 */
final class Failover implements Election.Host {

  /** What the election changes on this server. */
  interface Role {

    boolean hasData();

    /** The position in this server's own history. */
    long feedOffset();

    /** The position in the history of the primary that is being followed. */
    long linkOffset();

    void becomePrimary();

    void follow(Address primary);

    void awaitPrimary();
  }

  /** A connection to another member. Sending never blocks. */
  interface Link {
    void send(Envelope envelope);

    void close();
  }

  /** The answer may arrive on any thread. */
  record Envelope(String[] command, Consumer<Election.Answer> onAnswer) {}

  @FunctionalInterface
  interface LinkFactory {
    Link open(Address member);
  }

  private final FailoverConfig config;
  private final String group;
  private final Role role;
  private final BallotFile file;
  private final Consumer<Runnable> executionThread;
  private final LongSupplier nanoTime;
  private final Map<Address, Link> links = new HashMap<>();
  private final Election election;
  private BallotFile.Content stored;
  private DataPosition held;
  // Zero while not leading, or while not in sync with a primary.
  private long leadingTerm;
  private long followedTerm;

  Failover(
      final FailoverConfig config,
      final Role role,
      final LinkFactory factory,
      final Consumer<Runnable> executionThread,
      final RandomGenerator random,
      final LongSupplier nanoTime) {
    this.config = config;
    this.group = config.group();
    this.role = role;
    this.executionThread = executionThread;
    this.nanoTime = nanoTime;
    this.file = new BallotFile(config.ballot());
    this.stored = file.read();
    this.held =
        new DataPosition(
            stored.dataTerm(),
            role.hasData() ? DataPosition.UNKNOWN : DataPosition.EMPTY,
            stored.fromPrimary());
    this.election =
        new Election(
            config.self(),
            config.others(),
            config.timeout(),
            random,
            this,
            new Election.Ballot(stored.term(), stored.votedFor().flatMap(Address::parse)),
            nanoTime.getAsLong());
    config.others().forEach(member -> links.put(member, factory.open(member)));
    role.awaitPrimary();
  }

  boolean isLeading() {
    return election.isLeading();
  }

  boolean mayWrite() {
    return election.mayWrite(nanoTime.getAsLong());
  }

  void tick() {
    election.tick(nanoTime.getAsLong());
  }

  Resp receive(final MemberMessage message) {
    if (!message.group().equals(group)) {
      throw new MuninnCommandException(
          "the failover settings differ between " + message.sender() + " and " + config.self());
    }
    if (!links.containsKey(message.sender())) {
      throw new MuninnCommandException("two members claim to be " + message.sender());
    }
    final Election.Answer answer =
        election.receive(
            message.sender(),
            message.kind(),
            message.term(),
            message.position(),
            nanoTime.getAsLong());
    return new Resp.SimpleString(
        answer.term()
            + " "
            + (answer.granted() ? 1 : 0)
            + " "
            + String.join(" ", fields(answer.position())));
  }

  /** Called once the data and the stream of changes both come from the current primary. */
  void inSyncWith(final Address primary) {
    if (election.leader().filter(primary::equals).isPresent()) {
      followedTerm = election.term();
      store(new BallotFile.Content(stored.term(), stored.votedFor(), followedTerm, false));
    }
  }

  /** Called when copying from the primary failed halfway, which leaves nothing. */
  void lostData() {
    followedTerm = 0;
    held = new DataPosition(0, DataPosition.EMPTY, false);
  }

  @Override
  public DataPosition position() {
    if (leadingTerm > 0) {
      return new DataPosition(leadingTerm, role.feedOffset(), true);
    }
    return followedTerm > 0 ? new DataPosition(followedTerm, role.linkOffset(), false) : held;
  }

  @Override
  public void save(final Election.Ballot ballot) {
    store(
        new BallotFile.Content(
            ballot.term(),
            ballot.votedFor().map(Address::toString),
            stored.dataTerm(),
            stored.fromPrimary()));
  }

  @Override
  public void send(final Address member, final Election.Message message) {
    final String[] position = fields(position());
    links
        .get(member)
        .send(
            new Envelope(
                new String[] {
                  "REPLMEMBER",
                  group,
                  config.self().toString(),
                  message.kind().name(),
                  Long.toString(message.term()),
                  position[0],
                  position[1],
                  position[2]
                },
                answer ->
                    executionThread.accept(
                        () -> election.answered(member, message, answer, nanoTime.getAsLong()))));
  }

  @Override
  public void lead(final long term) {
    store(new BallotFile.Content(stored.term(), stored.votedFor(), term, true));
    leadingTerm = term;
    followedTerm = 0;
    role.becomePrimary();
  }

  @Override
  public void stepDown() {
    held = position();
    leadingTerm = 0;
    role.awaitPrimary();
  }

  @Override
  public void follow(final Address leader) {
    held = position();
    followedTerm = 0;
    role.follow(leader);
  }

  void close() {
    links.values().forEach(Link::close);
  }

  Map<String, Object> describe() {
    final Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("failover_members", config.members().size());
    fields.put("failover_self", config.self());
    fields.put("failover_term", election.term());
    fields.put("failover_primary", election.leader().map(Address::toString).orElse(""));
    fields.put("failover_accepts_writes", mayWrite() ? 1 : 0);
    return fields;
  }

  private void store(final BallotFile.Content content) {
    if (!content.equals(stored)) {
      file.write(content);
      stored = content;
    }
  }

  private static String[] fields(final DataPosition position) {
    return new String[] {
      Long.toString(position.term()),
      Long.toString(position.offset()),
      position.fromPrimary() ? "1" : "0"
    };
  }
}
