package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.persistence.FsyncPolicy;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.EvictionPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Startup settings, named after their redis.conf counterparts where one exists. */
public record ServerConfig(
    String bind,
    int port,
    int databases,
    int maxBulkBytes,
    EncodingLimits encodingLimits,
    int offHeapMinimumLength,
    long maxMemory,
    EvictionPolicy evictionPolicy,
    Path snapshotPath,
    SavePoints savePoints,
    boolean appendOnly,
    Path appendOnlyPath,
    FsyncPolicy fsyncPolicy,
    long minimumRewriteSize,
    long maxPushBytes,
    int maxClients,
    String password,
    String notifiedEvents,
    Optional<Path> tlsKeystore,
    String tlsKeystorePassword,
    ReplicationConfig replication,
    Optional<FailoverConfig> failover,
    long slowLogMinimumMicros,
    int slowLogMaxEntries,
    Map<String, String> settings) {

  static final String SLOW_LOG_THRESHOLD = "slowlog-log-slower-than";
  static final String SLOW_LOG_SIZE = "slowlog-max-len";
  private static final String TLS_KEYSTORE_PASSWORD = "tls-keystore-password";

  private static final String PRIMARY_PASSWORD = "masterauth";

  private static final Map<String, String> DEFAULTS =
      Map.ofEntries(
          Map.entry("bind", "127.0.0.1"),
          Map.entry("port", "6379"),
          Map.entry("databases", "16"),
          Map.entry("proto-max-bulk-len", "536870912"),
          Map.entry("compact-max-entries", "128"),
          Map.entry("compact-max-value-bytes", "64"),
          Map.entry("intset-max-entries", "512"),
          Map.entry("off-heap-min-length", "0"),
          Map.entry("maxmemory", "0"),
          Map.entry("maxmemory-policy", "noeviction"),
          Map.entry("dir", "."),
          Map.entry("dbfilename", "dump.muninn"),
          Map.entry("save", "3600 1 300 100 60 10000"),
          Map.entry("pubsub-output-limit", "32mb"),
          Map.entry("maxclients", "10000"),
          Map.entry("requirepass", ""),
          Map.entry("notify-keyspace-events", ""),
          Map.entry("tls-keystore", ""),
          Map.entry(TLS_KEYSTORE_PASSWORD, ""),
          Map.entry("replicaof", ""),
          Map.entry(PRIMARY_PASSWORD, ""),
          Map.entry("tls-replication", "no"),
          Map.entry("tls-ca-cert-file", ""),
          Map.entry("repl-backlog-size", "1mb"),
          Map.entry("repl-timeout", "60"),
          Map.entry("replica-output-limit", "256mb"),
          Map.entry("failover-members", ""),
          Map.entry("failover-self", ""),
          Map.entry("failover-timeout", "5000"),
          Map.entry(SLOW_LOG_THRESHOLD, "10000"),
          Map.entry(SLOW_LOG_SIZE, "128"),
          Map.entry("appendonly", "no"),
          Map.entry("appendfilename", "appendonly.aof"),
          Map.entry("appendfsync", "everysec"),
          Map.entry("auto-aof-rewrite-min-size", "64mb"));

  private static final int MAX_SLOW_LOG_SIZE = 1_000_000;
  private static final long MAX_BACKLOG_BYTES = 1L << 30;
  private static final Pattern MEMORY_SIZE = Pattern.compile("(\\d{1,15})(|b|kb|mb|gb)");

  /** Takes alternating names and values. Anything not named keeps its default. */
  public static ServerConfig of(final String... namesAndValues) {
    final Map<String, String> settings = new HashMap<>();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      settings.put(namesAndValues[i], namesAndValues[i + 1]);
    }
    return from(settings);
  }

  public static ServerConfig from(final Map<String, String> overrides) {
    final Map<String, String> settings = new HashMap<>(DEFAULTS);
    overrides.forEach(
        (name, value) -> {
          if (settings.put(name, value) == null) {
            throw new MuninnCommandException("unknown setting '" + name + "'");
          }
        });
    return new ServerConfig(
        settings.get("bind"),
        integer(settings, "port", 0, 65_535),
        integer(settings, "databases", 1, 1_024),
        integer(settings, "proto-max-bulk-len", 1_024, 1 << 30),
        new EncodingLimits(
            integer(settings, "compact-max-entries", 0, 1 << 20),
            integer(settings, "compact-max-value-bytes", 0, 1 << 20),
            integer(settings, "intset-max-entries", 0, 1 << 20)),
        integer(settings, "off-heap-min-length", 0, 1 << 30),
        parseMemory(settings.get("maxmemory")),
        parsePolicy(settings.get("maxmemory-policy")),
        fileIn(settings, "dbfilename"),
        SavePoints.parse(settings.get("save")),
        yesOrNo(settings, "appendonly"),
        fileIn(settings, "appendfilename"),
        parseFsync(settings.get("appendfsync")),
        parseMemory(settings.get("auto-aof-rewrite-min-size")),
        parseMemory(settings.get("pubsub-output-limit")),
        integer(settings, "maxclients", 1, 1_000_000),
        settings.get("requirepass"),
        settings.get("notify-keyspace-events"),
        optional(settings, "tls-keystore").map(Path::of),
        settings.get(TLS_KEYSTORE_PASSWORD),
        replication(settings),
        failover(settings),
        parseSlowLogThreshold(settings.get(SLOW_LOG_THRESHOLD)),
        parseSlowLogSize(settings.get(SLOW_LOG_SIZE)),
        withoutSecrets(settings));
  }

  static long parseSlowLogThreshold(final String value) {
    return Numbers.parseLong(Bytes.of(value))
        .orElseThrow(
            () -> new MuninnCommandException("'" + SLOW_LOG_THRESHOLD + "' must be an integer"));
  }

  static int parseSlowLogSize(final String value) {
    final long size = Numbers.parseLong(Bytes.of(value)).orElse(-1);
    if (size < 0 || size > MAX_SLOW_LOG_SIZE) {
      throw new MuninnCommandException(
          "'" + SLOW_LOG_SIZE + "' must be between 0 and " + MAX_SLOW_LOG_SIZE);
    }
    return (int) size;
  }

  private static ReplicationConfig replication(final Map<String, String> settings) {
    final long backlogBytes = parseMemory(settings.get("repl-backlog-size"));
    if (backlogBytes < 1 || backlogBytes > MAX_BACKLOG_BYTES) {
      throw new MuninnCommandException("'repl-backlog-size' must be between 1 byte and 1gb");
    }
    return new ReplicationConfig(
        optional(settings, "replicaof").map(ServerConfig::parseAddress),
        settings.get(PRIMARY_PASSWORD),
        yesOrNo(settings, "tls-replication"),
        optional(settings, "tls-ca-cert-file").map(Path::of),
        (int) backlogBytes,
        Duration.ofSeconds(integer(settings, "repl-timeout", 1, 86_400)),
        parseMemory(settings.get("replica-output-limit")));
  }

  private static Optional<FailoverConfig> failover(final Map<String, String> settings) {
    final Optional<String> members = optional(settings, "failover-members");
    if (members.isEmpty()) {
      return Optional.empty();
    }
    if (!settings.get("replicaof").isEmpty()) {
      throw new MuninnCommandException("'replicaof' cannot be combined with 'failover-members'");
    }
    final Address self = parseMember(settings.get("failover-self"));
    // Servers on one machine may share a directory, but never a ballot.
    final Path ballot = directory(settings).resolve("failover-" + self.port() + ".muninn");
    return Optional.of(
        new FailoverConfig(
            self,
            Stream.of(members.get().split(" +")).map(ServerConfig::parseMember).toList(),
            Duration.ofMillis(integer(settings, "failover-timeout", 500, 600_000)),
            ballot));
  }

  private static Address parseMember(final String text) {
    return Address.parse(text)
        .orElseThrow(
            () ->
                new MuninnCommandException(
                    "'" + text + "' in the failover settings is not a host:port"));
  }

  private static Address parseAddress(final String text) {
    final String[] parts = text.split(" ");
    final long port = parts.length == 2 ? Numbers.parseLong(Bytes.of(parts[1])).orElse(0) : 0;
    if (port < 1 || port > 65_535) {
      throw new MuninnCommandException("'replicaof' must be a host and a port");
    }
    return new Address(parts[0], (int) port);
  }

  private static Optional<String> optional(final Map<String, String> settings, final String name) {
    return Optional.of(settings.get(name)).filter(value -> !value.isEmpty());
  }

  /** Clients can read these. The password they log in with is no secret to them. */
  private static Map<String, String> withoutSecrets(final Map<String, String> settings) {
    final Map<String, String> visible = new HashMap<>(settings);
    visible.remove(TLS_KEYSTORE_PASSWORD);
    visible.remove(PRIMARY_PASSWORD);
    return Map.copyOf(visible);
  }

  private static Path fileIn(final Map<String, String> settings, final String nameSetting) {
    final String name = settings.get(nameSetting);
    if (name.isBlank() || !Path.of(name).getFileName().toString().equals(name)) {
      throw new MuninnCommandException("'" + nameSetting + "' must be a plain file name");
    }
    return directory(settings).resolve(name);
  }

  private static Path directory(final Map<String, String> settings) {
    final Path directory = Path.of(settings.get("dir")).toAbsolutePath().normalize();
    if (!Files.isDirectory(directory)) {
      throw new MuninnCommandException("'dir' is not a directory: " + directory);
    }
    return directory;
  }

  private static boolean yesOrNo(final Map<String, String> settings, final String name) {
    return switch (settings.get(name).toLowerCase(Locale.ROOT)) {
      case "yes" -> true;
      case "no" -> false;
      default -> throw new MuninnCommandException("'" + name + "' must be yes or no");
    };
  }

  static FsyncPolicy parseFsync(final String text) {
    return FsyncPolicy.parse(text)
        .orElseThrow(
            () -> new MuninnCommandException("'appendfsync' must be always, everysec or no"));
  }

  static long parseMemory(final String text) {
    final Matcher matcher = MEMORY_SIZE.matcher(text.toLowerCase(Locale.ROOT));
    if (!matcher.matches()) {
      throw new MuninnCommandException("'" + text + "' is not a size such as 1048576 or 100mb");
    }
    final int shift =
        switch (matcher.group(2)) {
          case "kb" -> 10;
          case "mb" -> 20;
          case "gb" -> 30;
          default -> 0;
        };
    final long amount = Long.parseLong(matcher.group(1));
    if (amount > Long.MAX_VALUE >> shift) {
      throw new MuninnCommandException("'" + text + "' is too large");
    }
    return amount << shift;
  }

  static EvictionPolicy parsePolicy(final String text) {
    return EvictionPolicy.parse(text)
        .orElseThrow(() -> new MuninnCommandException("unknown eviction policy '" + text + "'"));
  }

  private static int integer(
      final Map<String, String> settings, final String name, final int minimum, final int maximum) {
    final long value = Numbers.parseLong(Bytes.of(settings.get(name))).orElse(Long.MIN_VALUE);
    if (value < minimum || value > maximum) {
      throw new MuninnCommandException(
          "'" + name + "' must be an integer between " + minimum + " and " + maximum);
    }
    return (int) value;
  }
}
