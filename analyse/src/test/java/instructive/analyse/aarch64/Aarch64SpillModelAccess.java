package instructive.analyse.aarch64;

/** The spill model's operand scanners and the patterns they replaced, for tests outside its package. */
public final class Aarch64SpillModelAccess {
    private Aarch64SpillModelAccess() {
    }

    public static boolean general(String operand) {
        return Aarch64SpillModel.isGeneral(operand);
    }

    public static boolean generalPattern(String operand) {
        return Aarch64SpillModel.GENERAL.matcher(operand).matches();
    }

    public static boolean vector(String operand) {
        return Aarch64SpillModel.isVector(operand);
    }

    public static boolean vectorPattern(String operand) {
        return Aarch64SpillModel.VECTOR.matcher(operand).matches();
    }
}
