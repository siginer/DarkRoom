import com.fish.lumixhdr.JpegCheck;
import java.io.*;

public final class JpegCheckTest {
    private static void expect(byte[] bytes, long expected, boolean valid) throws Exception {
        try {
            JpegCheck.verify(new ByteArrayInputStream(bytes), expected);
            if (!valid) throw new AssertionError("accepted truncated stream");
        } catch (IOException e) { if (valid) throw e; }
    }
    public static void main(String[] args) throws Exception {
        for (int length : new int[]{128, 65538, 65539, 65540, 1000000}) {
            byte[] data = new byte[length];
            data[0] = data[length - 2] = (byte)255;
            data[1] = (byte)216; data[length - 1] = (byte)217;
            expect(data, length, true);
            expect(data, length + 1, false);
            data[length - 2] = 0;
            expect(data, length, false);
            data[length - 2] = (byte)255; data[0] = 0;
            expect(data, length, false);
        }
        expect(new byte[0], 0, false);
        System.out.println("JpegCheckTest OK: 21 cases");
    }
}
