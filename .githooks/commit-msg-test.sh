#!/bin/sh
hook="$(dirname "$0")/commit-msg"
file=$(mktemp)
trap 'rm -f "$file"' EXIT
failures=0

expect() {
  printf '%b' "$2" > "$file"
  if "$hook" "$file" 2> /dev/null; then actual=accept; else actual=reject; fi
  [ "$actual" = "$1" ] && return
  echo "expected $1 but got $actual: $2" >&2
  failures=$((failures + 1))
}

expect accept 'feat: add skip list\n'
expect accept 'fix(store)!: keep expiry on rename\n\nCloses #12\n'
expect accept 'docs: add CLAUDE.md\n'
expect accept 'fix: await email retry in main loop\n'
expect accept 'feat: add codec\n\n# Changes to be committed by Claude\n'
expect accept "Merge branch 'feature/codec'\n"

expect reject 'docs: generated with Claude\n'
expect reject 'docs: update CLAUDE.md with claude\n'
expect reject 'feat: add codec\n\nCo-Authored-By: Claude <noreply@anthropic.com>\n'
expect reject 'feat: add ChatGPT codec\n'
expect reject 'feat: copilot suggestions\n'
expect reject 'chore: apply AI suggestions\n'
expect reject "Merge branch 'claude/codec'\n"
expect reject 'add codec\n'
expect reject 'feature: add codec\n'
expect reject 'feat: one\n\ntwo\nthree\n'
expect reject 'feat: this subject keeps going well past the limit of seventy-two characters\n'
expect reject ''

[ "$failures" -eq 0 ] && echo "commit-msg: all cases passed"
exit "$failures"
