#!/usr/bin/env bash
# Collects code C2 compiles with SVE, on any arm64 machine with Docker (an Apple Silicon
# Mac included): the JVM runs under qemu-user with an emulated CPU that has SVE, so
# HotSpot sets UseSVE and emits SVE for vector code. Each run writes the methods it
# compiled (VectorCode.java's format) to OUT/code-<jdk>-<variant>.txt, which
# hotspot_ref.py turns into reference lines.
#
#   disassemble/tools/aarch64/collect-sve.sh OUT [SECONDS]
#   JDKS=17 disassemble/tools/aarch64/collect-sve.sh OUT     # one JDK only
#
# The agent jar must contain the Linux aarch64 library:
#   OUT=native DISTRO=ubuntu JDK=17 scripts/test-linux.sh arm64 :agent:nativeLibs
#   ./gradlew :agent:jvmJar :disassemble:jar -Pinstructive.nativeLibs=native
# (last: any other build of the jar, :cli:dist's included, leaves the library out again).
# Images are scripts/test-linux.sh's (instructive-linux-build:ubuntu-<jdk>-arm64); the
# JDKs run in parallel, their variants one after another. Under emulation C2 needs a
# couple of minutes to compile the hot loops, so SECONDS defaults to 120.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
for bin in "$HOME/.docker/bin" /Applications/Docker.app/Contents/Resources/bin; do
    [[ -d "$bin" && ":$PATH:" != *":$bin:"* ]] && PATH="$PATH:$bin"
done
out="$(mkdir -p "$1" && cd "$1" && pwd)"
seconds="${2:-120}"
cp "$root/agent/build/libs/agent-0.1.0-SNAPSHOT.jar" "$out/agent.jar"
cp "$here/VectorCode.java" "$root/disassemble/tools/x86/HotSpotCode.java" "$out/"

# variant: qemu CPU options, then JVM flags.
variants=(
    "sve256|max,sve256=on|"
    "sve128|max,sve128=on|"
    "sve512|max,sve512=on|-XX:MaxVectorSize=64"
    "sve1|max,sve256=on|-XX:UseSVE=1"
)
pids=()
for jdk in ${JDKS:-17 21 25}; do
    (
        script='apt-get update -qq > /dev/null && apt-get install -y -qq qemu-user > /dev/null 2>&1
            cd /w; java=$(readlink -f "$(which java)")
            run() { qemu-aarch64 -cpu "$1" "$java" $2 --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED \
                -javaagent:agent.jar -cp agent.jar "$3" "$4" '"$seconds"' 2>&1 | grep -v "^WARNING" || true; }'
        for v in "${variants[@]}"; do
            IFS='|' read -r name cpu flags <<< "$v"
            script+="
            run $cpu '$flags' VectorCode.java code-$jdk-$name.txt"
        done
        if [[ $jdk == 25 ]]; then
            script+="
            run max,sve256=on '' HotSpotCode.java code-$jdk-sve256-general.txt"
        fi
        docker run --rm --platform linux/arm64 -v "$out:/w" "instructive-linux-build:ubuntu-$jdk-arm64" bash -c "$script"
        echo "JDK $jdk done"
    ) &
    pids+=($!)
done
for pid in "${pids[@]}"; do wait "$pid"; done
wc -l "$out"/code-*.txt
