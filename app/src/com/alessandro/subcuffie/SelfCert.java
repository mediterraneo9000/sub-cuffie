package com.alessandro.subcuffie;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.Signature;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** Minimal DER encoder for a self-signed X.509 v3 certificate (SHA256withRSA), used as the ADB client identity. */
final class SelfCert {
    private static byte[] tlv(int tag, byte[]... parts) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] p : parts) body.write(p, 0, p.length);
        byte[] b = body.toByteArray();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int len = b.length;
        if (len < 128) o.write(len);
        else if (len < 256) { o.write(0x81); o.write(len); }
        else if (len < 65536) { o.write(0x82); o.write(len >> 8); o.write(len & 0xff); }
        else { o.write(0x83); o.write(len >> 16); o.write((len >> 8) & 0xff); o.write(len & 0xff); }
        o.write(b, 0, b.length);
        return o.toByteArray();
    }

    private static byte[] time(int tag, String pattern, Date d) {
        SimpleDateFormat f = new SimpleDateFormat(pattern, Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(tag, f.format(d).getBytes(StandardCharsets.US_ASCII));
    }

    static byte[] create(KeyPair kp, String cn) throws Exception {
        byte[] sha256Rsa = tlv(0x30, new byte[]{0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b}, new byte[]{0x05, 0x00});
        byte[] name = tlv(0x30, tlv(0x31, tlv(0x30, new byte[]{0x06, 0x03, 0x55, 0x04, 0x03}, tlv(0x0c, cn.getBytes(StandardCharsets.UTF_8)))));
        long now = System.currentTimeMillis();
        byte[] validity = tlv(0x30,
                time(0x17, "yyMMddHHmmss'Z'", new Date(now - 86400000L)),
                time(0x18, "yyyyMMddHHmmss'Z'", new Date(now + 30L * 365 * 86400000L)));
        byte[] serial = tlv(0x02, new BigInteger(63, new SecureRandom()).add(BigInteger.ONE).toByteArray());
        byte[] version = tlv(0xa0, tlv(0x02, new byte[]{0x02}));
        byte[] tbs = tlv(0x30, version, serial, sha256Rsa, name, validity, name, kp.getPublic().getEncoded());
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(kp.getPrivate());
        s.update(tbs);
        byte[] sig = s.sign();
        byte[] bits = new byte[sig.length + 1];
        System.arraycopy(sig, 0, bits, 1, sig.length);
        return tlv(0x30, tbs, sha256Rsa, tlv(0x03, bits));
    }

    private SelfCert() {}
}
