package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.GlobPattern;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.SubscriptionCommand;
import io.github.ghiloufibg.muninn.protocol.command.SubscriptionCommand.Kind;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** Who listens to which channels. Confined to the execution thread. */
final class PubSub {

  private static final Resp MESSAGE = Resp.bulk("message");
  private static final Resp PATTERN_MESSAGE = Resp.bulk("pmessage");

  private final Map<Kind, Map<Bytes, Set<Session>>> subscribers = new EnumMap<>(Kind.class);
  private final Map<Bytes, GlobPattern> patterns = new HashMap<>();
  private final BiConsumer<Session, Resp> sender;

  PubSub(final BiConsumer<Session, Resp> sender) {
    this.sender = sender;
    for (final Kind kind : Kind.values()) {
      subscribers.put(kind, new HashMap<>());
    }
  }

  /** Returns one confirmation per name. */
  List<Resp> execute(final Session session, final SubscriptionCommand command) {
    return switch (command) {
      case SubscriptionCommand.Subscribe subscribe ->
          subscribe.names().stream()
              .map(name -> subscribe(session, subscribe.kind(), name))
              .toList();
      case SubscriptionCommand.Unsubscribe unsubscribe -> unsubscribe(session, unsubscribe);
    };
  }

  /** Returns how many deliveries were made. A client can receive a message more than once. */
  int publish(final Bytes channel, final Bytes payload) {
    int receivers = 0;
    final Set<Session> direct = subscribers.get(Kind.CHANNEL).getOrDefault(channel, Set.of());
    if (!direct.isEmpty()) {
      final Resp message = Resp.push(MESSAGE, Resp.bulk(channel), Resp.bulk(payload));
      direct.forEach(session -> sender.accept(session, message));
      receivers += direct.size();
    }
    for (final Map.Entry<Bytes, Set<Session>> entry : subscribers.get(Kind.PATTERN).entrySet()) {
      final Bytes pattern = entry.getKey();
      if (patterns.get(pattern).matches(channel)) {
        final Resp message =
            Resp.push(PATTERN_MESSAGE, Resp.bulk(pattern), Resp.bulk(channel), Resp.bulk(payload));
        entry.getValue().forEach(session -> sender.accept(session, message));
        receivers += entry.getValue().size();
      }
    }
    return receivers;
  }

  void removeAll(final Session session) {
    for (final Kind kind : Kind.values()) {
      List.copyOf(session.subscriptions(kind)).forEach(name -> remove(session, kind, name));
    }
  }

  int count(final Kind kind) {
    return subscribers.get(kind).size();
  }

  private Resp subscribe(final Session session, final Kind kind, final Bytes name) {
    session.subscriptions(kind).add(name);
    subscribers.get(kind).computeIfAbsent(name, _ -> new LinkedHashSet<>()).add(session);
    if (kind == Kind.PATTERN) {
      patterns.computeIfAbsent(name, GlobPattern::compile);
    }
    return confirmation(kind == Kind.CHANNEL ? "subscribe" : "psubscribe", session, name);
  }

  private List<Resp> unsubscribe(
      final Session session, final SubscriptionCommand.Unsubscribe command) {
    final Kind kind = command.kind();
    final String event = kind == Kind.CHANNEL ? "unsubscribe" : "punsubscribe";
    final List<Bytes> names =
        command.names().isEmpty() ? List.copyOf(session.subscriptions(kind)) : command.names();
    if (names.isEmpty()) {
      return List.of(confirmation(event, session, null));
    }
    final List<Resp> confirmations = new ArrayList<>(names.size());
    for (final Bytes name : names) {
      remove(session, kind, name);
      confirmations.add(confirmation(event, session, name));
    }
    return confirmations;
  }

  private void remove(final Session session, final Kind kind, final Bytes name) {
    if (!session.subscriptions(kind).remove(name)) {
      return;
    }
    final Set<Session> remaining = subscribers.get(kind).get(name);
    remaining.remove(session);
    if (remaining.isEmpty()) {
      subscribers.get(kind).remove(name);
      if (kind == Kind.PATTERN) {
        patterns.remove(name);
      }
    }
  }

  private static Resp confirmation(final String event, final Session session, final Bytes name) {
    return Resp.push(
        Resp.bulk(event),
        name == null ? Resp.NullReply.BULK : Resp.bulk(name),
        Resp.integer(session.subscriptionCount()));
  }
}
