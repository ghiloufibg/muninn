package io.github.ghiloufibg.muninn.core;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/** Redis glob: {@code *}, {@code ?}, {@code [a-c]}, {@code [^x]} and backslash escapes. */
public final class GlobPattern {

  private static final int BYTE_VALUES = 256;

  /** Matches one byte, or any run of bytes when {@code accepted} is null. */
  private record Token(BitSet accepted) {
    private static final Token ANY_RUN = new Token(null);

    private boolean isAnyRun() {
      return accepted == null;
    }
  }

  private final List<Token> tokens;

  private GlobPattern(final List<Token> tokens) {
    this.tokens = tokens;
  }

  public static GlobPattern compile(final Bytes pattern) {
    return new GlobPattern(new Compiler(pattern).compile());
  }

  /** On a mismatch only the latest star is retried, which bounds the work to O(text * pattern). */
  public boolean matches(final Bytes text) {
    int token = 0;
    int position = 0;
    int starToken = -1;
    int starPosition = 0;
    while (position < text.length()) {
      if (token < tokens.size() && tokens.get(token).isAnyRun()) {
        starToken = token++;
        starPosition = position;
      } else if (token < tokens.size()
          && tokens.get(token).accepted.get(Byte.toUnsignedInt(text.byteAt(position)))) {
        token++;
        position++;
      } else if (starToken >= 0) {
        token = starToken + 1;
        position = ++starPosition;
      } else {
        return false;
      }
    }
    while (token < tokens.size() && tokens.get(token).isAnyRun()) {
      token++;
    }
    return token == tokens.size();
  }

  private static final class Compiler {

    private final Bytes pattern;
    private int position;

    private Compiler(final Bytes pattern) {
      this.pattern = pattern;
    }

    private List<Token> compile() {
      final List<Token> tokens = new ArrayList<>();
      while (position < pattern.length()) {
        switch (pattern.byteAt(position)) {
          case '*' -> {
            position++;
            if (tokens.isEmpty() || !tokens.getLast().isAnyRun()) {
              tokens.add(Token.ANY_RUN);
            }
          }
          case '?' -> {
            position++;
            tokens.add(new Token(range(0, BYTE_VALUES - 1)));
          }
          case '[' -> {
            position++;
            tokens.add(new Token(readClass()));
          }
          default -> {
            final int literal = readLiteral();
            tokens.add(new Token(range(literal, literal)));
          }
        }
      }
      return List.copyOf(tokens);
    }

    // An unterminated class runs to the end of the pattern, as in Redis.
    private BitSet readClass() {
      final BitSet accepted = new BitSet(BYTE_VALUES);
      final boolean negated = position < pattern.length() && pattern.byteAt(position) == '^';
      if (negated) {
        position++;
      }
      while (position < pattern.length() && pattern.byteAt(position) != ']') {
        final int first = readLiteral();
        int last = first;
        if (position + 1 < pattern.length() && pattern.byteAt(position) == '-') {
          position++;
          last = readLiteral();
        }
        accepted.or(range(Math.min(first, last), Math.max(first, last)));
      }
      position++;
      if (negated) {
        accepted.flip(0, BYTE_VALUES);
      }
      return accepted;
    }

    private int readLiteral() {
      if (pattern.byteAt(position) == '\\' && position + 1 < pattern.length()) {
        position++;
      }
      return Byte.toUnsignedInt(pattern.byteAt(position++));
    }

    private static BitSet range(final int first, final int last) {
      final BitSet bits = new BitSet(BYTE_VALUES);
      bits.set(first, last + 1);
      return bits;
    }
  }
}
