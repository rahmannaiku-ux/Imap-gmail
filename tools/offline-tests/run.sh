#!/usr/bin/env bash
# Offline test runner for the email rendering pipeline.
# Needs: JDK 17+, a Kotlin compiler (kotlinc), javax.mail.jar, javax.activation.jar, and org.json
# (compiled from source). All paths can be overridden with environment variables.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/../../app/src/main/java/app/imapmail"
KOTLINC="${KOTLINC:-kotlinc}"
LIBS="${LIBS:-/tmp/libs}"          # javax.mail.jar, javax.activation.jar, json.jar
OUT="${OUT:-/tmp/imapmail-test-out}"
KLIB="$(dirname "$(readlink -f "$(command -v "$KOTLINC")")")/../lib"
CP="$LIBS/javax.mail.jar:$LIBS/javax.activation.jar:$LIBS/json.jar:$KLIB/kotlinx-coroutines-core-jvm.jar"
python3 "$HERE/make_fixtures.py" >/dev/null
rm -rf "$OUT"; mkdir -p "$OUT"
# Real app sources under test (pure JVM): Models, MailHtml, MailParser, MessageBuilder, MailRepository.
"$KOTLINC" -nowarn -jvm-target 17 -cp "$CP" -d "$OUT" \
  "$HERE/stubs/RoomStubs.kt" \
  "$SRC/data/Models.kt" "$SRC/data/MailHtml.kt" "$SRC/data/MailParser.kt" \
  "$SRC/data/LoginHelper.kt" "$SRC/data/MailDom.kt" "$SRC/data/MailCss.kt" "$SRC/data/MailLayout.kt" \
  "$SRC/data/RichText.kt" "$SRC/data/MessageBuilder.kt" "$SRC/data/MailRepository.kt" \
  "$HERE/MailPipelineTests.kt" "$HERE/LayoutTests.kt" "$HERE/LoginTests.kt" "$HERE/RichTextTests.kt"
java -Dfixtures="$HERE/fixtures" -cp "$OUT:$CP:$KLIB/kotlin-stdlib.jar" app.imapmail.tests.MailPipelineTestsKt
