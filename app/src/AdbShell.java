package dev.phoneswitch.app;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/** A minimal adb client: runs one command as the shell user through this phone's own wireless debugging. */
final class AdbShell {
    private static final int CNXN = 0x4e584e43, STLS = 0x534c5453, OPEN = 0x4e45504f, OKAY = 0x59414b4f, WRTE = 0x45545257, CLSE = 0x45534c43;
    private static final int MAX = 256 * 1024;

    private DataInputStream in;
    private OutputStream out;
    private int command, arg0;
    private byte[] data;

    static String run(int port, File key, File cert, String shell) throws IOException, GeneralSecurityException {
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            plain.setSoTimeout(60000);
            AdbShell a = new AdbShell();
            a.in = new DataInputStream(plain.getInputStream());
            a.out = plain.getOutputStream();
            a.send(CNXN, 0x01000001, MAX, "host::\0");
            a.expect(STLS);
            a.send(STLS, 0x01000000, 0, "");
            try (SSLSocket tls = (SSLSocket) context(key, cert).getSocketFactory().createSocket(plain, "127.0.0.1", port, true)) {
                tls.setEnabledProtocols(new String[] {"TLSv1.3"});
                tls.startHandshake();
                a.in = new DataInputStream(tls.getInputStream());
                a.out = tls.getOutputStream();
                a.expect(CNXN); // comes only when the phone knows our key
                a.send(OPEN, 1, 0, "shell:" + shell + "\0");
                ByteArrayOutputStream text = new ByteArrayOutputStream();
                while (true) {
                    a.read();
                    if (a.command == CLSE) return text.toString(StandardCharsets.UTF_8);
                    if (a.command != WRTE) continue;
                    text.write(a.data);
                    a.send(OKAY, 1, a.arg0, "");
                }
            }
        }
    }

    /** True when wireless debugging listens on this port. */
    static boolean answers(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 300);
            s.setSoTimeout(1000);
            AdbShell a = new AdbShell();
            a.in = new DataInputStream(s.getInputStream());
            a.out = s.getOutputStream();
            a.send(CNXN, 0x01000001, MAX, "host::\0");
            a.expect(STLS);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void send(int command, int arg0, int arg1, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        int sum = 0;
        for (byte b : body) sum += b & 255;
        ByteBuffer m = ByteBuffer.allocate(24 + body.length).order(ByteOrder.LITTLE_ENDIAN);
        m.putInt(command).putInt(arg0).putInt(arg1).putInt(body.length).putInt(sum).putInt(~command).put(body);
        out.write(m.array());
        out.flush();
    }

    private void read() throws IOException {
        byte[] head = new byte[24];
        in.readFully(head);
        ByteBuffer m = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        command = m.getInt();
        arg0 = m.getInt();
        m.getInt();
        int size = m.getInt();
        if (size < 0 || size > MAX) throw new IOException("bad adb message");
        data = new byte[size];
        in.readFully(data);
    }

    private void expect(int wanted) throws IOException {
        read();
        if (command != wanted) throw new IOException("unexpected adb answer " + Integer.toHexString(command));
    }

    private static SSLContext context(File keyFile, File certFile) throws IOException, GeneralSecurityException {
        String pem = new String(Files.readAllBytes(keyFile.toPath()), StandardCharsets.US_ASCII).replaceAll("-----[^-]+-----|\\s", "");
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(Files.readAllBytes(certFile.toPath())));
        KeyManager mine = new X509ExtendedKeyManager() { // always our key, whatever issuers adbd lists
            @Override public String chooseClientAlias(String[] types, Principal[] issuers, Socket s) { return "adb"; }
            @Override public String[] getClientAliases(String type, Principal[] issuers) { return new String[] {"adb"}; }
            @Override public X509Certificate[] getCertificateChain(String alias) { return new X509Certificate[] {cert}; }
            @Override public PrivateKey getPrivateKey(String alias) { return key; }
            @Override public String chooseServerAlias(String type, Principal[] issuers, Socket s) { return null; }
            @Override public String[] getServerAliases(String type, Principal[] issuers) { return null; }
        };
        TrustManager any = new X509TrustManager() { // adbd has a throwaway certificate; the address is loopback and no secrets are sent
            @Override public void checkClientTrusted(X509Certificate[] c, String t) { }
            @Override public void checkServerTrusted(X509Certificate[] c, String t) { }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext c = SSLContext.getInstance("TLSv1.3");
        c.init(new KeyManager[] {mine}, new TrustManager[] {any}, null);
        return c;
    }
}
