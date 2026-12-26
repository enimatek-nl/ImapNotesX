#!/bin/sh
# Run the title matrix (TitleTest.java) against the app's own compiled HtmlNote.
#
#   ./gradlew assembleDebug          # once, to have the classes
#   scripts/title_matrix/run.sh
#
# Plain JVM, no emulator: the classes Gradle compiled before dexing are used directly, with
# android.jar only for the android types HtmlNote mentions.  android.jar's android.util.Log throws
# "Stub!", so a silent replacement is put in front of it on the classpath.
set -e

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
cd "$ROOT"

: "${JAVA_HOME:=$HOME/.sdkman/candidates/java/current}"
: "${ANDROID_HOME:=$HOME/android-sdk}"
PATH="$JAVA_HOME/bin:$PATH"

CLASSES=ImapNotesX/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes
if [ ! -d "$CLASSES" ]; then
    echo "no compiled classes - run ./gradlew assembleDebug first" >&2
    exit 1
fi

# Newest of these is fine; they only have to be the ones the app links against.
find_jar() {
    find "$HOME/.gradle/caches/modules-2/files-2.1" -name "$1" 2>/dev/null |
        grep -v sources | sort | tail -1
}

MAIL=$(find_jar "android-mail-*.jar")
ACTIVATION=$(find_jar "android-activation-*.jar")
JSOUP=$(find_jar "jsoup-*.jar")
ANNOTATION=$(find_jar "annotation-jvm-*.jar")
R_JAR=$(find ImapNotesX/build -name "R.jar" | head -1)
PLATFORM=$(ls -d "$ANDROID_HOME"/platforms/android-* 2>/dev/null | sort -V | tail -1)/android.jar

for jar in "$MAIL" "$ACTIVATION" "$JSOUP" "$ANNOTATION" "$PLATFORM"; do
    if [ -z "$jar" ]; then
        echo "missing a jar or the SDK platform (ANDROID_HOME=$ANDROID_HOME)" >&2
        exit 1
    fi
done

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/stub/android/util" "$WORK/classes"
cat > "$WORK/stub/android/util/Log.java" <<'EOF'
package android.util;

public final class Log {
    public static int d(String t, String m) { return 0; }
    public static int d(String t, String m, Throwable e) { return 0; }
    public static int v(String t, String m) { return 0; }
    public static int v(String t, String m, Throwable e) { return 0; }
    public static int i(String t, String m) { return 0; }
    public static int i(String t, String m, Throwable e) { return 0; }
    public static int w(String t, String m) { return 0; }
    public static int w(String t, String m, Throwable e) { return 0; }
    public static int e(String t, String m) { return 0; }
    public static int e(String t, String m, Throwable e) { return 0; }
}
EOF

CP="$CLASSES:$R_JAR:$MAIL:$ACTIVATION:$JSOUP:$ANNOTATION:$PLATFORM"
javac -nowarn -d "$WORK/classes" "$WORK/stub/android/util/Log.java"
javac -nowarn -encoding UTF-8 -d "$WORK/classes" -cp "$CP" "$HERE/TitleTest.java"
java -Dfile.encoding=UTF-8 -cp "$WORK/classes:$CP" TitleTest
