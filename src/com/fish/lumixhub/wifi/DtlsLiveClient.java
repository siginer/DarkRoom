package com.fish.lumixhub.wifi;

import java.io.ByteArrayInputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * S9 / LUMIX Lab 实时取景 DTLS 1.2 客户端，逐字节对齐 Pixelshop DtlsClient.ets：
 *   - 套件：TLS_RSA_WITH_AES_128_GCM_SHA256 (0x009c)
 *   - HelloVerifyRequest cookie 二次 ClientHello（版本 fe ff，之后 fe fd）
 *   - 客户端发 3 字节空证书 000000 + RSA PKCS#1 v1.5 ClientKeyExchange + CCS + Finished
 *   - 应用层记录即 Panasonic 32B 分片头 + Q0 元数据 + JPEG 分片
 */
public final class DtlsLiveClient {

    private static final int RT_CHANGE_CIPHER_SPEC = 20;
    private static final int RT_ALERT = 21;
    private static final int RT_HANDSHAKE = 22;
    private static final int RT_APPLICATION_DATA = 23;

    private static final int HS_CLIENT_HELLO = 1;
    private static final int HS_SERVER_HELLO = 2;
    private static final int HS_HELLO_VERIFY_REQUEST = 3;
    private static final int HS_CERTIFICATE = 11;
    private static final int HS_SERVER_KEY_EXCHANGE = 12;
    private static final int HS_CERTIFICATE_REQUEST = 13;
    private static final int HS_SERVER_HELLO_DONE = 14;
    private static final int HS_CLIENT_KEY_EXCHANGE = 16;
    private static final int HS_FINISHED = 20;

    private static final int CIPHER_RSA_AES128_GCM = 0x009c;
    private static final int GCM_TAG_LEN = 16;
    private static final int GCM_EXPLICIT_NONCE_LEN = 8;

    private static final byte[] OFFICIAL_CH_TAIL = hexBytes(
            "0020cca9c02bc023c009cca8c02fc027c013ccaa009e00670033009c003c002f00ff"
          + "0100005f0017000000160000000a0010000e001d001e00170018010001010102"
          + "000500050100000000000d0030002e0807080804030503060308040805080608"
          + "09080a080b040105010601040205020602030303010302020302010202"
          + "000b00020100");

    public interface PlainHandler {
        /**
         * 解密后的应用数据负载。缓冲会被收包循环复用，回调返回后即失效 —— 需要保留请自行拷贝。
         *
         * @param plain 明文缓冲
         * @param len   本条记录明文的实际长度
         */
        void onPlain(byte[] plain, int len);
    }

    private final DatagramSocket sock;
    private final InetAddress addr;
    private final int port;
    private final LumixCam.Log log;
    private final SecureRandom rng = new SecureRandom();

    private volatile boolean closed;
    private long outSeq = 0;
    private final List<HsEntry> hsEntries = new ArrayList<HsEntry>();
    private final List<byte[]> transcript = new ArrayList<byte[]>();

    private SecretKeySpec serverKey;
    private byte[] serverIv = new byte[4];

    // ---- 应用数据热路径：所有对象按连接复用，收包循环里不再逐包分配 / 取 Cipher ----
    private Cipher decryptCipher;
    private final byte[] nonceBuf = new byte[12];
    private final byte[] aadBuf = new byte[13];

    // ---- 抗重放 + 容忍乱序的 64 位滑动窗口（纯 Java，独立单测见 DtlsSeqWindowTest）----
    private final DtlsSeqWindow seqWindow = new DtlsSeqWindow();

    public DtlsLiveClient(DatagramSocket sock, String host, int port, LumixCam.Log log) throws Exception {
        this.sock = sock;
        this.addr = InetAddress.getByName(host);
        this.port = port;
        this.log = log;
    }

    public void handshake() throws Exception {
        long deadline = System.currentTimeMillis() + 12000;
        byte[] clientRandom = new byte[32];
        rng.nextBytes(clientRandom);
        byte[] cookie = new byte[0];
        int chMsgSeq = 0;
        byte[] chBody = buildClientHello(clientRandom, cookie);
        byte[] chRecord = sendChRecord(chBody, chMsgSeq, 0xff);

        boolean chInTranscript = false;
        boolean haveSh = false;
        boolean haveShd = false;
        byte[] serverRandom = null;
        int serverCipher = 0;
        byte[] certDer = null;
        int chRetrans = 0;

        while (!haveShd) {
            if (System.currentTimeMillis() > deadline) {
                throw new Exception("DTLS 握手超时（服务器无响应）");
            }
            byte[] dgram = recvDatagram(haveSh ? 4000 : 1500);
            if (dgram == null) {
                chRetrans++;
                if (chRetrans > 6) throw new Exception("DTLS 握手超时（ClientHello 无响应）");
                sendRaw(chRecord);
                continue;
            }
            List<Record> records = parseRecords(dgram);
            for (Record rec : records) {
                if (rec.type == RT_ALERT) {
                    throw new Exception("DTLS 相机告警 " + alertText(rec.payload));
                }
                if (rec.type != RT_HANDSHAKE || rec.epoch != 0) continue;
                HsFrag frag = parseHandshakeFragment(rec.payload);
                if (frag == null) continue;
                if (frag.type == HS_HELLO_VERIFY_REQUEST) {
                    byte[] c = parseCookie(frag.body);
                    if (c == null) continue;
                    cookie = c;
                    chMsgSeq = 1;
                    chBody = buildClientHello(clientRandom, cookie);
                    chRecord = sendChRecord(chBody, chMsgSeq, 0xff);
                    continue;
                }
                HsEntry done = feedFragment(frag);
                if (done == null) continue;
                if (done.type == HS_SERVER_HELLO) {
                    if (!chInTranscript) {
                        transcriptAdd(HS_CLIENT_HELLO, chMsgSeq, chBody);
                        chInTranscript = true;
                    }
                    ServerHello sh = parseServerHello(done.body);
                    serverRandom = sh.random;
                    serverCipher = sh.cipher;
                    transcriptAdd(HS_SERVER_HELLO, done.msgSeq, done.body);
                    haveSh = true;
                } else if (done.type == HS_CERTIFICATE) {
                    certDer = parseFirstCert(done.body);
                    transcriptAdd(HS_CERTIFICATE, done.msgSeq, done.body);
                } else if (done.type == HS_CERTIFICATE_REQUEST) {
                    transcriptAdd(HS_CERTIFICATE_REQUEST, done.msgSeq, done.body);
                } else if (done.type == HS_SERVER_KEY_EXCHANGE) {
                    throw new Exception("DTLS 意外的 ServerKeyExchange");
                } else if (done.type == HS_SERVER_HELLO_DONE) {
                    transcriptAdd(HS_SERVER_HELLO_DONE, done.msgSeq, done.body);
                    haveShd = true;
                }
            }
        }

        if (!haveSh || serverRandom == null) throw new Exception("DTLS 缺少 ServerHello");
        if (serverCipher != CIPHER_RSA_AES128_GCM) {
            throw new Exception("DTLS 未知套件 0x" + Integer.toHexString(serverCipher));
        }
        if (certDer == null) throw new Exception("DTLS 缺少服务器证书");

        byte[] emptyCert = new byte[3];
        byte[] premaster = new byte[48];
        premaster[0] = (byte) 0xfe;
        premaster[1] = (byte) 0xfd;
        byte[] rnd46 = new byte[46];
        rng.nextBytes(rnd46);
        System.arraycopy(rnd46, 0, premaster, 2, 46);

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate x509 = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(certDer));
        PublicKey pubKey = x509.getPublicKey();
        Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.ENCRYPT_MODE, pubKey);
        byte[] encrypted = rsa.doFinal(premaster);

        byte[] ckeBody = new byte[2 + encrypted.length];
        ckeBody[0] = (byte) ((encrypted.length >>> 8) & 0xff);
        ckeBody[1] = (byte) (encrypted.length & 0xff);
        System.arraycopy(encrypted, 0, ckeBody, 2, encrypted.length);

        byte[] master = prf(premaster, "master secret", new byte[][]{clientRandom, serverRandom}, 48);
        byte[] keyBlock = prf(master, "key expansion", new byte[][]{serverRandom, clientRandom}, 40);
        byte[] clientKey = Arrays.copyOfRange(keyBlock, 0, 16);
        byte[] srvKey = Arrays.copyOfRange(keyBlock, 16, 32);
        byte[] clientIv = Arrays.copyOfRange(keyBlock, 32, 36);
        serverIv = Arrays.copyOfRange(keyBlock, 36, 40);
        serverKey = new SecretKeySpec(srvKey, "AES");
        decryptCipher = Cipher.getInstance("AES/GCM/NoPadding");

        transcriptAdd(HS_CERTIFICATE, 2, emptyCert);
        transcriptAdd(HS_CLIENT_KEY_EXCHANGE, 3, ckeBody);

        List<byte[]> flight = new ArrayList<byte[]>();
        flight.add(buildRecord(RT_HANDSHAKE, 0, nextOutSeq(), wrapHandshake(HS_CERTIFICATE, 2, emptyCert), 0xfd));
        flight.add(buildRecord(RT_HANDSHAKE, 0, nextOutSeq(), wrapHandshake(HS_CLIENT_KEY_EXCHANGE, 3, ckeBody), 0xfd));
        flight.add(buildRecord(RT_CHANGE_CIPHER_SPEC, 0, nextOutSeq(), new byte[]{1}, 0xfd));

        byte[] clientVerify = prf(master, "client finished", new byte[][]{transcriptHash()}, 12);
        byte[] finPlain = wrapHandshake(HS_FINISHED, 4, clientVerify);
        byte[] finPayload = aeadEncrypt(clientKey, clientIv, 1, 0, RT_HANDSHAKE, finPlain);
        flight.add(buildRecord(RT_HANDSHAKE, 1, 0, finPayload, 0xfd));
        transcriptAdd(HS_FINISHED, 4, clientVerify);
        for (byte[] pkt : flight) sendRaw(pkt);

        boolean verified = false;
        while (!verified) {
            if (System.currentTimeMillis() > deadline) {
                throw new Exception("DTLS 握手超时（服务器 Finished 缺失）");
            }
            byte[] dgram = recvDatagram(4500);
            if (dgram == null) {
                for (byte[] pkt : flight) sendRaw(pkt);
                continue;
            }
            List<Record> records = parseRecords(dgram);
            for (Record rec : records) {
                if (rec.type == RT_ALERT) throw new Exception("DTLS 告警 " + alertText(rec.payload));
                if (rec.type != RT_HANDSHAKE || rec.epoch != 1) continue;
                byte[] plain = aeadDecrypt(rec);
                if (plain.length != 24 || (plain[0] & 0xff) != HS_FINISHED) {
                    throw new Exception("DTLS 服务器 Finished 格式错误");
                }
                byte[] expected = prf(master, "server finished", new byte[][]{transcriptHash()}, 12);
                for (int i = 0; i < 12; i++) {
                    if (plain[12 + i] != expected[i]) throw new Exception("DTLS Finished 校验不匹配");
                }
                verified = true;
                break;
            }
        }
        // 服务端 epoch 1 的 Finished 占用了 seq 0：把它记为已见，应用数据从 seq 1 起收
        seqWindow.reset(0);
        if (log != null) log.line("DTLS 1.2 握手成功 " + addr.getHostAddress() + ":" + port);
    }

    public void receiveLoop(PlainHandler handler) throws Exception {
        byte[] buf = new byte[65536];
        byte[] plainBuf = new byte[65536];
        DatagramPacket dp = new DatagramPacket(buf, buf.length);
        sock.setSoTimeout(1200);
        while (!closed && !sock.isClosed()) {
            dp.setLength(buf.length);
            try {
                sock.receive(dp);
            } catch (SocketTimeoutException te) {
                continue;
            }
            // 原地逐条记录解析：不拷贝 datagram、不为每条记录建对象 / 取 Cipher
            int len = dp.getLength();
            int off = 0;
            while (off + 13 <= len) {
                int type = buf[off] & 0xff;
                int vMaj = buf[off + 1] & 0xff;
                int vMin = buf[off + 2] & 0xff;
                if (vMaj != 0xfe || (vMin != 0xfd && vMin != 0xff)) break;
                int epoch = ((buf[off + 3] & 0xff) << 8) | (buf[off + 4] & 0xff);
                long seq = readSeq48(buf, off + 5);
                int recLen = ((buf[off + 11] & 0xff) << 8) | (buf[off + 12] & 0xff);
                if (off + 13 + recLen > len) break;
                if (type == RT_APPLICATION_DATA && epoch == 1 && seqWindow.acceptable(seq)) {
                    try {
                        int n = decryptRecord(buf, off + 13, recLen, epoch, seq, type, plainBuf);
                        seqWindow.mark(seq);
                        if (n > 0 && handler != null) handler.onPlain(plainBuf, n);
                    } catch (Throwable ignored) {
                        // 认证失败 / 太短的记录：不推进窗口，丢这一条
                    }
                }
                off += 13 + recLen;
            }
        }
    }

    /**
     * 热路径就地解密：密文直接从 datagram 缓冲读，明文写进调用方的 out 缓冲。
     * 只复用 decryptCipher / nonceBuf / aadBuf，不分配大对象。
     *
     * @return 明文长度
     */
    private int decryptRecord(byte[] data, int payloadOff, int payloadLen,
                              int epoch, long seq, int type, byte[] out) throws Exception {
        if (payloadLen < GCM_EXPLICIT_NONCE_LEN + GCM_TAG_LEN) throw new Exception("short record");
        int ctLen = payloadLen - GCM_EXPLICIT_NONCE_LEN;
        int plainLen = ctLen - GCM_TAG_LEN;
        if (plainLen > out.length) throw new Exception("record too large");
        System.arraycopy(serverIv, 0, nonceBuf, 0, 4);
        System.arraycopy(data, payloadOff, nonceBuf, 4, GCM_EXPLICIT_NONCE_LEN);
        aadBuf[0] = (byte) ((epoch >> 8) & 0xff);
        aadBuf[1] = (byte) (epoch & 0xff);
        writeSeq48(aadBuf, 2, seq);
        aadBuf[8] = (byte) type;
        aadBuf[9] = (byte) 0xfe;
        aadBuf[10] = (byte) 0xfd;
        aadBuf[11] = (byte) ((plainLen >> 8) & 0xff);
        aadBuf[12] = (byte) (plainLen & 0xff);
        decryptCipher.init(Cipher.DECRYPT_MODE, serverKey, new GCMParameterSpec(128, nonceBuf));
        decryptCipher.updateAAD(aadBuf);
        return decryptCipher.doFinal(data, payloadOff + GCM_EXPLICIT_NONCE_LEN, ctLen, out, 0);
    }

    public void close() {
        closed = true;
    }

    private byte[] recvDatagram(int timeoutMs) throws Exception {
        byte[] buf = new byte[65536];
        sock.setSoTimeout(timeoutMs);
        DatagramPacket dp = new DatagramPacket(buf, buf.length);
        try {
            sock.receive(dp);
            return Arrays.copyOf(dp.getData(), dp.getLength());
        } catch (SocketTimeoutException te) {
            return null;
        }
    }

    private byte[] sendChRecord(byte[] body, int msgSeq, int verMinor) throws Exception {
        byte[] rec = buildRecord(RT_HANDSHAKE, 0, nextOutSeq(),
                wrapHandshake(HS_CLIENT_HELLO, msgSeq, body), verMinor);
        sendRaw(rec);
        return rec;
    }

    private void sendRaw(byte[] data) throws Exception {
        if (closed) throw new Exception("socket closed");
        DatagramPacket dp = new DatagramPacket(data, data.length, addr, port);
        sock.send(dp);
    }

    private long nextOutSeq() { return outSeq++; }

    private byte[] buildClientHello(byte[] random, byte[] cookie) {
        byte[] b = new byte[2 + 32 + 1 + 1 + cookie.length + OFFICIAL_CH_TAIL.length];
        int o = 0;
        b[o++] = (byte) 0xfe;
        b[o++] = (byte) 0xfd;
        System.arraycopy(random, 0, b, o, 32); o += 32;
        b[o++] = 0;
        b[o++] = (byte) cookie.length;
        System.arraycopy(cookie, 0, b, o, cookie.length); o += cookie.length;
        System.arraycopy(OFFICIAL_CH_TAIL, 0, b, o, OFFICIAL_CH_TAIL.length);
        return b;
    }

    private static byte[] buildRecord(int type, int epoch, long seq, byte[] payload, int verMinor) {
        byte[] v = new byte[13 + payload.length];
        v[0] = (byte) type;
        v[1] = (byte) 0xfe;
        v[2] = (byte) verMinor;
        v[3] = (byte) ((epoch >> 8) & 0xff);
        v[4] = (byte) (epoch & 0xff);
        writeSeq48(v, 5, seq);
        v[11] = (byte) ((payload.length >> 8) & 0xff);
        v[12] = (byte) (payload.length & 0xff);
        System.arraycopy(payload, 0, v, 13, payload.length);
        return v;
    }

    private static byte[] wrapHandshake(int type, int msgSeq, byte[] body) {
        byte[] h = new byte[12 + body.length];
        h[0] = (byte) type;
        h[1] = (byte) ((body.length >>> 16) & 0xff);
        h[2] = (byte) ((body.length >>> 8) & 0xff);
        h[3] = (byte) (body.length & 0xff);
        h[4] = (byte) ((msgSeq >>> 8) & 0xff);
        h[5] = (byte) (msgSeq & 0xff);
        h[9] = (byte) ((body.length >>> 16) & 0xff);
        h[10] = (byte) ((body.length >>> 8) & 0xff);
        h[11] = (byte) (body.length & 0xff);
        System.arraycopy(body, 0, h, 12, body.length);
        return h;
    }

    private byte[] aeadEncrypt(byte[] key, byte[] ivSalt, int epoch, long seq, int type, byte[] plain) throws Exception {
        byte[] explicit = new byte[GCM_EXPLICIT_NONCE_LEN];
        explicit[0] = (byte) ((epoch >> 8) & 0xff);
        explicit[1] = (byte) (epoch & 0xff);
        writeSeq48(explicit, 2, seq);
        byte[] nonce = concat(ivSalt, explicit);
        byte[] aad = buildAad(epoch, seq, type, plain.length);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        c.updateAAD(aad);
        byte[] ctAndTag = c.doFinal(plain);
        return concat(explicit, ctAndTag);
    }

    private byte[] aeadDecrypt(Record rec) throws Exception {
        byte[] p = rec.payload;
        if (p.length < GCM_EXPLICIT_NONCE_LEN + GCM_TAG_LEN) throw new Exception("short record");
        byte[] explicit = Arrays.copyOfRange(p, 0, GCM_EXPLICIT_NONCE_LEN);
        byte[] ctAndTag = Arrays.copyOfRange(p, GCM_EXPLICIT_NONCE_LEN, p.length);
        int plainLen = ctAndTag.length - GCM_TAG_LEN;
        byte[] nonce = concat(serverIv, explicit);
        byte[] aad = buildAad(rec.epoch, rec.seq, rec.type, plainLen);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, serverKey, new GCMParameterSpec(128, nonce));
        c.updateAAD(aad);
        return c.doFinal(ctAndTag);
    }

    private static byte[] buildAad(int epoch, long seq, int type, int plainLen) {
        byte[] a = new byte[13];
        a[0] = (byte) ((epoch >> 8) & 0xff);
        a[1] = (byte) (epoch & 0xff);
        writeSeq48(a, 2, seq);
        a[8] = (byte) type;
        a[9] = (byte) 0xfe;
        a[10] = (byte) 0xfd;
        a[11] = (byte) ((plainLen >> 8) & 0xff);
        a[12] = (byte) (plainLen & 0xff);
        return a;
    }

    private void transcriptAdd(int type, int msgSeq, byte[] body) {
        transcript.add(wrapHandshake(type, msgSeq, body));
    }

    private byte[] transcriptHash() throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (byte[] m : transcript) md.update(m);
        return md.digest();
    }

    private static byte[] prf(byte[] secret, String label, byte[][] seedParts, int outLen) throws Exception {
        int total = label.length();
        for (byte[] p : seedParts) total += p.length;
        byte[] seed = new byte[total];
        byte[] lb = label.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(lb, 0, seed, 0, lb.length);
        int off = lb.length;
        for (byte[] p : seedParts) {
            System.arraycopy(p, 0, seed, off, p.length);
            off += p.length;
        }
        byte[] out = new byte[outLen];
        int filled = 0;
        byte[] a = hmacSha256(secret, seed);
        while (filled < outLen) {
            byte[] block = hmacSha256(secret, a, seed);
            int n = Math.min(block.length, outLen - filled);
            System.arraycopy(block, 0, out, filled, n);
            filled += n;
            a = hmacSha256(secret, a);
        }
        return out;
    }

    private static byte[] hmacSha256(byte[] key, byte[]... parts) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] p : parts) mac.update(p);
        return mac.doFinal();
    }

    private HsEntry feedFragment(HsFrag frag) {
        for (HsEntry e : hsEntries) {
            if (e.msgSeq != frag.msgSeq) continue;
            if (e.done || frag.fragOff + frag.fragLen > e.totalLen) return null;
            System.arraycopy(frag.body, 0, e.body, frag.fragOff, frag.fragLen);
            e.filled += frag.fragLen;
            if (e.filled >= e.totalLen) {
                e.done = true;
                return e;
            }
            return null;
        }
        if (frag.totalLen < 0 || frag.totalLen > 65536 || frag.fragOff + frag.fragLen > frag.totalLen) return null;
        HsEntry e = new HsEntry();
        e.msgSeq = frag.msgSeq;
        e.type = frag.type;
        e.totalLen = frag.totalLen;
        e.body = new byte[frag.totalLen];
        System.arraycopy(frag.body, 0, e.body, frag.fragOff, frag.fragLen);
        e.filled = frag.fragLen;
        hsEntries.add(e);
        if (e.filled >= e.totalLen) {
            e.done = true;
            return e;
        }
        return null;
    }

    private static List<Record> parseRecords(byte[] d) {
        List<Record> out = new ArrayList<Record>();
        int off = 0;
        while (off + 13 <= d.length) {
            int type = d[off] & 0xff;
            int vMaj = d[off + 1] & 0xff;
            int vMin = d[off + 2] & 0xff;
            if (vMaj != 0xfe || (vMin != 0xfd && vMin != 0xff)) break;
            int epoch = ((d[off + 3] & 0xff) << 8) | (d[off + 4] & 0xff);
            long seq = readSeq48(d, off + 5);
            int len = ((d[off + 11] & 0xff) << 8) | (d[off + 12] & 0xff);
            if (off + 13 + len > d.length) break;
            Record r = new Record();
            r.type = type;
            r.epoch = epoch;
            r.seq = seq;
            r.payload = Arrays.copyOfRange(d, off + 13, off + 13 + len);
            out.add(r);
            off += 13 + len;
        }
        return out;
    }

    private static HsFrag parseHandshakeFragment(byte[] p) {
        if (p.length < 12) return null;
        int fragLen = u24(p, 9);
        if (12 + fragLen > p.length) return null;
        HsFrag f = new HsFrag();
        f.type = p[0] & 0xff;
        f.totalLen = u24(p, 1);
        f.msgSeq = ((p[4] & 0xff) << 8) | (p[5] & 0xff);
        f.fragOff = u24(p, 6);
        f.fragLen = fragLen;
        f.body = Arrays.copyOfRange(p, 12, 12 + fragLen);
        return f;
    }

    private static byte[] parseCookie(byte[] b) {
        if (b.length < 3) return null;
        int len = b[2] & 0xff;
        if (3 + len > b.length) return null;
        return Arrays.copyOfRange(b, 3, 3 + len);
    }

    private static ServerHello parseServerHello(byte[] b) throws Exception {
        if (b.length < 36) throw new Exception("ServerHello short");
        int sidLen = b[34] & 0xff;
        int off = 35 + sidLen;
        if (off + 3 > b.length) throw new Exception("ServerHello truncated");
        ServerHello sh = new ServerHello();
        sh.random = Arrays.copyOfRange(b, 2, 34);
        sh.cipher = ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
        return sh;
    }

    private static byte[] parseFirstCert(byte[] b) throws Exception {
        if (b.length < 6) throw new Exception("Certificate short");
        int certLen = u24(b, 3);
        if (6 + certLen > b.length) throw new Exception("Certificate truncated");
        return Arrays.copyOfRange(b, 6, 6 + certLen);
    }

    private static int u24(byte[] d, int off) {
        return ((d[off] & 0xff) << 16) | ((d[off + 1] & 0xff) << 8) | (d[off + 2] & 0xff);
    }

    private static void writeSeq48(byte[] t, int off, long seq) {
        t[off]     = (byte) ((seq >>> 40) & 0xff);
        t[off + 1] = (byte) ((seq >>> 32) & 0xff);
        t[off + 2] = (byte) ((seq >>> 24) & 0xff);
        t[off + 3] = (byte) ((seq >>> 16) & 0xff);
        t[off + 4] = (byte) ((seq >>> 8) & 0xff);
        t[off + 5] = (byte) (seq & 0xff);
    }

    private static long readSeq48(byte[] d, int off) {
        long r = 0;
        for (int i = 0; i < 6; i++) r = (r << 8) | (d[off + i] & 0xffL);
        return r;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] hexBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String alertText(byte[] p) {
        return p.length < 2 ? "empty" : ("level=" + (p[0] & 0xff) + " desc=" + (p[1] & 0xff));
    }

    private static final class Record {
        int type, epoch;
        long seq;
        byte[] payload;
    }

    private static final class HsFrag {
        int type, msgSeq, totalLen, fragOff, fragLen;
        byte[] body;
    }

    private static final class HsEntry {
        int msgSeq, type, totalLen, filled;
        boolean done;
        byte[] body;
    }

    private static final class ServerHello {
        byte[] random;
        int cipher;
    }
}
