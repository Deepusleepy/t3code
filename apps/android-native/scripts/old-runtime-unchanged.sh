#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
base=a71f7b2360
core=core/src/commonMain/kotlin/dev/deepu/fast/core
app=app/src

frozen_core="
$core/DefaultFastClient.kt
$core/FastClient.kt
$core/commands
$core/store
$core/sync
$core/model
$core/feed
$core/markdown/StableHash.kt
$core/net/RpcSession.kt
$core/Ids.kt
$core/IoDispatcher.kt
core/src/jvmMain/kotlin/dev/deepu/fast/core/IoDispatcher.jvm.kt
core/src/iosMain/kotlin/dev/deepu/fast/core/IoDispatcher.ios.kt
$core/net/WireJson.kt
$core/net/RpcFrames.kt
$core/net/Transport.kt
core/src/jvmMain/kotlin/dev/deepu/fast/core/net/OkHttpTransport.kt
$core/auth/Credentials.kt
$core/auth/Pairing.kt
$core/auth/PairingLink.kt
$core/markdown/InlineParser.kt
$core/markdown/CodeHighlighter.kt
"

frozen_app="
$app/main/kotlin/dev/deepu/fast/app/FastApp.kt
$app/main/kotlin/dev/deepu/fast/app/MainActivity.kt
$app/main/kotlin/dev/deepu/fast/app/AppRoot.kt
$app/main/kotlin/dev/deepu/fast/app/home/HomeScreen.kt
$app/main/kotlin/dev/deepu/fast/app/ui/ThreadRows.kt
$app/main/kotlin/dev/deepu/fast/app/nav/Route.kt
$app/main/kotlin/dev/deepu/fast/app/thread/ThreadScreen.kt
$app/main/kotlin/dev/deepu/fast/app/thread/Transcript.kt
$app/main/kotlin/dev/deepu/fast/app/ui/FeedRows.kt
$app/main/kotlin/dev/deepu/fast/app/ui/Markdown.kt
$app/main/kotlin/dev/deepu/fast/app/ui/Cards.kt
$app/main/kotlin/dev/deepu/fast/app/ui/Composer.kt
$app/main/kotlin/dev/deepu/fast/app/pair/PairScreen.kt
$app/main/kotlin/dev/deepu/fast/app/data/KeystoreCredentialStore.kt
$app/main/kotlin/dev/deepu/fast/app/data/SealedCredentialStore.kt
$app/fake/kotlin/dev/deepu/fast/app/fake/FakeClient.kt
$app/fake/kotlin/dev/deepu/fast/app/fake/FakeData.kt
$app/fake/kotlin/dev/deepu/fast/app/fake/FakeMarkdown.kt
$app/fake/kotlin/dev/deepu/fast/app/FakeClientFactory.kt
$app/nofake/kotlin/dev/deepu/fast/app/FakeClientFactory.kt
"

additive="
$core/markdown/MarkdownParser.kt
$core/outbox/CommandPort.kt
"

allowed_removals() {
  case "$1" in
    */markdown/MarkdownParser.kt)
      printf '%s\n' \
        'private class IntBuf(initialCapacity: Int = 16) {' \
        '  private fun expandLeadingTabs(line: String): String {' \
        'private class BlockParser(private val lines: List<String>, private val blockStartLines: IntBuf?) {'
      ;;
  esac
}

status=0
lists=$frozen_core
[ "${1:-}" = "--core-only" ] || lists="$lists $frozen_app"

for path in $lists; do
  if [ ! -e "$path" ]; then
    echo "missing frozen path: $path"
    status=1
  fi
done
# shellcheck disable=SC2086
if ! git diff --quiet "$base" -- $lists; then
  echo "frozen files differ from $base:"
  # shellcheck disable=SC2086
  git diff --stat "$base" -- $lists
  status=1
fi

for path in $additive; do
  unexpected=$(git diff -U0 "$base" -- "$path" | ALLOWED=$(allowed_removals "$path") awk '
    BEGIN { n = split(ENVIRON["ALLOWED"], lines, "\n"); for (i = 1; i <= n; i++) if (lines[i] != "") ok[lines[i]] = 1 }
    /^---/ { next }
    /^-/ { line = substr($0, 2); if (!(line in ok)) print "  " $0 }
  ')
  if [ -n "$unexpected" ]; then
    echo "additive-only file lost or changed lines: $path"
    printf '%s\n' "$unexpected"
    status=1
  fi
done

[ "$status" -eq 0 ] && echo "old runtime unchanged since $base"
exit "$status"
