package com.alessandro.subcuffie;

import android.content.Context;
import android.os.Build;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.concurrent.TimeUnit;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;

/** Wireless-ADB client identity (RSA key + self-signed cert) persisted in the app's private files. */
final class AdbManager extends AbsAdbConnectionManager {
    private static AdbManager instance;
    private final PrivateKey key;
    private final Certificate cert;

    static synchronized AdbManager get(Context c) throws Exception {
        if (instance == null) instance = new AdbManager(c.getApplicationContext());
        return instance;
    }

    private AdbManager(Context c) throws Exception {
        setApi(Build.VERSION.SDK_INT);
        setTimeout(10, TimeUnit.SECONDS);
        File kf = new File(c.getFilesDir(), "adb_key.pk8");
        File cf = new File(c.getFilesDir(), "adb_cert.der");
        CertificateFactory certF = CertificateFactory.getInstance("X.509");
        if (kf.exists() && cf.exists()) {
            key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(kf.toPath())));
            cert = certF.generateCertificate(new ByteArrayInputStream(Files.readAllBytes(cf.toPath())));
        } else {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            java.security.KeyPair kp = g.generateKeyPair();
            byte[] der = SelfCert.create(kp, "Sub Cuffie");
            key = kp.getPrivate();
            cert = certF.generateCertificate(new ByteArrayInputStream(der));
            try (FileOutputStream o = new FileOutputStream(kf)) { o.write(key.getEncoded()); }
            try (FileOutputStream o = new FileOutputStream(cf)) { o.write(der); }
        }
    }

    @Override protected PrivateKey getPrivateKey() { return key; }
    @Override protected Certificate getCertificate() { return cert; }
    @Override protected String getDeviceName() { return "SubCuffie"; }
}
