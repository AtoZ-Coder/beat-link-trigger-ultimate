# Build and test on your Mac

## Option A: download the .pkg from GitHub

1. Open the prerelease: https://github.com/AtoZ-Coder/beat-link-trigger-ultimate/releases/tag/mac-test-build
2. Download `Beat-Link-Trigger-Ultimate-<commit>-Apple-Silicon.pkg`.
3. Double-click it. macOS blocks it the first time because it is unsigned.
4. Open System Settings > Privacy & Security, scroll down, click **Open Anyway**, then run the installer.
   Terminal shortcut instead: `xattr -d com.apple.quarantine ~/Downloads/Beat-Link-Trigger-Ultimate-*.pkg`
5. Launch **Beat Link Trigger Ultimate** from Applications. Allow **Local Network** access when asked, or it will not see your players.

New build: on request only. Claude starts the GitHub build, or you run the script below when GitHub has no Mac free. Each build replaces the .pkg on the prerelease and keeps a copy under the run's Artifacts for 30 days.

## Option B: build and run from source

One-time setup (Homebrew):

```bash
brew install --cask corretto@21
brew install gh && gh auth login
brew install leiningen node
git clone https://github.com/AtoZ-Coder/beat-link-trigger-ultimate.git
cd beat-link-trigger-ultimate
git checkout main
git tag v8.1.0-SNAPSHOT   # lein-v needs a version tag; the fork has none
npm ci                     # tools for the built-in user guide
export LEIN_SNAPSHOTS_IN_RELEASE=true   # beat-link is a snapshot dependency
```

Run it straight from source:

```bash
lein run
```

Build a double-clickable jar:

```bash
lein uberjar
java -jar target/beat-link-trigger.jar
```

Build the .pkg and publish it for Help > Check for Updates (one paste, from the repo folder):

```bash
git pull && ./scripts/mac-build.sh
```

It pins Java 21 (newer JDKs break seesaw), writes the commit into the app, names the file `Beat-Link-Trigger-Ultimate-<commit>-Apple-Silicon.pkg`, removes older .pkg files from the `mac-test-build` release and uploads the new one. Use `./scripts/mac-build.sh --local` to build without uploading. Needs `gh auth login` once.

Notes:
- Use Java 21 for everything: `export JAVA_HOME=$(/usr/libexec/java_home -v 21)` before `lein run` or `lein uberjar`.
- The app shares settings with the original Beat Link Trigger if you have it installed.
