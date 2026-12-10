"""Usage: compare_findings.py A.rec B.rec [METHOD_PREFIX]

Runs the analysis tool's hotspots command (every finding, every method) on two recordings
and prints, for each method in either, the rules that triggered in each: to compare the
rules on code compiled with and without SVE. The jars come from $INSTRUCTIVE_LIB, by
default cli/build/instructive/lib (./gradlew :cli:dist); java from $JAVA_HOME or PATH."""
import os, re, subprocess, sys

root = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
lib = os.environ.get("INSTRUCTIVE_LIB", os.path.join(root, "cli", "build", "instructive", "lib"))
java = os.path.join(os.environ["JAVA_HOME"], "bin", "java") if "JAVA_HOME" in os.environ else "java"
classpath = ":".join(os.path.join(lib, jar) for jar in ("analyse.jar", "disassemble.jar", "recording.jar"))
prefix = sys.argv[3] if len(sys.argv) > 3 else ""

def findings(recording):
    out = subprocess.run([java, "-cp", classpath, "instructive.analyse.report.Main", "hotspots", recording,
                          "--top", "1000", "--all-findings"], capture_output=True, text=True, check=True).stdout
    methods, current = {}, None
    for line in out.splitlines():
        m = re.match(r"#\d+ (\S+)", line)
        if m:
            current = m.group(1)
            methods.setdefault(current, [])
            continue
        m = re.match(r"\s+(\w+): (.*)", line)
        if current and m and not line.strip().startswith("tier"):
            methods[current].append(m.group(1))
    return methods

a, b = findings(sys.argv[1]), findings(sys.argv[2])
width = max([len(name) for name in set(a) | set(b) if name.startswith(prefix)] + [10])
print(f"{'method':<{width}}  {os.path.basename(sys.argv[1])} | {os.path.basename(sys.argv[2])}")
for name in sorted(set(a) | set(b)):
    if not name.startswith(prefix):
        continue
    left = ", ".join(sorted(set(a.get(name, ["-"])))) or "none"
    right = ", ".join(sorted(set(b.get(name, ["-"])))) or "none"
    marker = "" if left == right else "   <-- differs"
    print(f"{name:<{width}}  {left} | {right}{marker}")
