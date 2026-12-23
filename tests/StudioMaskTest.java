import com.fish.lumixhub.StudioMask;
import java.util.Arrays;
public final class StudioMaskTest {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        byte[] m=StudioMask.blank();
        StudioMask.stroke(m,.1f,.5f,.9f,.5f,.04f,1.5f,.3f,false);
        check(StudioMask.sample(m,.5f,.5f)>.99f && StudioMask.sample(m,.5f,.8f)==0);
        String s=StudioMask.pack(m);
        check(Arrays.equals(m,StudioMask.unpack(s)));
        StudioMask.stroke(m,.5f,.5f,.5f,.5f,.02f,1.5f,.3f,true);
        check(StudioMask.sample(m,.5f,.5f)==0 && StudioMask.sample(m,.7f,.5f)>.99f);
        StudioMask.combine(m,StudioMask.unpack(s),2);
        check(StudioMask.sample(m,.7f,.5f)==0);
        try {StudioMask.unpack(s.substring(0,s.length()/2));throw new AssertionError();}catch(java.io.IOException expected){}
        System.out.println("StudioMaskTest OK");
    }
}
