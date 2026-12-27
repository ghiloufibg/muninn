# Muninn

Redis-style in-memory store in Java 25. See `README.md` for modules, setup and roadmap.

## Commands

- `mvn verify`: format check, Checkstyle, build and tests
- `mvn fmt:format`: apply Google Java Format
- `.githooks/commit-msg-test.sh`: test the commit message hook

## Commits

- Never mention an AI assistant, including in trailers such as `Co-Authored-By`.
- Conventional Commits, at most 3 lines in total. Never bypass hooks with `--no-verify`.

## Design rules

- Only the execution thread touches the keyspace. It must never block on a client.
- `RedisValue` and its implementations live in `muninn-store`: a sealed type and its permitted
  subtypes cannot span Maven modules.
- Scoped values do not cross the queue to the execution thread. Pass a `Session` explicitly.
- Inject clocks and random sources so that tests are deterministic.
- No Netty, Lettuce, Jedis or Lombok.

## Code conventions

- `final` on variables, fields and parameters. Prefer records and unmodifiable collections.
- `camelCase` methods, except `@Test` methods, which are `snake_case`.
- Clear names over comments. Comment only non-obvious logic.
- Unchecked exceptions only, using the `Muninn*Exception` types in `muninn-core`.
- Test error paths as well as happy paths, and split protocol frames across reads.
- No per-command logging above `TRACE`.
- No generated reports or extra Markdown files. Use the gitignored `claudedocs/` for scratch notes.
