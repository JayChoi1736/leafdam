#!/usr/bin/env bash
##
## Set versionName and versionCode in androidApp/build.gradle.kts.
##
## Usage: ./scripts/set_version.sh X.Y.Z
##
## versionCode = X*10000 + Y*100 + Z (0.0.1 -> 1, 1.2.3 -> 10203), so Y and Z must be < 100.
##
set -euo pipefail

VERSION_FILE="$(cd "$(dirname "$0")/.." && pwd)/androidApp/build.gradle.kts"
VERSION="${1:-}"

if [[ ! "$VERSION" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)$ ]]; then
    echo "[ERROR] Usage: $0 X.Y.Z (got: '${VERSION}')" >&2
    exit 1
fi
MAJOR=$((10#${BASH_REMATCH[1]})); MINOR=$((10#${BASH_REMATCH[2]})); PATCH=$((10#${BASH_REMATCH[3]}))
if [ "$MINOR" -ge 100 ] || [ "$PATCH" -ge 100 ]; then
    echo "[ERROR] minor and patch must be < 100 for versionCode (got: $VERSION)" >&2
    exit 1
fi
CODE=$((MAJOR * 10000 + MINOR * 100 + PATCH))

for key in versionName versionCode; do
    if [ "$(grep -cE "^[[:space:]]*${key}[[:space:]]*=" "$VERSION_FILE")" != 1 ]; then
        echo "[ERROR] Expected exactly one '$key = ...' line in $VERSION_FILE" >&2
        exit 1
    fi
done

tmp=$(mktemp)
sed -E \
    -e "s/^([[:space:]]*versionName[[:space:]]*=[[:space:]]*)\"[^\"]*\"/\1\"${VERSION}\"/" \
    -e "s/^([[:space:]]*versionCode[[:space:]]*=[[:space:]]*)[0-9]+/\1${CODE}/" \
    "$VERSION_FILE" > "$tmp"
mv "$tmp" "$VERSION_FILE"
echo "versionName=$VERSION versionCode=$CODE"
