#!/usr/bin/env bash
set -euo pipefail

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# Ensure non-interactive bash shells (via BASH_ENV) evaluate ~/.bashrc exports
sed -i '/case \$- in/,/esac/d' "$HOME/.bashrc" 2>/dev/null || true

# Install OpenJDK 17 for Android/Kotlin jvmToolchain(17) modules if missing
if [ ! -d /usr/lib/jvm/java-17-openjdk-amd64 ] && ! find /usr/lib/jvm -maxdepth 1 -type d -name '*17*' 2>/dev/null | grep -q .; then
  if command -v apt-get >/dev/null 2>&1; then
    SUDO=""
    if [ "$(id -u)" -ne 0 ] && command -v sudo >/dev/null 2>&1; then
      SUDO="sudo"
    fi
    $SUDO apt-get update -qq
    $SUDO env DEBIAN_FRONTEND=noninteractive apt-get install -y -qq openjdk-17-jdk-headless
  fi
fi

# Create Python virtual environment and install pinned dependencies + editable carlog package
if [ ! -x "${REPO_DIR}/.venv/bin/python" ]; then
  python3 -m venv "${REPO_DIR}/.venv"
fi
"${REPO_DIR}/.venv/bin/pip" install --no-input -q -r "${REPO_DIR}/requirements.txt"
"${REPO_DIR}/.venv/bin/pip" install --no-input -q -e "${REPO_DIR}" --no-build-isolation

# Persist .venv/bin on PATH idempotently for non-interactive and interactive shells
VENV_PATH_LINE="export PATH=\"${REPO_DIR}/.venv/bin:\$PATH\""
touch "$HOME/.bashrc"
grep -qxF "$VENV_PATH_LINE" "$HOME/.bashrc" || echo "$VENV_PATH_LINE" >> "$HOME/.bashrc"

if [ -z "${ANDROID_HOME:-}" ] && [ -d /opt/android-sdk ]; then
  ANDROID_HOME_LINE='export ANDROID_HOME="/opt/android-sdk"'
  grep -qxF "$ANDROID_HOME_LINE" "$HOME/.bashrc" || echo "$ANDROID_HOME_LINE" >> "$HOME/.bashrc"
fi

# Configure Gradle to route Maven Central through Google's mirror to avoid HTTP 429s in cloud environments
mkdir -p "$HOME/.gradle/init.d"
cat <<'EOF' > "$HOME/.gradle/init.d/maven-central-mirror.gradle"
def mirrorUrl = "https://maven-central.storage-download.googleapis.com/maven2/"

def rewriteRepo = { repo ->
    if (repo instanceof MavenArtifactRepository) {
        def url = repo.url?.toString()
        if (url != null && (url.startsWith("https://repo.maven.apache.org/maven2") || url.startsWith("https://repo1.maven.org/maven2"))) {
            repo.setUrl(mirrorUrl)
        }
    }
}

beforeSettings { settings ->
    settings.pluginManagement.repositories.all(rewriteRepo)
    settings.dependencyResolutionManagement.repositories.all(rewriteRepo)
}

allprojects {
    buildscript.repositories.all(rewriteRepo)
    repositories.all(rewriteRepo)
}
EOF

# Ensure Gradle wrapper is executable and pre-warmed
if [ -f "${REPO_DIR}/android/gradlew" ]; then
  chmod +x "${REPO_DIR}/android/gradlew"
  (cd "${REPO_DIR}/android" && ./gradlew --version --no-daemon >/dev/null)
fi
