#!/bin/sh
set -e

# Ensure Termux binaries (java, curl, unzip, aapt2, pkg) are on PATH when invoked via /bin/sh
if [ -d "/data/data/com.termux/files/usr/bin" ]; then
  export PATH="/data/data/com.termux/files/usr/bin:$PATH"
fi

# 1. Resolve Gradle binary (system gradle -> cached $HOME/.dnt-gradle -> auto-download 8.11.1)
GRADLE_BIN=""
if command -v gradle >/dev/null 2>&1; then
  GRADLE_BIN="$(command -v gradle)"
else
  CACHE_DIR="${HOME:-/data/data/com.termux/files/home}/.dnt-gradle"
  GRADLE_VER="8.11.1"
  GRADLE_BIN="$CACHE_DIR/gradle-${GRADLE_VER}/bin/gradle"

  if [ ! -x "$GRADLE_BIN" ] && [ -x "$CACHE_DIR/gradle-8.9/bin/gradle" ]; then
    GRADLE_BIN="$CACHE_DIR/gradle-8.9/bin/gradle"
  fi

  if [ ! -x "$GRADLE_BIN" ]; then
    echo "[DNT-GRADLEW] System gradle not found — auto-downloading Gradle ${GRADLE_VER} into $CACHE_DIR ..."
    mkdir -p "$CACHE_DIR"
    ZIP_FILE="$CACHE_DIR/gradle-${GRADLE_VER}-bin.zip"
    URL="https://services.gradle.org/distributions/gradle-${GRADLE_VER}-bin.zip"
    if command -v curl >/dev/null 2>&1; then
      curl -fL --retry 3 --connect-timeout 20 -o "$ZIP_FILE" "$URL"
    elif command -v wget >/dev/null 2>&1; then
      wget -q -O "$ZIP_FILE" "$URL"
    else
      echo "[DNT-GRADLEW] ERROR: Neither curl nor wget is available to download Gradle." >&2
      exit 1
    fi
    if command -v unzip >/dev/null 2>&1; then
      unzip -qo "$ZIP_FILE" -d "$CACHE_DIR"
    elif command -v python3 >/dev/null 2>&1; then
      python3 -c "import zipfile,sys; zipfile.ZipFile(sys.argv[1]).extractall(sys.argv[2])" "$ZIP_FILE" "$CACHE_DIR"
    else
      echo "[DNT-GRADLEW] ERROR: Neither unzip nor python3 is available to extract Gradle." >&2
      exit 1
    fi
    rm -f "$ZIP_FILE"
    chmod +x "$GRADLE_BIN"
    echo "[DNT-GRADLEW] Gradle ${GRADLE_VER} ready at $GRADLE_BIN"
  fi
fi

# 2. On Termux ARM64 (aarch64), override x86_64 Maven aapt2 with native ARM64 aapt2
ARCH="$(uname -m 2>/dev/null || echo unknown)"
TERMUX_PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
case "$ARCH" in
  aarch64|arm64*)
    if [ -d "$TERMUX_PREFIX" ]; then
      AAPT2_BIN=""
      if [ -x "$TERMUX_PREFIX/bin/aapt2" ]; then
        AAPT2_BIN="$TERMUX_PREFIX/bin/aapt2"
      elif command -v aapt2 >/dev/null 2>&1; then
        AAPT2_BIN="$(command -v aapt2)"
      elif command -v pkg >/dev/null 2>&1; then
        echo "[DNT-GRADLEW] Installing native ARM64 aapt2 in Termux..."
        pkg install -y aapt2 >/dev/null 2>&1 || true
        if [ -x "$TERMUX_PREFIX/bin/aapt2" ]; then
          AAPT2_BIN="$TERMUX_PREFIX/bin/aapt2"
        fi
      fi
      if [ -n "$AAPT2_BIN" ]; then
        # Persist override in both ~/.gradle/gradle.properties and workspace gradle.properties
        USER_GRADLE_DIR="${HOME:-/data/data/com.termux/files/home}/.gradle"
        mkdir -p "$USER_GRADLE_DIR" 2>/dev/null || true
        for PROP_FILE in "$USER_GRADLE_DIR/gradle.properties" "./gradle.properties"; do
          if [ -f "$PROP_FILE" ]; then
            if grep -q "^android\.aapt2FromMavenOverride=" "$PROP_FILE" 2>/dev/null; then
              sed -i "s|^android\.aapt2FromMavenOverride=.*|android.aapt2FromMavenOverride=$AAPT2_BIN|" "$PROP_FILE" 2>/dev/null || true
            else
              printf "
android.aapt2FromMavenOverride=%s
" "$AAPT2_BIN" >> "$PROP_FILE" 2>/dev/null || true
            fi
          elif [ "$PROP_FILE" = "$USER_GRADLE_DIR/gradle.properties" ]; then
            printf "android.aapt2FromMavenOverride=%s
" "$AAPT2_BIN" > "$PROP_FILE" 2>/dev/null || true
          fi
        done

        # Replace any previously cached x86_64 aapt2 binaries in ~/.gradle/caches
        GRADLE_CACHE="$USER_GRADLE_DIR/caches"
        if [ -d "$GRADLE_CACHE" ]; then
          find "$GRADLE_CACHE" -type f -name "aapt2" -path "*aapt2-*-linux*" 2>/dev/null | while IFS= read -r cached_bin; do
            cp -f "$AAPT2_BIN" "$cached_bin" 2>/dev/null && chmod +x "$cached_bin" 2>/dev/null || true
          done
        fi

        HAS_OVERRIDE=0
        for arg in "$@"; do
          case "$arg" in
            *aapt2FromMavenOverride*) HAS_OVERRIDE=1 ;;
          esac
        done
        if [ "$HAS_OVERRIDE" -eq 0 ]; then
          echo "[DNT-GRADLEW] Using Termux ARM64 aapt2: $AAPT2_BIN"
          set -- "$@" "-Pandroid.aapt2FromMavenOverride=$AAPT2_BIN"
        fi
      else
        echo "[DNT-GRADLEW] WARNING: Native ARM64 aapt2 not found at $TERMUX_PREFIX/bin/aapt2 (run 'pkg install aapt2' in Termux)." >&2
      fi
    fi
    ;;
esac

exec "$GRADLE_BIN" "$@"
