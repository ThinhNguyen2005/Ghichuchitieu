#!/usr/bin/env bash
# JVM-only synthetic R8/retrace smoke test. Does not build an Android APK.
set -euo pipefail
r8="${1:?Usage: bash scripts/check_diagnostic_retrace_fixture.sh /path/to/r8.jar}"
r8="$(realpath "$r8")"
jdk="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cd "$work"
mkdir src classes
cat > src/CrashMain.java <<'JAVA'
package proof;
public final class CrashMain {
    public static void main(String[] args) { SyntheticCrash.trigger(); }
}
JAVA
cat > src/SyntheticCrash.java <<'JAVA'
package proof;
final class SyntheticCrash {
    static int trigger() { throw new IllegalStateException("DIAGNOSTIC_FIXTURE_ONLY"); }
}
JAVA
cat > rules.pro <<'CONF'
-keepattributes SourceFile,LineNumberTable
-keep class proof.CrashMain { public static void main(java.lang.String[]); }
-keep,allowobfuscation class proof.SyntheticCrash { static int trigger(); }
CONF
javac --release 11 -g -d classes src/*.java
jar --create --file input.jar -C classes .
java -cp "$r8" com.android.tools.r8.R8 --classfile --release --lib "$jdk" \
    --pg-conf rules.pro --pg-map-output mapping.txt --output release.jar input.jar
sha256sum release.jar mapping.txt > build.sha256
if java -cp release.jar proof.CrashMain > stdout.txt 2> obfuscated.txt; then
    echo 'Fixture did not crash' >&2
    exit 1
fi
grep -q 'DIAGNOSTIC_FIXTURE_ONLY' obfuscated.txt
if grep -q 'proof.SyntheticCrash.trigger' obfuscated.txt; then
    echo 'Fixture was not obfuscated' >&2
    exit 1
fi
sha256sum --check --status build.sha256
java -cp "$r8" com.android.tools.r8.retrace.Retrace mapping.txt obfuscated.txt > retraced.txt
grep -Eq 'proof\.SyntheticCrash\.trigger\(SyntheticCrash\.java:[1-9][0-9]*\)' retraced.txt
printf '\n# invalid mapping identity control\n' >> mapping.txt
if sha256sum --check --status build.sha256; then
    echo 'Altered mapping unexpectedly matched the build' >&2
    exit 1
fi
echo 'PASS: obfuscated synthetic JVM crash retraced; altered mapping rejected'
