#!/bin/bash
# Build the Apple Silicon .pkg on your Mac and publish it for Help > Check for Updates.
# Same steps as .github/workflows/mac-test-build.yml. Run from the repo root:
#   ./scripts/mac-build.sh          build + upload
#   ./scripts/mac-build.sh --local  build only
set -euo pipefail
app_name="Beat Link Trigger Ultimate"
app_identifier="org.atozcoder.beat-link-trigger-ultimate"
java_modules="java.base,java.desktop,java.management,java.naming,java.prefs,java.sql,jdk.javadoc,jdk.zipfs,jdk.unsupported,java.net.http,jdk.crypto.ec,java.security.jgss,java.logging"

# seesaw needs java.applet, which newer JDKs dropped: pin Java 21.
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
export PATH="$JAVA_HOME/bin:$PATH"
export LEIN_SNAPSHOTS_IN_RELEASE=true

[ -n "$(git tag --list 'v*')" ] || git tag v8.1.0-SNAPSHOT   # lein-v needs a tag
sha="$(git rev-parse --short HEAD)"
# The updater compares this commit with the newest release asset.
echo "{:commit \"$sha\" :built \"$(date -u +%Y-%m-%dT%H:%M:%SZ)\"}" > resources/beat_link_trigger/build.edn
[ -d node_modules ] || npm ci
lein uberjar

rm -rf Input app-image dist && mkdir -p Input && cp target/beat-link-trigger.jar Input/
version="8.1.$(git rev-list --count HEAD)"   # rises with each commit
jpackage --type app-image --name "$app_name" --input Input --main-jar beat-link-trigger.jar \
  --add-modules "$java_modules" --java-options "-XX:+UseZGC" --icon .github/resources/BeatLink.icns \
  --mac-package-identifier "$app_identifier" --app-version "$version" --dest app-image
/usr/libexec/PlistBuddy -c "Add :NSAppSleepDisabled bool true" "app-image/$app_name.app/Contents/Info.plist"
jpackage --type pkg --name "$app_name" --app-image "app-image/$app_name.app" \
  --mac-package-identifier "$app_identifier" --app-version "$version" --dest dist
pkg="Beat-Link-Trigger-Ultimate-$sha-Apple-Silicon.pkg"
mv dist/*.pkg "dist/$pkg"
echo "Built dist/$pkg"

[ "${1:-}" = "--local" ] && exit 0
for old in $(gh release view mac-test-build --json assets -q '.assets[].name' | grep '\.pkg$' || true); do
  [ "$old" = "$pkg" ] || gh release delete-asset mac-test-build "$old" -y
done
gh release upload mac-test-build "dist/$pkg" --clobber
gh release edit mac-test-build --notes "Apple Silicon build of commit $sha, built on a Mac. Unsigned: run xattr -d com.apple.quarantine <file>.pkg or use Privacy & Security > Open Anyway."
echo "Uploaded $pkg"
