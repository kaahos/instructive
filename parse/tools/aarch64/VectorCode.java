import instructive.agent.Sampler;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.ShortVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Runs loops C2 vectorises, and Vector API kernels, under the agent, then writes every
 * live compiled method as "address<TAB>tier<TAB>name<TAB>hex code", like
 * ../x86/HotSpotCode.java. On a CPU (or emulator) with SVE, C2 emits SVE for them:
 * predicated tails and Vector API masks, gathers and reductions, besides Advanced SIMD.
 * Only APIs JDK 17 has, so one source runs on 17, 21 and 25.
 *
 * <p>Usage: java --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED
 * -javaagent:agent.jar -cp agent.jar VectorCode.java OUTPUT SECONDS
 */
public class VectorCode {
    static final int N = 1024;
    static volatile long sink;
    static int[] ia = new int[N], ib = new int[N], ic = new int[N], index = new int[N];
    static long[] la = new long[N], lb = new long[N], lc = new long[N];
    static float[] fa = new float[N], fb = new float[N], fc = new float[N];
    static double[] da = new double[N], db = new double[N], dc = new double[N];
    static byte[] ba = new byte[N], bb = new byte[N], bc = new byte[N];
    static short[] sa = new short[N], sb = new short[N], sc = new short[N];
    static char[] ca = new char[N];
    static boolean[] za = new boolean[N];

    // Superword: element-wise, one loop per type and operation family.

    static void intOps(int n) {
        for (int i = 0; i < n; i++) ic[i] = ia[i] + ib[i];
        for (int i = 0; i < n; i++) ic[i] = ia[i] * ib[i] - ic[i];
        for (int i = 0; i < n; i++) ic[i] = (ia[i] & ib[i]) | (ic[i] ^ ia[i]);
        for (int i = 0; i < n; i++) ic[i] = (ia[i] << 3) + (ib[i] >> 2) + (ic[i] >>> 5);
        for (int i = 0; i < n; i++) ic[i] = Math.abs(ia[i]) + -ib[i];
        for (int i = 0; i < n; i++) ic[i] = Math.min(ia[i], ib[i]) + Math.max(ic[i], ia[i]);
        for (int i = 0; i < n; i++) ic[i] = ia[i] > ib[i] ? ia[i] : ib[i] + 1;
        for (int i = 0; i < n; i++) ic[i] = Integer.bitCount(ia[i]) + Integer.reverseBytes(ib[i]);
        for (int i = 0; i < n; i++) ic[i] = ia[i] << (ib[i] & 31);
        for (int i = 0; i < n; i++) ic[i] = ia[i] / 3 + ib[i] % 7;
    }

    static void longOps(int n) {
        for (int i = 0; i < n; i++) lc[i] = la[i] + lb[i];
        for (int i = 0; i < n; i++) lc[i] = (la[i] & lb[i]) ^ (lc[i] << 7) ^ (la[i] >>> 3);
        for (int i = 0; i < n; i++) lc[i] = la[i] * lb[i];
        for (int i = 0; i < n; i++) lc[i] = Math.abs(la[i]) - Math.min(la[i], lb[i]);
        for (int i = 0; i < n; i++) lc[i] = Long.bitCount(la[i]);
    }

    static void floatOps(int n) {
        for (int i = 0; i < n; i++) fc[i] = fa[i] * fb[i] + fc[i];
        for (int i = 0; i < n; i++) fc[i] = Math.fma(fa[i], fb[i], fc[i]);
        for (int i = 0; i < n; i++) fc[i] = (float) Math.sqrt(fa[i]) / (fb[i] + 1f);
        for (int i = 0; i < n; i++) fc[i] = Math.abs(fa[i]) - Math.min(fa[i], fb[i]) + Math.max(fc[i], fb[i]);
        for (int i = 0; i < n; i++) fc[i] = -fa[i];
        for (int i = 0; i < n; i++) dc[i] = da[i] * db[i] + dc[i];
        for (int i = 0; i < n; i++) dc[i] = Math.fma(da[i], db[i], dc[i]) / (Math.sqrt(da[i]) + 1);
        for (int i = 0; i < n; i++) dc[i] = Math.abs(da[i]) - Math.max(da[i], db[i]);
        for (int i = 0; i < n; i++) dc[i] = Math.floor(da[i]) + Math.ceil(db[i]) + Math.rint(dc[i]);
    }

    static void conversions(int n) {
        for (int i = 0; i < n; i++) fc[i] = ia[i];
        for (int i = 0; i < n; i++) ic[i] = (int) fa[i];
        for (int i = 0; i < n; i++) dc[i] = la[i];
        for (int i = 0; i < n; i++) lc[i] = (long) da[i];
        for (int i = 0; i < n; i++) dc[i] = fa[i];
        for (int i = 0; i < n; i++) fc[i] = (float) da[i];
        for (int i = 0; i < n; i++) lc[i] = ia[i];
        for (int i = 0; i < n; i++) ic[i] = (int) la[i];
        for (int i = 0; i < n; i++) sc[i] = (short) ia[i];
        for (int i = 0; i < n; i++) ic[i] = sa[i] + ba[i];
        for (int i = 0; i < n; i++) bc[i] = (byte) (sa[i] >> 1);
        for (int i = 0; i < n; i++) ic[i] = ca[i];
    }

    static void narrowOps(int n) {
        for (int i = 0; i < n; i++) bc[i] = (byte) (ba[i] + bb[i]);
        for (int i = 0; i < n; i++) bc[i] = (byte) (ba[i] & bb[i] | bc[i]);
        for (int i = 0; i < n; i++) bc[i] = (byte) Math.abs(ba[i]);
        for (int i = 0; i < n; i++) sc[i] = (short) (sa[i] * sb[i] + sc[i]);
        for (int i = 0; i < n; i++) sc[i] = (short) (sa[i] >> 3);
        for (int i = 0; i < n; i++) sc[i] = (short) Math.max(sa[i], sb[i]);
        for (int i = 0; i < n; i++) ca[i] = (char) (ca[i] + 1);
        for (int i = 0; i < n; i++) za[i] = ia[i] > ib[i];
    }

    static long reductions(int n) {
        int is = 0, imax = Integer.MIN_VALUE, ixor = 0;
        long ls = 0, land = -1;
        float fs = 0;
        double ds = 0, dmax = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < n; i++) is += ia[i];
        for (int i = 0; i < n; i++) imax = Math.max(imax, ia[i]);
        for (int i = 0; i < n; i++) ixor ^= ia[i] * ib[i];
        for (int i = 0; i < n; i++) ls += la[i];
        for (int i = 0; i < n; i++) land &= la[i] | lb[i];
        for (int i = 0; i < n; i++) ls += (long) ia[i] * ib[i];
        for (int i = 0; i < n; i++) fs += fa[i] * fb[i];
        for (int i = 0; i < n; i++) ds += da[i] * db[i];
        for (int i = 0; i < n; i++) dmax = Math.max(dmax, da[i]);
        return is + imax + ixor + ls + land + (long) fs + (long) ds + (long) dmax;
    }

    static void fills(int n) {
        Arrays.fill(ic, 0, n, n);
        Arrays.fill(lc, 0, n, -1L);
        Arrays.fill(bc, 0, n, (byte) 7);
        for (int i = 0; i < n; i++) ic[i] = i;
        for (int i = 0; i < n; i++) dc[i] = 1.5;
        System.arraycopy(ia, 0, ic, 1, n - 1);
    }

    // Intrinsics with vector stubs or inline vector code.

    static long intrinsics(int n, String text) {
        long s = Arrays.equals(ia, ib) ? 1 : 0;
        s += Arrays.mismatch(ba, bb) + Arrays.mismatch(la, lc) + Arrays.hashCode(ia) + Arrays.hashCode(ba);
        s += text.indexOf("needle") + text.indexOf('q') + text.compareTo(text.toUpperCase()) + text.hashCode();
        byte[] latin = text.getBytes(StandardCharsets.ISO_8859_1);
        s += new String(latin, StandardCharsets.ISO_8859_1).length() + text.getBytes(StandardCharsets.UTF_8).length;
        s += new String(ca, 0, n).length() + text.toCharArray().length;
        return s;
    }

    // Vector API: whole vectors, then masked tails, which SVE predicates.

    static final VectorSpecies<Integer> IS = IntVector.SPECIES_PREFERRED;
    static final VectorSpecies<Long> LS = LongVector.SPECIES_PREFERRED;
    static final VectorSpecies<Float> FS = FloatVector.SPECIES_PREFERRED;
    static final VectorSpecies<Double> DS = DoubleVector.SPECIES_PREFERRED;
    static final VectorSpecies<Byte> BS = ByteVector.SPECIES_PREFERRED;
    static final VectorSpecies<Short> SS = ShortVector.SPECIES_PREFERRED;

    static long vectorApi(int n) {
        long s = 0;
        for (int i = 0; i < n; i += IS.length()) {
            VectorMask<Integer> m = IS.indexInRange(i, n);
            IntVector a = IntVector.fromArray(IS, ia, i, m);
            IntVector b = IntVector.fromArray(IS, ib, i, m);
            IntVector c = a.mul(b).add(a.lanewise(VectorOperators.LSHL, 3)).lanewise(VectorOperators.XOR, b);
            VectorMask<Integer> gt = a.compare(VectorOperators.GT, b);
            c = c.blend(a.neg(), gt).max(b).min(a.abs());
            c.intoArray(ic, i, m);
            s += c.reduceLanes(VectorOperators.ADD, m) + c.reduceLanes(VectorOperators.MAX) + gt.trueCount();
            s += a.reduceLanes(VectorOperators.XOR) + a.reduceLanes(VectorOperators.AND) + (gt.anyTrue() ? 1 : 0) + gt.firstTrue();
        }
        for (int i = 0; i + IS.length() <= n; i += IS.length()) {
            // Gather and scatter through an index map.
            IntVector g = IntVector.fromArray(IS, ia, 0, index, i);
            g.lanewise(VectorOperators.ADD, 1).intoArray(ic, 0, index, i);
            s += g.lanewise(VectorOperators.NOT).reduceLanes(VectorOperators.ADD);
        }
        for (int i = 0; i < n; i += LS.length()) {
            VectorMask<Long> m = LS.indexInRange(i, n);
            LongVector a = LongVector.fromArray(LS, la, i, m);
            LongVector b = LongVector.fromArray(LS, lb, i, m);
            LongVector c = a.add(b).lanewise(VectorOperators.AND_NOT, b).lanewise(VectorOperators.ASHR, 3).mul(b);
            c.intoArray(lc, i, m);
            s += c.reduceLanes(VectorOperators.ADD, m) + a.reduceLanes(VectorOperators.MIN);
        }
        for (int i = 0; i < n; i += FS.length()) {
            VectorMask<Float> m = FS.indexInRange(i, n);
            FloatVector a = FloatVector.fromArray(FS, fa, i, m);
            FloatVector b = FloatVector.fromArray(FS, fb, i, m);
            FloatVector c = a.fma(b, a).div(b.add(1f)).sqrt().max(a).neg().abs();
            c.intoArray(fc, i, m);
            s += (long) c.reduceLanes(VectorOperators.ADD) + (long) c.reduceLanes(VectorOperators.MAX)
                    + a.compare(VectorOperators.LT, b).trueCount();
            IntVector converted = (IntVector) c.convert(VectorOperators.F2I, 0);
            s += converted.reduceLanes(VectorOperators.ADD);
        }
        for (int i = 0; i < n; i += DS.length()) {
            VectorMask<Double> m = DS.indexInRange(i, n);
            DoubleVector a = DoubleVector.fromArray(DS, da, i, m);
            DoubleVector b = DoubleVector.fromArray(DS, db, i, m);
            DoubleVector c = a.mul(b).sub(a).min(b);
            c.intoArray(dc, i, m);
            s += (long) c.reduceLanes(VectorOperators.MUL, m) + (long) a.reduceLanes(VectorOperators.MIN);
        }
        for (int i = 0; i < n; i += BS.length()) {
            VectorMask<Byte> m = BS.indexInRange(i, n);
            ByteVector a = ByteVector.fromArray(BS, ba, i, m);
            ByteVector b = ByteVector.fromArray(BS, bb, i, m);
            ByteVector c = a.add(b).lanewise(VectorOperators.OR, a.lanewise(VectorOperators.LSHR, 1)).max(b);
            c.intoArray(bc, i, m);
            s += c.reduceLanes(VectorOperators.ADD) + a.eq(b).trueCount();
        }
        for (int i = 0; i < n; i += SS.length()) {
            VectorMask<Short> m = SS.indexInRange(i, n);
            ShortVector a = ShortVector.fromArray(SS, sa, i, m);
            ShortVector b = ShortVector.fromArray(SS, sb, i, m);
            ShortVector c = a.mul(b).sub(a).lanewise(VectorOperators.ASHR, 2);
            c.intoArray(sc, i, m);
            s += c.reduceLanes(VectorOperators.MAX) + ((IntVector) a.convert(VectorOperators.S2I, 0)).reduceLanes(VectorOperators.ADD);
        }
        return s;
    }

    public static void main(String[] args) throws IOException {
        Random r = new Random(42);
        for (int i = 0; i < N; i++) {
            ia[i] = r.nextInt(); ib[i] = r.nextInt(1000) + 1; la[i] = r.nextLong(); lb[i] = r.nextLong();
            fa[i] = r.nextFloat(); fb[i] = r.nextFloat(); da[i] = r.nextDouble(); db[i] = r.nextDouble();
            ba[i] = (byte) r.nextInt(); bb[i] = (byte) r.nextInt(); sa[i] = (short) r.nextInt(); sb[i] = (short) r.nextInt();
            ca[i] = (char) ('a' + r.nextInt(26)); index[i] = r.nextInt(N);
        }
        String text = new String(ca) + "needle";
        long end = System.nanoTime() + Long.parseLong(args[1]) * 1_000_000_000L;
        int round = 0;
        while (System.nanoTime() < end) {
            // Lengths that aren't multiples of any vector size, so tails run too.
            int n = N - (round++ % 13);
            intOps(n);
            longOps(n);
            floatOps(n);
            conversions(n);
            narrowOps(n);
            sink += reductions(n);
            fills(n);
            sink += intrinsics(n, text);
            sink += vectorApi(n);
        }
        try (PrintWriter out = new PrintWriter(new FileWriter(args[0]))) {
            Sampler.forEachMethod(p -> p.machineCode().ifPresent(code -> {
                StringBuilder hex = new StringBuilder(code.length * 2);
                for (byte x : code) hex.append(String.format("%02x", x));
                out.println(Long.toHexString(p.address()) + "\t" + p.compLevel() + "\t" + p.name() + "\t" + hex);
            }));
        }
    }
}
