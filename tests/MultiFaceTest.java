import com.fish.lumixhdr.Portrait;
import com.fish.lumixhdr.SkinTone;

public final class MultiFaceTest {
    private static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }
    public static void main(String[] args) throws Exception {
        // 1) SkinTone multi-region equals one-region pass for disjoint masks
        final int w = 12, h = 6, n = w * h;
        int[] src = new int[n];
        for (int i = 0; i < n; i++) src[i] = 0xFF000000 | (200 << 16) | (150 << 8) | 120;
        byte[] m1 = new byte[n], m2 = new byte[n];
        for (int y = 0; y < h; y++) for (int x = 0; x < 6; x++) m1[y * w + x] = (byte) 200;
        for (int y = 0; y < h; y++) for (int x = 6; x < 12; x++) m2[y * w + x] = (byte) 180;
        int[] tp = new int[SkinTone.COUNT];
        tp[SkinTone.P_TEMP] = 20; tp[SkinTone.P_BRIGHT] = 25; tp[SkinTone.P_SAT] = 15;
        int[] single1 = new int[n];
        SkinTone.applyMasked(src, single1, w, h, 0, tp.clone(), m1, 0, 0, w, h);
        int[] single2 = new int[n];
        SkinTone.applyMasked(single1, single2, w, h, 0, tp.clone(), m2, 0, 0, w, h);
        int[] multi = new int[n];
        SkinTone.applyMaskedMulti(src, multi, w, h, 0, tp.clone(),
                new byte[][]{m1, m2}, new int[]{0, 0}, new int[]{0, 0}, new int[]{w, w}, new int[]{h, h});
        check(java.util.Arrays.equals(single2, multi), "multi mask mismatch");

        // 2) Two faces, one with 478-like landmarks and one ellipse fallback:
        //    the ellipse-only face must still enter the skin mask.
        final int iw = 160, ih = 80;
        int[] rgb = new int[iw * ih];
        for (int i = 0; i < rgb.length; i++) rgb[i] = (200 << 16) | (150 << 8) | 120;
        byte[] r = new byte[iw * ih], g = new byte[iw * ih], b = new byte[iw * ih];
        for (int i = 0; i < rgb.length; i++) {
            int c = rgb[i];
            r[i] = (byte) ((c >> 16) & 0xFF);
            g[i] = (byte) ((c >> 8) & 0xFF);
            b[i] = (byte) (c & 0xFF);
        }
        Portrait.Face f1 = new Portrait.Face();
        f1.lm = new float[478 * 2];
        float c1x = 45f, c1y = 40f, rad = 22f;
        for (int i = 0; i < 478; i++) {
            double a = i * Math.PI * 2.0 / 478.0;
            f1.lm[i * 2] = c1x + (float) Math.cos(a) * rad;
            f1.lm[i * 2 + 1] = c1y + (float) Math.sin(a) * rad * 1.15f;
        }
        f1.lx = 35; f1.ly = 35; f1.rx = 55; f1.ry = 35; f1.eyeDist = 20;
        f1.x = 20; f1.y = 14; f1.w = 50; f1.h = 55; f1.conf = 1f;
        Portrait.Face f2 = new Portrait.Face();
        f2.lx = 105; f2.ly = 35; f2.rx = 125; f2.ry = 35; f2.eyeDist = 20;
        f2.x = 90; f2.y = 14; f2.w = 50; f2.h = 55; f2.conf = 1f;
        Portrait.Params pp = new Portrait.Params();
        pp.beautyOn = true; pp.total = 100;
        Portrait.Plan plan = Portrait.buildPlan(r, g, b, iw, ih, new Portrait.Face[]{f1, f2}, 100, pp, null);
        check(plan.faces.length == 2, "face count");
        int idx1 = (int) c1y * iw + (int) c1x;
        int idx2 = 40 * iw + 115;
        check((plan.mask[idx1] & 0xFF) > 0, "face1 skin mask empty");
        check((plan.mask[idx2] & 0xFF) > 0, "face2 ellipse fallback missing from multi-face skin mask");
        System.out.println("MultiFaceTest OK");
    }
}
