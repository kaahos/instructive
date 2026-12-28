package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.analyse.aarch64.Aarch64SpillModelAccess;
import instructive.disassemble.Instruction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The operand scanners written by hand, where regular expressions were too slow, agree with
 * the expressions they replaced: on every AArch64 listing's operands, and on edge cases.
 */
class HandParsersTest {
    private static final Pattern AARCH64_FULL_VECTOR = Pattern.compile("\\bv\\d+\\.(16b|8h|4s|2d)\\b|\\bq\\d+\\b");
    private static final Pattern SVE = Pattern.compile("\\bz\\d+\\b|\\bz\\d+\\.[bhsdq]\\b");

    private static final List<String> EDGE_CASES = List.of("", "z", "z0", "z31.d", "z1.q", "zz1", "z1z", "_z1", "z1_",
            "p0/z, z1.s", "{ z0.d, z1.d }", "xzr", "wzr, [x1]", "v0.16b", "v0.16", "v0.16bx", "v0.8h, v1.4s", "v1.2d",
            "v1.2s", "v0.4h", "q0", "q31, [sp]", "q", "aq0", "q0a", "v.16b", "v1.", "v12.4s[1]", "x0, x1", "d0", "s1",
            "h2", "d", "dd0", "v0.d[1]", "v0.s[0]", "v0.q[1]", "v0.d[]", "v0.d[1", "v0.d[1]]", "v.d[1]", "x30", "x31",
            "w29", "x00", "x1", "w9", "x10", "x3", "x300", "xw", "x", "w30", "sp");

    private static Set<String> operands() throws Exception {
        Set<String> found = new LinkedHashSet<>(EDGE_CASES);
        Path path = Path.of(HandParsersTest.class.getResource("/instructive/analyse/hash-code.tsv").toURI()).getParent();
        List<Path> listings = new ArrayList<>();
        try (Stream<Path> files = Files.walk(path)) {
            files.filter(file -> file.toString().endsWith(".tsv") && !file.toString().contains("/x86/")).forEach(listings::add);
        }
        for (Path listing : listings) {
            Listing loaded = Listing.load(path.relativize(listing).toString());
            for (Instruction instruction : loaded.code()) {
                String operands = instruction.operands();
                found.add(operands);
                found.add(operands.toLowerCase(Locale.ROOT));
                for (String part : operands.split(", ")) {
                    found.add(part);
                }
            }
        }
        assertTrue(found.size() > 5000, "operands: " + found.size());
        return found;
    }

    @Test
    void lanesScannersMatchTheirPatterns() throws Exception {
        for (String operands : operands()) {
            assertEquals(SVE.matcher(operands).find(), IssueSchedule.namesSveRegister(operands), operands);
            assertEquals(AARCH64_FULL_VECTOR.matcher(operands).find(), IssueSchedule.namesFullVector(operands), operands);
        }
    }

    @Test
    void spillScannersMatchTheirPatterns() throws Exception {
        for (String operand : operands()) {
            assertEquals(Aarch64SpillModelAccess.generalPattern(operand), Aarch64SpillModelAccess.general(operand), operand);
            assertEquals(Aarch64SpillModelAccess.vectorPattern(operand), Aarch64SpillModelAccess.vector(operand), operand);
        }
    }
}
