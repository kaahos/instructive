#!/usr/bin/env bash
# Downloads GraalVM Community, which builds the command-line tool's native image
# (:cli:nativeImage), for this machine's OS and architecture, checks its SHA-256 and
# unpacks it into DIR, then prints the GraalVM home (DIR, or DIR/Contents/Home on macOS):
#
#   GRAALVM_HOME=$(docker/fetch-graalvm.sh /opt/graalvm)
#
# Used by docker/linux-build.Dockerfile's native-image stage and by CI's macOS jobs, so
# every platform's image is built by a pinned GraalVM. It lives in docker/ because that
# is the Dockerfile's build context.
#
# macOS x64 builds of GraalVM Community stopped after 25.0.1, so Intel Macs use that;
# everything else uses the latest.
set -euo pipefail

dir="${1:?usage: $0 DIR}"
base=https://github.com/graalvm/graalvm-ce-builds/releases/download
latest="$base/graal-25.6.5.1/graalvm-community-jdk-25i6-25.0.5.1"
case "$(uname -s)-$(uname -m)" in
    Linux-x86_64) url="${latest}_linux-x64_bin.tar.gz" sha256=d792848db26f1602f0a5cf2cd9279d9a652d32ab450d891ce616c9ca67e359d0 ;;
    Linux-aarch64) url="${latest}_linux-aarch64_bin.tar.gz" sha256=d8e6edf0009bb5d70c6a670eb030d36aa804795427306434c0f7f63c01435307 ;;
    Darwin-arm64) url="${latest}_macos-aarch64_bin.tar.gz" sha256=19ef5175f18fe2a957a5ec4cc3dd263a164e88ae621cf80ee1c715ede72469f0 ;;
    Darwin-x86_64) url="$base/jdk-25.0.1/graalvm-community-jdk-25.0.1_macos-x64_bin.tar.gz" sha256=a3d895b4cd1c783badbd277ec70409806bd4102fca0d2a60dbaeb0bab41aec30 ;;
    *) echo "no GraalVM pinned for $(uname -s) $(uname -m)" >&2; exit 1 ;;
esac

mkdir -p "$dir"
archive="$(mktemp)"
trap 'rm -f "$archive"' EXIT
curl -fsSL --retry 3 -o "$archive" "$url"
if command -v sha256sum > /dev/null; then
    echo "$sha256  $archive" | sha256sum -c - > /dev/null
else
    echo "$sha256  $archive" | shasum -a 256 -c - > /dev/null
fi
tar -xzf "$archive" -C "$dir" --strip-components=1
if [[ -d "$dir/Contents/Home" ]]; then
    echo "$(cd "$dir/Contents/Home" && pwd)"
else
    echo "$(cd "$dir" && pwd)"
fi
