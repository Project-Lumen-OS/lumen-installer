// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer.test;

import org.lumen.installer.core.ActionGate;
import org.lumen.installer.core.AdbShell;
import org.lumen.installer.core.AvbTail;
import org.lumen.installer.core.Bytes;
import org.lumen.installer.core.Catalog;
import org.lumen.installer.core.Engine;
import org.lumen.installer.core.Host;
import org.lumen.installer.core.InstallStep;
import org.lumen.installer.core.Json;
import org.lumen.installer.core.Msg;
import org.lumen.installer.core.Props;
import org.lumen.installer.core.Release;
import org.lumen.installer.core.ReleaseChannel;
import org.lumen.installer.core.Root;
import org.lumen.installer.core.StepStatus;
import org.lumen.installer.core.StockUpdate;
import org.lumen.installer.core.StockVerdict;
import org.lumen.installer.core.Task;
import org.lumen.installer.core.TrialState;
import org.lumen.download.ParallelDownload;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Host tests of Lumen Installer: the core classes, the real root script on a fake projector, and the whole engine
 * against a fake GitHub (fake_github.py). Run by test/run.sh, which makes the test keys and starts the server.
 */
public final class LiTests {
    static int passed, failed;
    static final List<String> failures = new ArrayList<>();
    static File TMP, GH;
    static int PORT;
    static String SCRIPT, APP, AVBTOOL;
    static KeyPair OTA, OTA2, AVB;
    static X509Certificate OTA_CERT, OTA2_CERT;
    static String AVB_PEM;
    static File IMG_PLAIN, IMG_HANDOVER, IMG_FOOTER;
    /** the catalog of recorded releases (test/fixtures/catalog-v3.json, made by lumen-os): real
     *  addresses and certificates; CAT is the catalog the fake GitHub serves now (its addresses, the test OTA cert) */
    static String CAT_REAL;
    static Map<String, Object> CAT;
    static KeyPair IDX, IDX2;
    static X509Certificate IDX_CERT, IDX2_CERT;
    static String OTA_PEM;
    static final byte[] SALT = Bytes.unhex("5a17c0ffee5a17c0ffee5a17c0ffee5a17c0ffee5a17c0ffee5a17c0ffee5a17");

    interface T { void run() throws Exception; }

    /** LI_ONLY=prefix[,prefix...]: only the tests whose names start so (the mutants of one area judged by its own tests,
     *  e.g. LI_ONLY="replace:,next:,script: replace,buttons:" python3 test/mutate.py keep_...) */
    static final String[] ONLY = System.getenv("LI_ONLY") == null || System.getenv("LI_ONLY").isEmpty() ? null
            : System.getenv("LI_ONLY").split(",");

    static void test(String name, T t) {
        if (ONLY != null && Arrays.stream(ONLY).noneMatch(name::startsWith)) return;
        int before = failed;
        try {
            t.run();
        } catch (Throwable e) {
            fail(name + ": exception " + e);
            e.printStackTrace(System.out);
        }
        if (failed == before) { passed++; System.out.println("ok   " + name); }
        else System.out.println("FAIL " + name);
    }

    static void fail(String s) { failed++; failures.add(s); System.out.println("     " + s); }

    static void check(boolean c, String what) { if (!c) fail(what); }

    /** how often a text holds {@code sub} */
    static int count(String s, String sub) {
        int n = 0;
        for (int i = s.indexOf(sub); i >= 0; i = s.indexOf(sub, i + sub.length())) n++;
        return n;
    }

    static int matches(String s, String regex) {
        int n = 0;
        for (Matcher m = Pattern.compile(regex).matcher(s); m.find(); ) n++;
        return n;
    }

    static String env(String k) {
        String v = System.getenv(k);
        if (v == null || v.isEmpty()) throw new IllegalStateException("missing env " + k);
        return v;
    }

    // ------------------------------------------------------------------------------------------- keys
    static KeyPair pair(File pk8) throws Exception {
        PrivateKey priv = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(pk8.toPath())));
        RSAPrivateCrtKey c = (RSAPrivateCrtKey) priv;
        return new KeyPair(KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(c.getModulus(), c.getPublicExponent())), priv);
    }

    static X509Certificate cert(File pem) throws Exception {
        return Release.certs(Collections.singletonList(Files.readAllBytes(pem.toPath()))).get(0);
    }

    static byte[] sign(KeyPair k, byte[] data) throws Exception {
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(k.getPrivate());
        s.update(data);
        return s.sign();
    }

    // ------------------------------------------------------------------------------------------- processes
    static String run(File dir, String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        if (dir != null) pb.directory(dir);
        Process p = pb.start();
        byte[] out = Bytes.read(p.getInputStream(), 64 << 20);
        int rc = p.waitFor();
        String o = Bytes.utf8(out);
        if (rc != 0) throw new IOException(String.join(" ", cmd) + " -> rc " + rc + "\n" + o);
        return o;
    }

    static void avbVerify(File imageWithFooter) throws Exception {
        File d = new File(TMP, "avbverify");
        d.mkdirs();
        File sys = new File(d, "system.img");   // avbtool looks the hashtree partition up as <name>.img next to it
        sys.delete();
        Files.createLink(sys.toPath(), imageWithFooter.toPath());
        String o = run(null, "python3", AVBTOOL, "verify_image", "--image", sys.getAbsolutePath());
        check(o.contains("Verifying image") && !o.toLowerCase().contains("error"), "avbtool verify_image: " + o);
        String info = run(null, "python3", AVBTOOL, "info_image", "--image", sys.getAbsolutePath());
        check(Pattern.compile("Partition Name:\\s+system\\n").matcher(info).find() && info.contains("SHA256_RSA4096"), "avbtool info_image: " + info);
        sys.delete();
    }

    static File randomFile(File f, long n, long seed) throws IOException {
        Random r = new Random(seed);
        byte[] b = new byte[(int) Math.min(n, 1 << 20)];
        try (RandomAccessFile o = new RandomAccessFile(f, "rw")) {
            o.setLength(0);
            long left = n;
            while (left > 0) {
                r.nextBytes(b);
                int k = (int) Math.min(b.length, left);
                o.write(b, 0, k);
                left -= k;
            }
        }
        return f;
    }

    // ------------------------------------------------------------------------------------------- erofs images
    static File erofs(String name, boolean handover) throws Exception {
        File src = new File(TMP, "src_" + name);
        new File(src, "system/etc/init").mkdirs();
        new File(src, "system/app/Big").mkdirs();
        new File(src, "system/etc/many").mkdirs();
        Bytes.writeFile(new File(src, "system/build.prop"), Bytes.utf8("ro.lumen.version=1.0.9\nro.lumen.device=goat_elegant\n"));
        Bytes.writeFile(new File(src, "system/etc/init/lumen_ota.rc"), Bytes.utf8("service x /system/bin/true\n"));
        randomFile(new File(src, "system/app/Big/Big.apk"), 5L << 20, 7);
        for (int i = 0; i < 300; i++) Bytes.writeFile(new File(src, String.format("system/etc/many/file_with_a_long_name_%03d.txt", i)), Bytes.utf8("x" + i));
        if (handover) {
            new File(src, "system/priv-app/LumenDsuInstall").mkdirs();
            Bytes.writeFile(new File(src, "system/priv-app/LumenDsuInstall/LumenDsuInstall.apk"), Bytes.utf8("PK"));
            Bytes.writeFile(new File(src, "system/etc/init/lumen_dsu_install.rc"), Bytes.utf8("on property:ro.gsid.image_running=1\n"));
        }
        File img = new File(TMP, name + ".img");
        run(null, "mkfs.erofs", "-zlz4hc", "-T", "1230768000", "-U", "039793e0-1ab1-41b4-8a93-aafc21d47587",
                img.getAbsolutePath(), src.getAbsolutePath());
        if (img.length() % 4096 != 0) throw new IOException("mkfs.erofs image not 4 KiB aligned");
        return img;
    }

    // ------------------------------------------------------------------------------------------- fake GitHub
    static String base() { return "http://127.0.0.1:" + PORT + "/Project-Lumen-OS/lumen-os/releases/download/"; }

    /** a catalog row under another model code: its code, its match rules and config file name the new one */
    static void recode(Map<String, Object> e, String code) {
        String old = (String) e.get("model");
        e.putAll(ixMap(toJson(e).replace("\"" + old + "\"", "\"" + code + "\"").replace("/" + old + "/", "/" + code + "/")));
    }

    static void resetServer() throws Exception {
        File[] l = GH.listFiles();
        if (l != null) for (File f : l) rm(f);
        faults("{}");
        CAT = ixMap(testCatalogBase());
        publishCatalog();
    }

    // ------------------------------------------------------------------------------------------- the catalog
    static String catalogUrl() { return "http://127.0.0.1:" + PORT + "/Project-Lumen-OS/lumen-installer/releases/download/index/" + Engine.CATALOG_NAME; }

    static String jsonStr(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    /** the catalog as JSON text (keys in their order), for catalogs a test changes */
    @SuppressWarnings("unchecked")
    static String toJson(Object o) {
        if (o == null) return "null";
        if (o instanceof String) return jsonStr((String) o);
        if (o instanceof Boolean || o instanceof Json.Number || o instanceof Number) return o.toString();
        StringBuilder b = new StringBuilder();
        if (o instanceof Map) {
            b.append('{');
            for (Map.Entry<String, Object> e : ((Map<String, Object>) o).entrySet()) {
                if (b.length() > 1) b.append(", ");
                b.append(jsonStr(e.getKey())).append(": ").append(toJson(e.getValue()));
            }
            return b.append('}').toString();
        }
        b.append('[');
        for (Object x : (List<Object>) o) { if (b.length() > 1) b.append(", "); b.append(toJson(x)); }
        return b.append(']').toString();
    }

    /** the catalog built from the recorded releases, every address on the fake GitHub, every model certificate = the
     *  test OTA cert */
    static String testCatalogBase() {
        String j = CAT_REAL.replace("https://github.com/", "http://127.0.0.1:" + PORT + "/");
        return j.replaceAll("\"-----BEGIN CERTIFICATE-----[^\"]*\"", Matcher.quoteReplacement(jsonStr(OTA_PEM)));
    }

    /** the catalog served now (changed by publish and by the tests) */
    static String testCatalogJson() { return toJson(CAT); }

    @SuppressWarnings("unchecked")
    static Map<String, Object> ixMap(String json) { return (Map<String, Object>) Json.parse(json); }

    @SuppressWarnings("unchecked")
    static List<Object> models(Map<String, Object> c) { return (List<Object>) c.get("models"); }

    @SuppressWarnings("unchecked")
    static Map<String, Object> ixEntry(Map<String, Object> c, String code) {
        for (Object e : models(c)) if (code.equals(((Map<String, Object>) e).get("model"))) return (Map<String, Object>) e;
        throw new IllegalArgumentException("no " + code);
    }

    /** a catalog's stock line of a model, made writable */
    @SuppressWarnings("unchecked")
    static Map<String, Object> ixStock(Map<String, Object> c, String code, String version) {
        for (Object s : (List<Object>) ixEntry(c, code).get("stock")) if (version.equals(((Map<String, Object>) s).get("version"))) return (Map<String, Object>) s;
        throw new IllegalArgumentException("no " + code + " " + version);
    }

    @SuppressWarnings("unchecked")
    static List<Object> ixBuilds(Map<String, Object> c, String code) { return (List<Object>) ixEntry(c, code).get("builds"); }

    /** the build of this channel of a model (writable), null = none */
    @SuppressWarnings("unchecked")
    static Map<String, Object> ixBuild(Map<String, Object> c, String code, ReleaseChannel ch) {
        for (Object b : ixBuilds(c, code)) {
            Map<String, Object> m = (Map<String, Object>) b;
            if ((ch == ReleaseChannel.BETA ? "beta" : "stable").equals(m.get("channel"))) return m;
        }
        return null;
    }

    /** drop a model's build of this channel from the catalog served now */
    static void dropBuild(String code, ReleaseChannel ch) throws Exception {
        ixBuilds(CAT, code).remove(ixBuild(CAT, code, ch));
        publishCatalog();
    }

    static void publishCatalog() throws Exception { publishCatalog(testCatalogJson(), IDX); }

    /** put a catalog (+ its signature with key k) where the app downloads it from */
    static void publishCatalog(String json, KeyPair k) throws Exception {
        File d = new File(GH, "index");
        d.mkdirs();
        byte[] b = Bytes.utf8(json);
        Bytes.writeFile(new File(d, Engine.CATALOG_NAME), b);
        Bytes.writeFile(new File(d, Engine.CATALOG_NAME + ".sig"), sign(k, b));
    }

    static Catalog testCatalog() throws Exception {
        byte[] b = Bytes.utf8(testCatalogJson());
        return Catalog.parse(b, sign(IDX, b), Collections.singletonList(IDX_CERT), true);
    }

    static Catalog realCatalog() throws Exception {
        byte[] b = Bytes.utf8(CAT_REAL);
        return Catalog.parse(b, sign(IDX, b), Collections.singletonList(IDX_CERT));
    }

    static void rm(File f) {
        File[] l = f.listFiles();
        if (l != null) for (File c : l) rm(c);
        f.delete();
    }

    static void faults(String json) throws IOException { Bytes.writeFile(new File(GH, "_faults.json"), Bytes.utf8(json)); }

    static List<String> requests() throws IOException {
        File f = new File(GH, "_requests.log");
        if (!f.exists()) return new ArrayList<>();
        List<String> out = new ArrayList<>();
        for (String s : Bytes.utf8(Bytes.readFile(f, 16 << 20)).split("\n")) if (!s.isEmpty()) out.add(s);
        return out;
    }

    static void resetRequests() { new File(GH, "_requests.log").delete(); }

    /** every request so far was for the catalog (index/catalog-v2.json and its .sig) */
    static boolean onlyCatalogRequested() throws IOException {
        for (String r : requests()) if (!r.contains("/lumen-installer/releases/download/index/" + Engine.CATALOG_NAME) && !r.contains("/cdn/index/" + Engine.CATALOG_NAME)) return false;
        return true;
    }

    /** the start of every range request of name after the size probe (bytes=0-0), in the order asked */
    static List<Long> rangeStarts(String name) throws IOException {
        List<Long> out = new ArrayList<>();
        for (String q : requests()) {
            int i = q.lastIndexOf(" bytes=");
            if (q.contains("/cdn/") && q.contains(name) && i > 0 && !q.endsWith("bytes=0-0"))
                out.add(Long.parseLong(q.substring(i + " bytes=".length(), q.indexOf('-', i))));
        }
        return out;
    }

    /** the missing ranges a partial download saved ({@code <file>.part.state}: four header lines, then "pos end") */
    static List<long[]> savedMissing(File img) throws IOException {
        String[] l = Bytes.utf8(Files.readAllBytes(ParallelDownload.state(img).toPath())).split("\n");
        List<long[]> out = new ArrayList<>();
        for (int i = 4; i < l.length; i++) {
            String[] a = l[i].trim().split(" ");
            if (a.length == 2) out.add(new long[] { Long.parseLong(a[0]), Long.parseLong(a[1]) });
        }
        return out;
    }

    static boolean imageRequested() throws IOException {
        for (String r : requests()) if ((r.contains("-nogms-system.img") || r.contains("system_dsu.img")) && !r.endsWith("bytes=0-0")) return true;   // the size probe is not a download
        return false;
    }

    /** what a test publishes: the release files on the fake GitHub, and the build in the catalog */
    static final class Pub {
        KeyPair sumsKey = OTA;
        String version = "1.0.9", sumsName, catalogSha;
        Long catalogSize;
        Boolean install;
        List<String> vendorOk;
        boolean tamperSums;
    }

    /** the tag folder and the file name of a release download URL (".../releases/download/<tag>/<name>") */
    static String[] tagName(String url) {
        String p = url.substring(url.indexOf("/releases/download/") + "/releases/download/".length());
        int i = p.indexOf('/');
        return new String[] { p.substring(0, i), p.substring(i + 1) };
    }

    /** a model's build: the model code and the channel (HB() = the HB stable build, HB().asBeta() its beta) */
    static final class Tgt {
        final String code;
        final ReleaseChannel ch;
        Tgt(String code, ReleaseChannel ch) { this.code = code; this.ch = ch; }
        Tgt asBeta() { return new Tgt(code, ReleaseChannel.BETA); }
    }

    /** Put a build into the catalog served now: every model whose build of this channel comes from the same release
     *  gets the new version, file, size and sha256 (with p.vendorOk its stock narrowed to the model's own versions, a
     *  model left without builds leaves the catalog). The image URL of the build. */
    @SuppressWarnings("unchecked")
    static String catalogBuild(Tgt t, File image, Pub p) throws Exception {
        Map<String, Object> b0 = ixBuild(CAT, t.code, t.ch);
        if (b0 == null) throw new IllegalArgumentException("no " + t.ch + " build of " + t.code);
        String oldUrl = (String) b0.get("image"), oldV = (String) b0.get("version");
        String url = oldUrl.replace(oldV, p.version);
        String[] tn = tagName(url);
        String sha = Bytes.sha256File(image, null, null);
        for (java.util.Iterator<Object> mi = models(CAT).iterator(); mi.hasNext(); ) {
            Map<String, Object> e = (Map<String, Object>) mi.next();
            List<Object> bl = (List<Object>) e.get("builds");
            for (java.util.Iterator<Object> bi = bl.iterator(); bi.hasNext(); ) {
                Map<String, Object> b = (Map<String, Object>) bi.next();
                if (!oldUrl.equals(b.get("image"))) continue;
                b.put("version", p.version);
                b.put("image", url);
                b.put("size", p.catalogSize != null ? p.catalogSize : (Long) image.length());
                b.put("sha256", p.catalogSha != null ? p.catalogSha : sha);
                b.put("sums", url.substring(0, url.lastIndexOf('/') + 1) + "SHA256SUMS");
                if (p.install != null) b.put("install", p.install);
                if (p.vendorOk != null) {
                    List<Object> st = new ArrayList<>();
                    for (Object s : (List<Object>) e.get("stock")) {
                        Object v = ((Map<String, Object>) s).get("version");
                        if (p.vendorOk.contains(v)) st.add(v);
                    }
                    if (st.isEmpty()) bi.remove(); else b.put("stock", st);
                }
            }
            if (bl.isEmpty()) mi.remove();
        }
        return url;
    }

    /** Publish a build on the fake GitHub (image, SHA256SUMS + sig) and in the catalog it serves. */
    static void publish(Tgt t, File image, Pub p) throws Exception {
        String url = catalogBuild(t, image, p);
        String[] tn = tagName(url);
        File rel = new File(GH, tn[0]);
        rel.mkdirs();
        Files.copy(image.toPath(), new File(rel, tn[1]).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        String sums = Bytes.sha256File(image, null, null) + "  " + (p.sumsName != null ? p.sumsName : tn[1]) + "\n";
        byte[] sb = Bytes.utf8(sums);
        byte[] ssig = sign(p.sumsKey, sb);
        if (p.tamperSums) sb = Bytes.utf8(sums.replace(sums.substring(0, 4), "0000"));
        Bytes.writeFile(new File(rel, "SHA256SUMS"), sb);
        Bytes.writeFile(new File(rel, "SHA256SUMS.sig"), ssig);
        publishCatalog();
        new File(GH, "_requests.log").delete();
    }

    /** the HB beta of the choice tests: 1.0.10-beta8 */
    static Pub beta8() {
        Pub b = new Pub();
        b.version = "1.0.10-beta8";
        return b;
    }

    /** the HB stable 1.0.9 and the HB beta 1.0.10-beta8 side by side */
    static void publishBoth() throws Exception {
        publish(HB(), IMG_PLAIN, new Pub());
        publish(HB().asBeta(), IMG_HANDOVER, beta8());
    }

    // ------------------------------------------------------------------------------------------- engine
    static final class Rec implements Engine.Listener {
        final List<Msg> msgs = new ArrayList<>();
        final List<String[]> args = new ArrayList<>();
        final List<String> log = new ArrayList<>();
        final StepStatus[] steps = new StepStatus[5];
        @Override public void step(InstallStep s, StepStatus st) { steps[s.ordinal()] = st; }
        @Override public void message(Msg m, String... a) { msgs.add(m); args.add(a); }
        /** download progress calls that carried a speed; a hook on the bytes of each (a test pauses with it) */
        int speeds;
        java.util.function.LongConsumer onBytes;
        @Override public void progress(InstallStep s, long d, long t) { }
        @Override public void progress(InstallStep s, long d, long t, long speed) {
            if (speed > 0) speeds++;
            if (onBytes != null) onBytes.accept(d);
        }
        @Override public void log(String line) { log.add(line); }
        boolean has(Msg m) { return msgs.contains(m); }
        Msg last() { return msgs.isEmpty() ? null : msgs.get(msgs.size() - 1); }
        String argsOf(Msg m) { int i = msgs.lastIndexOf(m); return i < 0 ? "" : String.join("|", args.get(i)); }
        @Override public String toString() { return msgs + " log=" + log; }
    }

    static Engine.Config cfg() {
        Engine.Config c = new Engine.Config();
        c.catalogUrl = catalogUrl();
        c.catalogCerts = Collections.singletonList(IDX_CERT);
        c.allowLocalHttp = true;
        c.retries = 3;
        c.retryDelayMs = 5;
        // the shared parallel download with ranges small enough for the test images, and a short stall limit
        c.download = new ParallelDownload.Tuning(4, 8, 256 << 10, 300, 200, 3000);
        c.avbKey = AVB;
        c.avbSalt = SALT;
        c.rebootWaitMs = 300;
        // the statistics ping before the restart into Lumen OS Live goes to this host only (PingSink), never out
        c.statsUrls = new String[] { PingSink.url() };
        return c;
    }

    /** The statistics server of the tests: takes every ping body, answers 204 (Engine.livePing, LivePing). */
    static final class PingSink {
        static final List<String> BODIES = Collections.synchronizedList(new ArrayList<>());
        static com.sun.net.httpserver.HttpServer srv;

        static synchronized String url() {
            try {
                if (srv == null) {
                    srv = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
                    srv.createContext("/lumen/v1/ping", ex -> {
                        BODIES.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                        ex.sendResponseHeaders(204, -1);
                        ex.close();
                    });
                    srv.start();
                }
                return "http://127.0.0.1:" + srv.getAddress().getPort() + "/lumen/v1/ping";
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        static List<String> take() {
            synchronized (BODIES) {
                List<String> l = new ArrayList<>(BODIES);
                BODIES.clear();
                return l;
            }
        }
    }

    static FakeProjector projector(String name, String model) throws Exception {
        File b = new File(TMP, "case_" + name);
        rm(b);
        b.mkdirs();
        FakeProjector fp = new FakeProjector(b, SCRIPT);
        Map<String, String> p = fp.props;
        String[][] t = {
            { "G0082", "mt9952", "v6.15.58" }, { "G0130", "mt9660", "v6.16.24" }, { "G0111", "mt9681", "v1.2.64" },
            { "G0155", "mt9681", "v1.1.42" }, { "G0058", "mt5889", "v1.7.116" }, { "G0148", "mt9660", "v6.17.12" },
            { "G0118", "mt9660", "v6.17.12" }, { "G0100", "mt9681", "v1.2.64" }, { "H0062", "mt9681", "v1.2.99" },
            { "H0063", "mt9681", "v1.3.38" },
        };
        for (String[] r : t) {
            if (!r[0].equals(model)) continue;
            p.put("ro.boot.xgimi.modelname", r[0]);
            p.put("ro.boot.hardware", r[1]);
            p.put("ro.vendor.build.version.incremental", r[2]);
        }
        boolean hb = "G0130".equals(model) || "G0148".equals(model) || "G0118".equals(model);
        p.put("ro.product.device", hb ? "goat_elegant" : "horse_popular");
        if (hb) {   // the HB stock: its model's product name and the per-model config folders of the 6.17.12 xgimiconfig
            p.put("ro.vendor.xgimi.product.name", "G0148".equals(model) ? "Product_dapengfhm"
                    : "G0118".equals(model) ? "Product_dapenghm" : "Product_dapengse");
            for (String mc : new String[] { "G0130", "G0118", "G0148" }) {
                File cf = new File(fp.root, "mnt/vendor/xgimiconfig/" + mc + "/system.ini");
                cf.getParentFile().mkdirs();
                Bytes.writeFile(cf, Bytes.utf8("[" + mc + "]\n"));
            }
        } else if ("G0082".equals(model)) {
            p.put("ro.vendor.xgimi.product.name", "Product_dapeng");
        }
        p.put("ro.boot.verifiedbootstate", "orange");
        p.put("ro.boot.slot_suffix", "_a");
        p.put("ro.virtual_ab.enabled", "true");
        p.put("ro.build.description", "multi\nline value");
        // the app has verified the catalog once before (its own copy); a check of the download source asks it again
        seed(fp, testCatalogJson());
        return fp;
    }

    static Engine engine(FakeProjector fp, Rec r) { return new Engine(fp, cfg(), r); }

    /** a stock JMGO KD11CN (unlocked: orange): its model in its own property, no XGIMI one, firmware 1.1.52.6 */
    static FakeProjector jmgo(String name) throws Exception {
        FakeProjector fp = projector(name, "KD11CN");
        Map<String, String> p = fp.props;
        p.keySet().removeIf(k -> k.contains("xgimi"));   // a JMGO firmware has no XGIMI property
        p.put("ro.boot.jmgo.device", "KD11CN");
        p.put("ro.product.name", "KD11CN_an64_cd");
        p.put("ro.product.device", "KD11CN");
        p.put("ro.boot.hardware", "mt9952");
        // the stock version in the property the catalog row names (ro.build.version.incremental in these tests: not the
        // one an XGIMI row names, so the app is seen to follow the row)
        p.put("ro.vendor.build.version.incremental", "1.1.52.6-vendor");
        p.put("ro.build.version.incremental", "1.1.52.6");
        p.put("ro.build.fingerprint", "JMGO/KD11CN_an64_cd/KD11CN:14/UQ1A.240105.004.A1/1.1.52.6:userdebug/dev-keys");
        seed(fp, testCatalogJson());
        return fp;
    }

    /** the app's own copy of the catalog: this one, signed with the test list key */
    static void seed(FakeProjector fp, String json) throws Exception {
        byte[] ix = Bytes.utf8(json);
        Bytes.writeFile(new File(fp.files, Engine.CATALOG_NAME), ix);
        Bytes.writeFile(new File(fp.files, Engine.CATALOG_NAME + ".sig"), sign(IDX, ix));
    }

    static void noCache(FakeProjector fp) {
        new File(fp.files, Engine.CATALOG_NAME).delete();
        new File(fp.files, Engine.CATALOG_NAME + ".sig").delete();
    }

    static Tgt Z9X() { return new Tgt("G0082", ReleaseChannel.STABLE); }
    static Tgt HB() { return new Tgt("G0130", ReleaseChannel.STABLE); }
    /** The trial model of the in-place reinstall cases: one image for three model codes. */
    static Tgt TRIAL() { return HB(); }
    static Catalog.Entry entry(String code) throws Exception { return testCatalog().find(code); }

    // =========================================================================================== main
    public static void main(String[] a) throws Exception {
        TMP = new File(env("LI_TMP"));
        GH = new File(env("LI_GH_ROOT"));
        PORT = Integer.parseInt(env("LI_PORT"));
        SCRIPT = env("LI_SCRIPT");
        APP = env("LI_APP");
        AVBTOOL = env("LI_AVBTOOL");
        OTA = pair(new File(env("LI_OTA_KEY")));
        OTA_CERT = cert(new File(env("LI_OTA_CERT")));
        OTA2 = pair(new File(env("LI_OTA2_KEY")));
        OTA2_CERT = cert(new File(env("LI_OTA2_CERT")));
        AVB = pair(new File(env("LI_AVB_KEY_DER")));
        AVB_PEM = env("LI_AVB_KEY_PEM");
        OTA_PEM = Bytes.utf8(Files.readAllBytes(new File(env("LI_OTA_CERT")).toPath()));
        IDX = pair(new File(env("LI_INDEX_KEY")));
        IDX_CERT = cert(new File(env("LI_INDEX_CERT")));
        IDX2 = OTA2;
        IDX2_CERT = OTA2_CERT;
        CAT_REAL = Bytes.utf8(Files.readAllBytes(new File(env("LI_CATALOG_SRC")).toPath()));
        resetServer();
        IMG_PLAIN = erofs("plain", false);
        IMG_HANDOVER = erofs("handover", true);
        IMG_FOOTER = withFooter(IMG_PLAIN, "footer");

        unitTests();
        scriptTests();
        flowTests();
        appUpdateTests();
        noContactTests();
        versionsTests();
        String real = System.getenv("LI_REAL_IMAGE");
        if (real != null && !real.isEmpty()) realImageTest(new File(real), System.getenv().getOrDefault("LI_REAL_MODEL", "G0155"),
                "stable".equals(System.getenv("LI_REAL_CHANNEL")) ? ReleaseChannel.STABLE : ReleaseChannel.BETA);
        else System.out.println("skip real-image test (LI_REAL_IMAGE not set)");

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        for (String f : failures) System.out.println("  - " + f);
        System.exit(failed == 0 ? 0 : 1);
    }

    /** a copy of the image with its own AVB hashtree footer (avbtool, another key), as a release's trial image that
     *  already carries one (the RS30's system_dsu.img) */
    static File withFooter(File img, String name) throws Exception {
        File out = new File(TMP, name + ".img");
        Files.copy(img.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        run(null, "python3", AVBTOOL, "add_hashtree_footer", "--image", out.getAbsolutePath(), "--partition_name", "system",
                "--do_not_generate_fec", "--hash_algorithm", "sha256", "--algorithm", "SHA256_RSA4096", "--key", AVB_PEM);
        if (out.length() % 4096 != 0) throw new IOException("footer image not 4 KiB aligned");
        return out;
    }

    // =========================================================================================== app update (1.0.6)
    static final String UPD = "org.lumen.updater";
    static final String SIGNER = "3a741e26026295ba510b6135b98294198013e271b8916db50a80a45be6fd76d2";
    static final String OTHER_SIGNER = "9eaca977d74fd750c0ed1f6d4e89579cb93dcc2354eae83d60f9d4694da6ab4d";
    static final List<String> B56 = Arrays.asList("1.0.10-beta5", "1.0.10-beta6");

    /** Publish an app file on the fake GitHub (tag x50-1.0.10-beta7) and the list's row for it on model code; the row
     *  names rowSha (null: the file's own sha256). The row as it is in the list. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> publishApp(String code, byte[] file, long rowCode, String rowSha, List<String> lumen) throws Exception {
        File rel = new File(GH, "x50-1.0.10-beta7");
        rel.mkdirs();
        String name = "lumen-updater-x50-1.0.10-beta7.apk";
        Bytes.writeFile(new File(rel, name), file);
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("package", UPD);
        row.put("version_code", (Long) rowCode);
        row.put("apk", base() + "x50-1.0.10-beta7/" + name);
        row.put("size", (Long) (long) file.length);
        row.put("sha256", rowSha != null ? rowSha : Bytes.sha256Hex(file));
        row.put("signer", SIGNER);
        row.put("lumen", new ArrayList<Object>(lumen));
        List<Object> rows = new ArrayList<>();
        rows.add(row);
        ixEntry(CAT, code).put("app_updates", rows);
        publishCatalog();
        return row;
    }

    /** an installed Lumen OS on model code: this version, its update app at version code installed (0: none) */
    static FakeProjector lumenUnit(String name, String code, String version, long installed, String signers) throws Exception {
        FakeProjector fp = projector(name, code);
        fp.props.put("ro.lumen.version", version);
        if (installed > 0) fp.apps.put(UPD, new Host.App(UPD, installed, signers));
        return fp;
    }

    static boolean apkRequested() throws IOException {
        for (String r : requests()) if (r.contains(".apk")) return true;
        return false;
    }

    /** the card Firmware versions: the detection carries the rows of lumen-about, read as an ordinary app reads them
     *  (properties, the model's own config files, the platform file, the kernel), never root */
    static void versionsTests() throws Exception {
        test("versions: the stock Z9X shows every firmware part it names, the same rows as the About page of Lumen OS", () -> {
            FakeProjector fp = projector("versions_z9x", "G0082");
            Map<String, String> p = fp.props;
            p.put("ro.vendor.build.version.incremental", "v6.15.62");
            p.put("ro.vendor.build.date", "Wed Mar 25 15:55:23 HKT 2026");
            p.put("ro.build.version.release", "14");
            p.put("ro.build.version.security_patch", "2025-07-05");
            p.put("ro.bootloader", "01.01.260325");
            p.put("ro.xgimi.gmui.version", "6.17.200.03");
            p.put("persist.xgimi.rc.version", "B940D_CY06_CY_V1.0.3");
            File dlp = new File(fp.root, "mnt/vendor/xgimiconfig/G0082/dlp/dlp.ini");
            dlp.getParentFile().mkdirs();
            Bytes.writeFile(dlp, Bytes.utf8("# EN_DLP_TI3436 = 9\n# EN_DLP_TI8445 = 13\nDlpType = 13;\n"));
            File vt = new File(fp.root, "vendor/etc/version.txt");
            vt.getParentFile().mkdirs();
            Bytes.writeFile(vt, Bytes.utf8("export VERSION := t-apollo-mp-2101-cnu-mt9681-55-001-55\n"));
            Engine.Detection d = engine(fp, new Rec()).detect();
            StringBuilder b = new StringBuilder();
            for (org.lumen.about.AboutRow r : org.lumen.about.AboutRows.versions(d.facts, LiTests::rowText, true)) {
                b.append(r.key).append('=').append(r.summary).append('\n');
            }
            check(b.toString().equals("lumen_xgimi_firmware=V6.15.62 from 2026-03-25\nlumen_android=14, security update 2025-07-05\n"
                    + "lumen_kernel=5.15.167\nlumen_boot_loader=01.01.260325\nlumen_gmui=GMUI 6.17.200.03\n"
                    + "lumen_platform=t-apollo-mp-2101-cnu-mt9681-55-001-55\nlumen_dlp_controller=Texas Instruments\n"
                    + "lumen_remote=B940D, firmware 1.0.3\n"), "rows:\n" + b);
            check(fp.rootActions.isEmpty(), "no root for the versions: " + fp.rootActions);
        });
        test("versions: an unreadable config, an unknown model code and a placeholder boot loader give no row, nothing fails", () -> {
            FakeProjector fp = projector("versions_hb", "G0130");
            fp.props.put("ro.bootloader", "123456789");
            fp.kernel = "";
            Engine.Detection d = engine(fp, new Rec()).detect();
            StringBuilder b = new StringBuilder();
            for (org.lumen.about.AboutRow r : org.lumen.about.AboutRows.versions(d.facts, LiTests::rowText, true)) b.append(r.key).append(' ');
            check(b.toString().equals("lumen_xgimi_firmware "), "rows: " + b);
            FakeProjector none = projector("versions_none", "X0000");
            Engine.Detection n = engine(none, new Rec()).detect();
            check(org.lumen.about.AboutRows.versions(n.facts, LiTests::rowText, true).isEmpty(), "no model code: no card");
        });
        test("versions: the FPGA and DLP controller firmware the projector HAL names, without root, and nothing it does not name", () -> {
            FakeProjector fp = projector("versions_x50", "G0111");
            File dlp = new File(fp.root, "mnt/vendor/xgimiconfig/G0111/dlp/dlp.ini");
            dlp.getParentFile().mkdirs();
            Bytes.writeFile(dlp, Bytes.utf8("# EN_DLP_TI8445 = 13\nDlpType = 13;\n#E_FPGA_DEV_TYPE_NONE = 0,\n#E_FPGA_DEV_TYPE_160T = 3,\nextFPGAType = 3;\n"));
            fp.dlpImage = "CRISubType:255,ext-fpga version:1.3.5.8 flash version:9.4.128";
            check(fpgaRow(engine(fp, new Rec()).detect()).equals("160T, firmware 1.3.5.8"), "with the HAL line: " + fpgaRow(engine(fp, new Rec()).detect()));
            check(fp.rootActions.isEmpty(), "no root for the FPGA firmware: " + fp.rootActions);
            fp.dlpImage = null;
            check(fpgaRow(engine(fp, new Rec()).detect()).equals("160T"), "no HAL: the type alone");
            fp.dlpImage = "CRISubType:255,flash version:9.4.128";
            check(fpgaRow(engine(fp, new Rec()).detect()).equals("160T"), "a line without an FPGA version: the type alone");
            FakeProjector t = projector("versions_titan_max", "H0063");
            File td = new File(t.root, "mnt/vendor/xgimiconfig/H0063/dlp/dlp.ini");
            td.getParentFile().mkdirs();
            Bytes.writeFile(td, Bytes.utf8("# EN_DLP_TI6540 = 11\n# EN_DLP_TI8445 = 13\nDlpType = 13;\n#E_FPGA_DEV_TYPE_160T = 3,\nextFPGAType = 3;\n"));
            Bytes.writeFile(new File(t.root, "mnt/vendor/xgimiconfig/H0063/dlp/DlpFlashImageInfo.ini"),
                    Bytes.utf8("[DLP_UPGRADE_IMAGE_INFO]\nDlpFlashImageVersion = 9.3.63;\n"));
            // the part is model data, never the app's: the row of the unit's own model code in the signed catalog (the
            // fixture's releases give the H0063 no row: no row, no part, the maker the config names)
            check(dlpRow(engine(t, new Rec()).detect()).equals("Texas Instruments, firmware 9.3.63"),
                    "TITAN Noir Max without a catalog row: the maker: " + dlpRow(engine(t, new Rec()).detect()));
            Map<String, Object> listed = ixMap(testCatalogJson());
            Map<String, Object> tr = ixMap(toJson(ixEntry(listed, "G0111")));
            check("TI DLPC8455".equals(tr.get("dlp_controller")), "the G0111 row carries the registry's part: " + tr.get("dlp_controller"));
            recode(tr, "H0063");
            models(listed).add(tr);
            seed(t, toJson(listed));
            check(dlpRow(engine(t, new Rec()).detect()).equals("TI DLPC8455, firmware 9.3.63"),
                    "TITAN Noir Max: its published DLP controller (DLP473TE + DLPC8455), not the driver enum's 8445: "
                    + dlpRow(engine(t, new Rec()).detect()));
            tr.remove("dlp_controller");
            seed(t, toJson(listed));
            check(dlpRow(engine(t, new Rec()).detect()).equals("Texas Instruments, firmware 9.3.63"),
                    "a row without dlp_controller: the maker the config names: " + dlpRow(engine(t, new Rec()).detect()));
            tr.put("dlp_controller", "TI DLPC1234");
            ixEntry(listed, "G0111").put("dlp_controller", "TI DLPC9999");
            seed(t, toJson(listed));
            check(dlpRow(engine(t, new Rec()).detect()).equals("TI DLPC1234, firmware 9.3.63"),
                    "the row of the unit's own model code: " + dlpRow(engine(t, new Rec()).detect()));
            FakeProjector z = projector("versions_z9x_nofpga", "G0082");
            File zd = new File(z.root, "mnt/vendor/xgimiconfig/G0082/dlp/dlp.ini");
            zd.getParentFile().mkdirs();
            Bytes.writeFile(zd, Bytes.utf8("# EN_DLP_TI8445 = 13\nDlpType = 13;\n"));
            z.dlpImage = "CRISubType:-1,ext-fpga version:NULL flash version:6.13.7";
            check(dlpRow(engine(z, new Rec()).detect()).equals("Texas Instruments, firmware 6.13.7"),
                    "a TI controller without an FPGA: the firmware the chip reports: " + dlpRow(engine(z, new Rec()).detect()));
            check(z.dlpAsked >= 1, "a model whose config names a TI controller asks the HAL line: " + z.dlpAsked);
            FakeProjector hb = projector("versions_hb_chip", "G0130");
            File hd = new File(hb.root, "mnt/vendor/xgimiconfig/G0130/dlp/dlp.ini");
            hd.getParentFile().mkdirs();
            Bytes.writeFile(hd, Bytes.utf8("# EN_DLP_TI8445 = 13\nDlpType = 13;\nsubType = 1;\n"));
            Bytes.writeFile(new File(hb.root, "mnt/vendor/xgimiconfig/G0130/dlp/DlpFlashImageInfo.ini"),
                    Bytes.utf8("[DLP_UPGRADE_IMAGE_INFO]\nDlpFlashImageVersion = 6.9.4;\nDlpSubType = 255;\n"));
            check(dlpRow(engine(hb, new Rec()).detect()).equals("Texas Instruments, firmware 6.9.4"), "Z9X HB without the HAL line: the file's version");
            hb.dlpImage = "CRISubType:-1,ext-fpga version:NULL flash version:6.13.7";
            check(dlpRow(engine(hb, new Rec()).detect()).equals("Texas Instruments, firmware 6.13.7"),
                    "Z9X HB: the chip runs 6.13.7 while the file says 6.9.4 (live G0130 2026-11-30): " + dlpRow(engine(hb, new Rec()).detect()));
            FakeProjector n = projector("versions_no_ti", "G0082");
            File nd = new File(n.root, "mnt/vendor/xgimiconfig/G0082/dlp/dlp.ini");
            nd.getParentFile().mkdirs();
            Bytes.writeFile(nd, Bytes.utf8("DlpType = 99;\n"));
            n.dlpImage = fp.dlpImage;
            engine(n, new Rec()).detect();
            check(n.dlpAsked == 0, "a config naming neither a TI controller nor an FPGA never asks the HAL: " + n.dlpAsked);
        });
    }

    /** the summary of the DLP controller row of the card Firmware versions, "" without one */
    static String dlpRow(Engine.Detection d) {
        for (org.lumen.about.AboutRow r : org.lumen.about.AboutRows.versions(d.facts, LiTests::rowText, true)) {
            if (r.key.equals("lumen_dlp_controller")) return r.summary;
        }
        return "";
    }

    /** the summary of the FPGA row of the card Firmware versions, "" without one */
    static String fpgaRow(Engine.Detection d) {
        for (org.lumen.about.AboutRow r : org.lumen.about.AboutRows.versions(d.facts, LiTests::rowText, true)) {
            if (r.key.equals("lumen_fpga")) return r.summary;
        }
        return "";
    }

    /** the English row texts (res/values/lumen_strings_about.xml of lumen-about) the formats need */
    static String rowText(org.lumen.about.RowText t) {
        switch (t) {
            case FIRMWARE_DATED: return "%1$s from %2$s";
            case ANDROID_PATCH: return "%1$s, security update %2$s";
            case PART_FIRMWARE: return "%1$s, firmware %2$s";
            default: return t.name();
        }
    }

    // =========================================================================================== no contact
    /** One local receiver for every Lumen endpoint of these tests that is not the fake GitHub (the statistics ping, the
     *  stock system info, the Sparks board): takes a request on any path, notes it and answers 503. */
    static final class Receiver {
        final com.sun.net.httpserver.HttpServer srv;
        final List<String> hits = Collections.synchronizedList(new ArrayList<>());

        Receiver() throws IOException {
            srv = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            srv.createContext("/", ex -> {
                ex.getRequestBody().readAllBytes();
                hits.add(ex.getRequestMethod() + " " + ex.getRequestURI());
                ex.sendResponseHeaders(503, -1);
                ex.close();
            });
            srv.start();
        }

        String base() { return "http://127.0.0.1:" + srv.getAddress().getPort(); }

        void stop() { srv.stop(0); }
    }

    /** A local server that answers a redirect to `to` (200 "ok" when there is none): counts its requests, may run a hook first. */
    static final class Hop {
        final com.sun.net.httpserver.HttpServer srv;
        final java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
        volatile String to;
        volatile Runnable before;

        Hop() throws IOException {
            srv = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            srv.createContext("/", ex -> {
                hits.incrementAndGet();
                ex.getRequestBody().readAllBytes();
                Runnable b = before;
                if (b != null) b.run();
                String t = to;
                if (t != null) {
                    ex.getResponseHeaders().add("Location", t);
                    ex.sendResponseHeaders(302, -1);
                } else {
                    ex.sendResponseHeaders(200, 2);
                    ex.getResponseBody().write(new byte[] { 'o', 'k' });
                }
                ex.close();
            });
            srv.start();
        }

        int port() { return srv.getAddress().getPort(); }

        String url() { return "http://127.0.0.1:" + port() + "/f"; }

        void reset() { hits.set(0); to = null; before = null; }

        void stop() { srv.stop(0); }
    }

    /** The Sparks client's calls over plain http to the receiver (the app's HttpTransport takes https only). */
    static final class LocalTransport implements org.lumen.contrib.Transport {
        @Override public org.lumen.contrib.Reply get(String url) throws IOException { return call(url, null, null); }

        @Override public org.lumen.contrib.Reply post(String url, byte[] body, Map<String, String> h) throws IOException {
            return call(url, body, h);
        }

        static org.lumen.contrib.Reply call(String url, byte[] body, Map<String, String> h) throws IOException {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            try {
                if (h != null) for (Map.Entry<String, String> en : h.entrySet()) c.setRequestProperty(en.getKey(), en.getValue());
                if (body != null) {
                    c.setRequestMethod("POST");
                    c.setDoOutput(true);
                    try (java.io.OutputStream o = c.getOutputStream()) { o.write(body); }
                }
                return new org.lumen.contrib.Reply(c.getResponseCode(), "{}");
            } finally {
                c.disconnect();
            }
        }
    }

    static final org.lumen.contrib.Signer TEST_SIGNER = new org.lumen.contrib.Signer() {
        @Override public byte[] publicKey() { return new byte[32]; }
        @Override public byte[] sign(byte[] body) { return new byte[64]; }
    };

    /** the engine's config of these tests: statistics and reports to the receiver */
    static Engine.Config ncCfg(Receiver rc) {
        Engine.Config c = cfg();
        c.statsUrls = new String[] { rc.base() + "/lumen/v1/ping" };
        c.dumpUrls = Arrays.asList(rc.base() + "/lumen/v1/report");
        return c;
    }

    /** the Sparks card's three calls (ContribCard: pair, earn, mine) through its gate over this engine's switch */
    static void sparks(Engine e, Receiver rc, String model, String version) {
        org.lumen.contrib.Contrib k = new org.lumen.contrib.Contrib(rc.base(),
                new org.lumen.installer.NoContactTransport(new LocalTransport(), e::noContact), TEST_SIGNER);
        long now = System.currentTimeMillis() / 1000;
        k.pair(model, version);
        k.send(org.lumen.contrib.Kind.INSTALL, model, version, e.reportInstallId(), "", now);
        k.mine(model, version, e.reportInstallId(), now);
    }

    /** a trial of ours recorded (the restart's statistics ping and the trial tasks have something to act on) */
    static void ourTrial(FakeProjector fp, String model, String version) throws IOException {
        writeTree(new File(fp.files, "state.properties"), "trial.model=" + model + "\ntrial.version=" + version + "\n");
    }

    /** Every task of the app (WorkService: CATALOG, PREPARE, START, REPLACE_KEEP, REPLACE, NEXT, AGAIN, RESTART, DUMP,
     *  APP_UPDATE, REMOVE) and the Sparks card, each on a fresh engine as the app runs them; the last engine. */
    static Engine everyTask(FakeProjector fp, Receiver rc, Rec r, String model, String version) {
        java.util.function.Supplier<Engine> en = () -> new Engine(fp, ncCfg(rc), r);
        Engine e = en.get();
        e.detect(); e.refreshCatalog(); e.detect(); e.staleNote();
        en.get().prepareAll();
        en.get().startNewest();
        en.get().replaceTrial(false);
        en.get().replaceTrial(true);
        en.get().liveNext("org.lumen.installer/org.lumen.installer.MainActivity");
        en.get().enableAgain();
        en.get().reboot();
        Engine d = en.get();
        d.detect();
        d.dump();
        en.get().updateApp();
        sparks(e, rc, model, version);
        en.get().removeTrial();
        return e;
    }

    static void noContactTests() throws Exception {
        test("no contact: with \"No contact with Lumen servers\" on, an installed Lumen OS, Lumen OS Live and a stock system get not one request from any task of the app (catalog, images, app update, statistics, stock system info, Sparks), and the screen says why", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            publishApp("G0111", FakeProjector.fakeApk(UPD, 2, SIGNER), 2, null, B56);
            FakeProjector lumen = lumenUnit("nc_lumen", "G0111", "1.0.10-beta6", 1, SIGNER);
            FakeProjector live = projector("nc_live", "G0130");
            live.props.put("ro.gsid.image_running", "1");
            FakeProjector stock = projector("nc_stock", "G0130");
            Object[][] units = { { "installed Lumen OS", lumen, "G0111", "1.0.10-beta6" }, { "Lumen OS Live", live, "G0130", "1.0.9" },
                    { "stock", stock, "G0130", "1.0.9" } };
            for (Object[] u : units) {
                FakeProjector fp = (FakeProjector) u[1];
                fp.noContact = true;
                ourTrial(fp, (String) u[2], (String) u[3]);
                Receiver rc = new Receiver();
                try {
                    resetRequests();
                    Rec r = new Rec();
                    Engine e = everyTask(fp, rc, r, (String) u[2], (String) u[3]);
                    check(requests().isEmpty(), u[0] + ": GitHub asked: " + requests());
                    check(rc.hits.isEmpty(), u[0] + ": statistics, report or Sparks asked: " + rc.hits);
                    check(fp.installs.isEmpty() && !fp.calls().contains("gsi_tool install"), u[0] + ": installed " + fp.installs);
                    check(r.has(Msg.NO_CONTACT), u[0] + ": the screen does not say why: " + r.msgs);
                    check(!fp.rootActions.contains("dump") && !r.has(Msg.DUMP_COLLECTING),
                            u[0] + ": the stock system info was collected: " + fp.rootActions + " " + r.msgs);
                    Engine.Detection d = e.detect();
                    check(d.noContact && !Engine.dumpAllowed(d), u[0] + ": the Send button is offered");
                } finally {
                    rc.stop();
                }
            }
            Engine.Detection ld = engine(lumen, new Rec()).detect();
            check(ld.verdict == Msg.ALREADY_LUMEN || ld.verdict == Msg.APP_UPDATE_OFFERED, "installed Lumen OS: " + ld.verdict);
            check(engine(live, new Rec()).detect().verdict == Msg.IN_TRIAL, "Lumen OS Live: in the trial");
        });
        test("no contact: the same tasks with the switch off do reach the fake GitHub and the receiver (the counts above can see a request)", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("nc_off", "G0130");
            ourTrial(fp, "G0130", "1.0.9");
            Receiver rc = new Receiver();
            try {
                resetRequests();
                Engine e = new Engine(fp, ncCfg(rc), new Rec());
                check(e.refreshCatalog() && !requests().isEmpty(), "catalog: " + requests());
                e.reboot();
                check(rc.hits.stream().anyMatch(h -> h.startsWith("POST /lumen/v1/ping")), "the statistics ping: " + rc.hits);
                sparks(e, rc, "G0130", "v6.16.24");
                check(rc.hits.stream().filter(h -> h.contains("/v1/pair") || h.contains("/v1/earn") || h.contains("/v1/mine")).count() == 3,
                        "the Sparks calls: " + rc.hits);
                Engine d = new Engine(fp, ncCfg(rc), new Rec());
                d.detect();
                d.dump();
                check(rc.hits.stream().anyMatch(h -> h.contains("/lumen/v1/report")), "the stock system info: " + rc.hits);
            } finally {
                rc.stop();
            }
        });
        test("no contact: turned on after the check, the download asks nothing; a switch that cannot be read counts as on", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("nc_mid", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.check(), "check: " + r);
            fp.noContact = true;
            resetRequests();
            check(!e.download() && requests().isEmpty(), "download after the switch went on: " + requests());
            check(!new org.lumen.installer.core.Http(true, () -> true).allowed(new java.net.URL(catalogUrl())), "Http allows a request with the switch on");
            try {
                new org.lumen.installer.core.Http(true, () -> true).open(catalogUrl()).disconnect();
                check(false, "Http opens a connection with the switch on");
            } catch (IOException x) {
                check(String.valueOf(x.getMessage()).startsWith("no contact with Lumen servers: "), "Http open: " + x);
            }
            // turned on while the stock system info is collected (its root job): kept, nothing sent
            FakeProjector dp = projector("nc_dump_mid", "G0130");
            Receiver rc = new Receiver();
            try {
                dp.onRoot = a -> { if ("dump".equals(a)) dp.noContact = true; };
                Rec rd = new Rec();
                Engine ed = new Engine(dp, ncCfg(rc), rd);
                ed.detect();
                check(!ed.dump() && dp.rootActions.contains("dump") && rc.hits.isEmpty() && rd.has(Msg.NO_CONTACT),
                        "dump, switch on during the collection: " + rc.hits + " " + rd);
                // the statistics ping asks the switch itself (LivePing): on = no address is tried
                check(!org.lumen.installer.core.LivePing.send(new String[] { rc.base() + "/lumen/v1/ping" }, "live_prepare", "0000", "G0130", "1.0.9", true, () -> true)
                        && rc.hits.isEmpty(), "LivePing with the switch on: " + rc.hits);
            } finally {
                rc.stop();
            }
            FakeProjector bad = projector("nc_unreadable", "G0130");
            bad.noContactFails = true;
            resetRequests();
            Rec rb = new Rec();
            Engine eb = engine(bad, rb);
            check(eb.noContact() && !eb.refreshCatalog() && !eb.check() && requests().isEmpty() && rb.has(Msg.NO_CONTACT),
                    "unreadable: " + rb + " " + requests());
            // the job carries no statistics into Lumen OS Live while the switch is on
            check("0".equals(eb.statsJob()), "the statistics of the next system");
        });
        test("no contact: a redirect is a request of its own: the switch on before it, the second server gets nothing; another host or scheme is refused; five hops at most; with the switch off the redirect is followed", () -> {
            Hop a = new Hop(), b = new Hop();
            java.util.concurrent.atomic.AtomicBoolean on = new java.util.concurrent.atomic.AtomicBoolean();
            org.lumen.installer.core.Http http = new org.lumen.installer.core.Http(true, on::get);
            try {
                // control: the switch off, the redirect is followed (fetch and size)
                a.to = b.url();
                check("ok".equals(Bytes.utf8(http.fetch(a.url(), 64))) && a.hits.get() == 1 && b.hits.get() == 1, "followed: " + a.hits + " " + b.hits);
                check(http.size(a.url()) == 2 && b.hits.get() == 2, "size followed: " + b.hits);
                // the switch goes on while the first server answers: the second one is never asked
                for (int way = 0; way < 2; way++) {
                    a.reset(); b.reset(); on.set(false);
                    a.to = b.url();
                    a.before = () -> on.set(true);
                    try {
                        if (way == 0) http.fetch(a.url(), 64); else http.size(a.url());
                        check(false, "the redirect was followed with the switch on");
                    } catch (IOException x) {
                        check(String.valueOf(x.getMessage()).contains("redirected off https") || String.valueOf(x.getMessage()).contains("no contact"), "refused: " + x);
                    }
                    check(a.hits.get() == 1 && b.hits.get() == 0, "switch on before the 302 (" + (way == 0 ? "fetch" : "size") + "): first " + a.hits + ", second " + b.hits);
                }
                on.set(false);
                // another host (localhost is not 127.0.0.1) and another scheme: refused before any connection
                for (String to : new String[] { "http://localhost:" + b.port() + "/f", "file:///etc/hostname", "https://127.0.0.1:" + b.port() + "/f", "ftp://127.0.0.1/f" }) {
                    a.reset(); b.reset();
                    a.to = to;
                    try {
                        http.fetch(a.url(), 64);
                        check(false, "followed to " + to);
                    } catch (IOException x) {
                        check(true, "");
                    }
                    check(b.hits.get() == 0 && a.hits.get() == 1, "redirect to " + to + ": the target got " + b.hits);
                }
                // a loop: the sixth answer is not followed
                a.reset();
                a.to = a.url();
                try {
                    http.fetch(a.url(), 64);
                    check(false, "a loop was followed");
                } catch (IOException x) {
                    check(String.valueOf(x.getMessage()).startsWith("too many redirects") && a.hits.get() == 6, "loop: " + x + " " + a.hits);
                }
                // the engine's catalog request: the switch goes on while the catalog server answers
                a.reset(); b.reset();
                FakeProjector fp = projector("nc_redirect", "G0130");
                Engine.Config c = cfg();
                c.catalogUrl = a.url();
                c.retries = 0;
                a.to = b.url();
                a.before = () -> fp.noContact = true;
                Rec r = new Rec();
                check(!new Engine(fp, c, r).refreshCatalog() && b.hits.get() == 0 && a.hits.get() == 1, "catalog: " + r.msgs + " " + a.hits + " " + b.hits);
            } finally {
                a.stop();
                b.stop();
            }
        });
        test("no contact: turned on while the stock system info goes out: not one more request (the state query, the parts, the retries), the zip stays and the next press with the switch off goes on", () -> {
            resetServer();
            FakeProjector fp = projector("nc_upload", "G0130");
            PartSrv ps = new PartSrv();
            try {
                Engine.Config c = cfg();
                c.dumpUrls = Arrays.asList(ps.url());
                ps.onRequest = () -> fp.noContact = true;   // the switch goes on at the first request (the state query)
                Rec r = new Rec();
                Engine e = new Engine(fp, c, r);
                e.detect();
                check(!e.dump(), "dump went on: " + r.msgs);
                check(ps.asked.get() == 1 && ps.parts == 0, "requests after the switch: " + ps.asked + " asked, " + ps.parts + " parts");
                check(r.has(Msg.NO_CONTACT) && !r.has(Msg.DUMP_FAILED) && !r.has(Msg.DUMP_SENT), "the screen: " + r.msgs);
                // kept: the next press with the switch off finds the zip and its upload and sends it
                fp.noContact = false;
                ps.onRequest = null;
                Rec r2 = new Rec();
                Engine e2 = new Engine(fp, c, r2);
                e2.detect();
                check(e2.dump() && r2.has(Msg.DUMP_RESUMING) && r2.has(Msg.DUMP_SENT) && !r2.has(Msg.DUMP_COLLECTING) && ps.parts >= 1, "resumed: " + r2.msgs + " " + ps.parts);
            } finally {
                ps.stop();
            }
        });
        test("no contact: a prepared and verified image starts with the switch on and no request at all, also when the kept catalog names a newer build; an image that is not held is never fetched", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, ver("1.0.9"));
            FakeProjector fp = projector("nc_start", "G0130");
            Rec r = new Rec();
            check(engine(fp, r).prepareAll(), "prepare: " + r);
            fp.noContact = true;
            resetRequests();
            Rec r2 = new Rec();
            check(engine(fp, r2).startNewest() && fp.calls().contains("gsi_tool install") && requests().isEmpty(), "start: " + r2.msgs + " " + requests());
            // the kept catalog already names a newer build: the prepared one still starts, nothing is asked
            resetServer();
            publish(HB(), IMG_PLAIN, ver("1.0.9"));
            FakeProjector fo = projector("nc_start_newer", "G0130");
            check(engine(fo, new Rec()).prepareAll(), "prepare");
            serial(100);
            publish(HB(), IMG_HANDOVER, ver("1.0.10"));
            check(engine(fo, new Rec()).refreshCatalog(), "the newer catalog kept");
            fo.noContact = true;
            resetRequests();
            Rec r3 = new Rec();
            check(engine(fo, r3).startNewest() && fo.calls().contains("gsi_tool install") && requests().isEmpty(), "start, newer kept: " + r3.msgs + " " + requests());
            // a kept catalog but no image of this app: nothing is downloaded, nothing starts
            resetServer();
            publish(HB(), IMG_PLAIN, ver("1.0.9"));
            FakeProjector fn = projector("nc_start_none", "G0130");
            check(engine(fn, new Rec()).refreshCatalog(), "catalog kept");
            fn.noContact = true;
            resetRequests();
            Rec r4 = new Rec();
            check(!engine(fn, r4).startNewest() && !fn.calls().contains("gsi_tool install") && requests().isEmpty() && !imageRequested(), "no image: " + r4.msgs + " " + requests());
            // no catalog kept at all: nothing starts
            FakeProjector fz = projector("nc_start_nocat", "G0130");
            fz.noContact = true;
            resetRequests();
            check(!engine(fz, new Rec()).startNewest() && requests().isEmpty() && !fz.calls().contains("gsi_tool install"), "no catalog");
            // the screen offers Start only in the states the engine can start from, and no Replace (a download) while the switch is on
            String main = new String(Files.readAllBytes(new File(APP, "src/org/lumen/installer/MainActivity.java").toPath()), StandardCharsets.UTF_8);
            check(main.contains("if (key.equals(\"ready:offline\") && !d.noContact) first = add(R.string.btn_replace"), "MainActivity: no Replace with the switch on");
        });
        test("no contact: the app reads the one switch of Lumen Core, the Sparks card asks it before showing and before every call", () -> {
            String host = new String(Files.readAllBytes(new File(APP, "src/org/lumen/installer/AndroidHost.java").toPath()), StandardCharsets.UTF_8);
            check(host.contains("@Override public boolean noContact() { return org.lumen.privacy.NoContact.on(c); }"), "AndroidHost reads lumen-privacy NoContact");
            String card = new String(Files.readAllBytes(new File(APP, "src/org/lumen/installer/ContribCard.java").toPath()), StandardCharsets.UTF_8);
            check(card.contains("new Contrib(Contrib.BASE, new NoContactTransport(new HttpTransport(), ContribCard::noContact),")
                    && card.contains("return e == null || e.noContact();")
                    && card.contains("        if (d.noContact || e.noContact()) {\n"), "ContribCard: gate and early return");
            check(card.indexOf("if (d.noContact || e.noContact()) {") < card.indexOf("net.execute("), "ContribCard: the switch before any call");
        });
    }

    static void appUpdateTests() throws Exception {
        test("app update: an installed Lumen OS whose update app the list fixes: offered, the file checked, the system installer asked once, no root, no image, then Lumen OS as usual", () -> {
            resetServer();
            // a unit that kept the list from before the row: no offer until the list is asked again, Update asks it
            FakeProjector early = lumenUnit("app_early", "G0111", "1.0.10-beta6", 1, SIGNER);
            publishApp("G0111", FakeProjector.fakeApk(UPD, 2, SIGNER), 2, null, B56);
            check(engine(early, new Rec()).detect().verdict == Msg.ALREADY_LUMEN, "the kept list has no row yet");
            Rec re = new Rec();
            check(engine(early, re).updateApp() && early.apps.get(UPD).versionCode == 2, "Update asks the list first: " + re);
            FakeProjector fp = lumenUnit("app_ok", "G0111", "1.0.10-beta6", 1, SIGNER);
            Rec r = new Rec();
            Engine e = engine(fp, r);
            Engine.Detection d = e.detect();
            check(d.verdict == Msg.APP_UPDATE_OFFERED && d.appUpdate != null && UPD.equals(d.appUpdate.pkg) && "1.0.10-beta6".equals(d.args[0]),
                    "detect: " + d.verdict);
            check(!e.check() && r.last() == Msg.APP_UPDATE_OFFERED && fp.rootActions.isEmpty(), "the trial path stays closed: " + r.msgs);
            resetRequests();
            Rec r2 = new Rec();
            Engine e2 = engine(fp, r2);
            check(e2.updateApp(), "update: " + r2);
            check(fp.installs.size() == 1 && fp.apps.get(UPD).versionCode == 2, "installed " + fp.installs + " " + fp.apps.get(UPD).versionCode);
            check(r2.has(Msg.APP_UPDATE_CONFIRM) && r2.last() == Msg.APP_UPDATED && UPD.equals(e2.updatedPkg), "messages " + r2.msgs);
            for (int i = 0; i < 5; i++) check(r2.steps[i] == StepStatus.DONE, "step " + i + " " + r2.steps[i]);
            check(fp.rootActions.isEmpty() && !imageRequested() && apkRequested(), "root " + fp.rootActions);
            check(!new File(fp.files, "app-update.apk").exists(), "the file stays after the install");
            check(e2.det.verdict == Msg.ALREADY_LUMEN && e2.det.appUpdate == null, "after it: " + e2.det.verdict);
            fp.props.put("ro.lumen.version", "1.0.10-beta5");
            fp.apps.put(UPD, new Host.App(UPD, 1, SIGNER));
            check(engine(fp, new Rec()).detect().verdict == Msg.APP_UPDATE_OFFERED, "beta 5 is offered too");
        });
        test("app update: not offered for another Lumen OS version, without the app (beta 4 had none), with that version already, on a model without the row; Update then does nothing", () -> {
            resetServer();
            publishApp("G0111", FakeProjector.fakeApk(UPD, 2, SIGNER), 2, null, B56);
            Object[][] cases = { { "G0111", "1.0.10-beta7", 1L }, { "G0111", "1.0.10-beta4", 0L }, { "G0111", "1.0.10-beta6", 0L },
                    { "G0111", "1.0.10-beta6", 2L }, { "G0111", "1.0.10-beta6", 3L }, { "G0100", "1.0.10-beta6", 1L } };
            int n = 0;
            for (Object[] c : cases) {
                FakeProjector fp = lumenUnit("app_no_" + n++, (String) c[0], (String) c[1], (Long) c[2], SIGNER);
                Engine.Detection d = engine(fp, new Rec()).detect();
                check(d.verdict == Msg.ALREADY_LUMEN && d.appUpdate == null, Arrays.toString(c) + ": " + d.verdict);
                resetRequests();
                Rec r = new Rec();
                check(!engine(fp, r).updateApp() && fp.installs.isEmpty() && !apkRequested() && r.last() == Msg.ALREADY_LUMEN,
                        Arrays.toString(c) + " update: " + r.msgs);
            }
        });
        test("app update: the file is refused when damaged, another app, another version, not signed by the list's certificate or signed unlike the installed app; the installer is never asked", () -> {
            Object[][] cases = {
                { "sha", FakeProjector.fakeApk(UPD, 2, SIGNER), Bytes.sha256Hex(Bytes.utf8("other")), SIGNER, Msg.SHA_MISMATCH },
                { "pkg", FakeProjector.fakeApk("org.lumen.other", 2, SIGNER), null, SIGNER, Msg.APP_UPDATE_BAD },
                { "vc", FakeProjector.fakeApk(UPD, 3, SIGNER), null, SIGNER, Msg.APP_UPDATE_BAD },
                { "notlist", FakeProjector.fakeApk(UPD, 2, OTHER_SIGNER), null, OTHER_SIGNER, Msg.APP_UPDATE_BAD },
                { "unlike", FakeProjector.fakeApk(UPD, 2, SIGNER), null, OTHER_SIGNER + "," + SIGNER, Msg.APP_UPDATE_BAD },
                { "notapp", Bytes.utf8("PK not an app"), null, SIGNER, Msg.APP_UPDATE_BAD },
            };
            for (Object[] c : cases) {
                resetServer();
                publishApp("G0111", (byte[]) c[1], 2, (String) c[2], B56);
                FakeProjector fp = lumenUnit("app_bad_" + c[0], "G0111", "1.0.10-beta6", 1, (String) c[3]);
                Rec r = new Rec();
                check(!engine(fp, r).updateApp() && r.last() == c[4], c[0] + ": " + r.msgs + " " + r.argsOf(Msg.APP_UPDATE_BAD));
                check(fp.installs.isEmpty() && fp.apps.get(UPD).versionCode == 1 && fp.rootActions.isEmpty(), c[0] + ": installed " + fp.installs);
                check(!new File(fp.files, "app-update.apk").exists(), c[0] + ": the refused file stays");
            }
        });
        test("app update: the system installer says no or keeps the old app: not done, said why, Update offered again", () -> {
            resetServer();
            publishApp("G0111", FakeProjector.fakeApk(UPD, 2, SIGNER), 2, null, B56);
            FakeProjector fp = lumenUnit("app_no_install", "G0111", "1.0.10-beta6", 1, SIGNER);
            fp.installAnswer = "cancelled";
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(!e.updateApp() && r.last() == Msg.APP_UPDATE_FAILED && "cancelled".equals(r.argsOf(Msg.APP_UPDATE_FAILED)) && fp.installs.size() == 1, "cancel: " + r.msgs);
            check(r.steps[InstallStep.START.ordinal()] == StepStatus.FAILED && e.detect().verdict == Msg.APP_UPDATE_OFFERED, "offered again");
            fp.installAnswer = "ok";
            fp.installKeepsOld = true;
            Rec r2 = new Rec();
            check(!engine(fp, r2).updateApp() && r2.last() == Msg.APP_UPDATE_FAILED && r2.argsOf(Msg.APP_UPDATE_FAILED).equals("version 1"), "kept old: " + r2.msgs);
            fp.installKeepsOld = false;
            check(engine(fp, new Rec()).updateApp() && fp.apps.get(UPD).versionCode == 2, "then it goes in");
        });
        test("app update: a broken download resumes; a file left from another list row is not resumed but downloaded anew", () -> {
            resetServer();
            byte[] apk = FakeProjector.fakeApk(UPD, 2, SIGNER);
            publishApp("G0111", apk, 2, null, B56);
            FakeProjector fp = lumenUnit("app_resume", "G0111", "1.0.10-beta6", 1, SIGNER);
            faults("{\"truncate\": {\"lumen-updater-x50-1.0.10-beta7.apk\": {\"after\": 20, \"times\": 1}}}");
            Rec r = new Rec();
            check(engine(fp, r).updateApp() && fp.apps.get(UPD).versionCode == 2, "resume: " + r);
            boolean ranged = false;
            for (String q : requests()) ranged |= q.contains("/cdn/") && q.contains(".apk") && q.contains("bytes=") && !q.endsWith("bytes=0-0");
            check(ranged, "no Range resume: " + requests());
            faults("{}");
            FakeProjector f2 = lumenUnit("app_stale", "G0111", "1.0.10-beta6", 1, SIGNER);
            Bytes.writeFile(new File(f2.files, "app-update.apk"), Bytes.utf8("FAKEAPK\nold"));
            Bytes.writeFile(new File(f2.files, "state.properties"), Bytes.utf8("app.sha=" + Bytes.sha256Hex(Bytes.utf8("an older file")) + "\n"));
            Rec r2 = new Rec();
            check(engine(f2, r2).updateApp() && f2.apps.get(UPD).versionCode == 2, "stale file: " + r2);
        });
        test("app update: the list's rows are read strictly (https, an .apk file, size, sha256, signer, package, version code, Lumen OS versions)", () -> {
            resetServer();
            Map<String, Object> row = publishApp("G0111", FakeProjector.fakeApk(UPD, 2, SIGNER), 2, null, B56);
            Catalog ok = testCatalog();
            Catalog.AppUpdate u = ok.find("G0111").appUpdate("1.0.10-beta5");
            check(u != null && u.versionCode == 2 && SIGNER.equals(u.signer) && ok.find("G0111").appUpdate("1.0.10-beta7") == null
                    && ok.find("G0100").apps.isEmpty(), "parsed row");
            Object[][] bad = { { "apk", "https://example.org/x.zip" }, { "apk", base().replace("http://127.0.0.1", "http://192.0.2.1") + "x.apk" },
                    { "size", (Long) 0L }, { "size", (Long) (65L << 20) }, { "sha256", "xyz" }, { "signer", "ABC" },
                    { "package", "Org.Lumen" }, { "package", "updater" }, { "version_code", (Long) 0L }, { "version_code", "2" },
                    { "lumen", new ArrayList<Object>() }, { "lumen", new ArrayList<Object>(Arrays.asList("beta6")) },
                    { "lumen", new ArrayList<Object>(Arrays.asList("1.0.10-beta6", "1.0.10-beta6")) } };
            for (Object[] c : bad) {
                Object keep = row.get(c[0]);
                row.put((String) c[0], c[1]);
                byte[] b = Bytes.utf8(testCatalogJson());
                Msg m = null;
                try { Catalog.parse(b, sign(IDX, b), Collections.singletonList(IDX_CERT), true); } catch (Catalog.Bad x) { m = x.msg; }
                check(m == Msg.CATALOG_BAD, c[0] + "=" + c[1] + ": " + m);
                row.put((String) c[0], keep);
            }
        });
        test("app update: the screen starts it through the gate and opens the update screen after it, the service runs it, the app may ask the system installer, the texts are there", () -> {
            String a = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/MainActivity.java").toPath()));
            String w = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/WorkService.java").toPath()));
            String h = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/AndroidHost.java").toPath()));
            String mf = Bytes.utf8(Files.readAllBytes(new File(APP, "AndroidManifest.xml").toPath()));
            check(a.contains("first = add(R.string.btn_app_update, v -> act(Task.APP_UPDATE));") && a.contains("case APP_UPDATE: return R.string.btn_busy_app_update;"),
                    "the Update button");
            check(a.contains("else if (s.appUpdated) key = \"appdone\";\n        else if (d != null && d.appUpdate != null) key = \"appupdate\";")
                    && a.contains("first = add(R.string.btn_open_updater, v -> openUpdater());") && a.contains("new Intent(\"android.settings.SYSTEM_UPDATE_SETTINGS\")"),
                    "after the update");
            check(w.contains("            } else if (t == Task.APP_UPDATE) {\n                Snap.I.resetSteps();\n                Snap.I.appUpdated = e.updateApp();\n                Snap.I.appPkg = e.updatedPkg;\n"),
                    "the service does not run it");
            int ia = h.indexOf("@Override public String installApp("), ie = h.indexOf("    static boolean setprop(");
            check(ia > 0 && ie > ia && !h.substring(ia, ie).contains("root(") && !h.substring(ia, ie).contains("setprop") && h.substring(ia, ie).contains("STATUS_PENDING_USER_ACTION"),
                    "the app install goes through the system installer only");
            check(mf.contains("<uses-permission android:name=\"android.permission.REQUEST_INSTALL_PACKAGES\" />"), "REQUEST_INSTALL_PACKAGES");
            Map<String, String> en = strings(new File(APP, "res/values/strings.xml")), ru = strings(new File(APP, "res/values-ru/strings.xml"));
            for (String k : new String[] { "btn_app_update", "btn_open_updater", "btn_busy_app_update" })
                check(en.containsKey(k) && ru.containsKey(k), "string " + k);
            check("Update Lumen OS".equals(en.get("btn_app_update")) && "Обновить Lumen OS".equals(ru.get("btn_app_update")), "button text");
        });
    }

    // =========================================================================================== unit
    static void unitTests() throws Exception {
        test("json: a real catalog parses, malformed ones throw", () -> {
            Map<String, Object> o = Json.obj(Json.parse(CAT_REAL), "catalog");
            check("lumen-installer-catalog".equals(o.get("kind")), "the kind of the catalog: " + o.get("kind"));
            for (String bad : new String[] { "{", "{\"a\":1,}", "{\"a\":1}x", "{\"a\":01}", "[1,2", "{\"a\":\"\\q\"}", "{\"a\":1,\"a\":2}" }) {
                boolean threw = false;
                try { Json.parse(bad); } catch (IllegalArgumentException e) { threw = true; }
                check(threw, "malformed json accepted: " + bad);
            }
        });
        test("props: getprop output with a multi-line value", () -> {
            Map<String, String> p = Props.parse("[ro.a]: [1]\n[ro.b]: [two\nlines]\n[ro.c]: []\n");
            check("1".equals(p.get("ro.a")) && "two\nlines".equals(p.get("ro.b")) && "".equals(p.get("ro.c")), "props " + p);
        });
        test("release: the REAL 1.0.9 signatures verify with the catalog's certificates only for their model", () -> {
            List<X509Certificate> z = realCatalog().find("G0082").certs, h = realCatalog().find("G0130").certs;
            byte[] zs = fx("z9x-1.0.9-SHA256SUMS"), zsig = fx("z9x-1.0.9-SHA256SUMS.sig");
            byte[] hs = fx("z9x-hb-1.0.9-SHA256SUMS"), hsig = fx("z9x-hb-1.0.9-SHA256SUMS.sig");
            check(Release.verify(zs, zsig, z), "z9x sums with z9x certs");
            check(!Release.verify(zs, zsig, h), "z9x sums accepted by hb certs");
            check(Release.verify(hs, hsig, h), "hb sums with hb certs");
            check(!Release.verify(hs, hsig, z), "hb sums accepted by z9x certs");
            byte[] t = zs.clone(); t[0] ^= 1;
            check(!Release.verify(t, zsig, z), "tampered sums accepted");
            check("37f9696cc432aef71df9b7eef04c27231809d0f99e202f94a33e12079c42e2e8".equals(
                    Release.imageSha(zs, zsig, z, "lumen-os-1.0.9-nogms-system.img")), "z9x image sha");
            check("67fc9430c38c205ff7fa88bca118f09d2b09907f3979e2457d830aedba03ba90".equals(
                    Release.imageSha(hs, hsig, h, "lumen-os-hb-1.0.9-nogms-system.img")), "hb image sha");
            boolean refused = false;
            try { Release.imageSha(zs, zsig, z, "lumen-os-hb-1.0.9-nogms-system.img"); }
            catch (Release.Bad b) { refused = b.msg == Msg.SUMS_NO_IMAGE; }
            check(refused, "z9x sums gave an hb image");
        });
        test("catalog: each model has the two certificates of its releases", () -> {
            // the SHA-256 of the certificates of lumen-os: installer/certs, tools/sign/release_certs, devices/<code>/certs
            String[][] m = {
                { "G0082", "a7e5a8cc8c144e353a9127cf26a950257eeeddd43c4420d6157fe4f99b8c7334",
                  "e2593bed7d33063abff834eb1122519a1c8c6a4cf54e52c4b586e30c338c5c3a" },
                { "G0130", "8e47e495f9fcc5db464f52c578209fda3a9e47ff80aafce6f7125d2c51a98624",
                  "6f7776f7d18391e64648999a6b4cb35b9fa3bb0e1e8739862e0b5f93606ccc1f" },
                { "G0148", "8e47e495f9fcc5db464f52c578209fda3a9e47ff80aafce6f7125d2c51a98624",
                  "6f7776f7d18391e64648999a6b4cb35b9fa3bb0e1e8739862e0b5f93606ccc1f" },
                { "G0111", "a3bd30e4b40abb10f74d18091eb02f99116c8586505b7db058b3cf151db64283",
                  "1c8a3e60d8337ebccdec82e89de92f3e9ae2406b25e1c4635a4cd9d22e878d0b" },
                { "G0155", "dee439d0fc39d2228078f1308473821685f75879952ebf768cd77aad37e9c150",
                  "3e0adf0f873a5dd344f99190f360c6aaec3581c4abac33a34507164003d5b9eb" },
            };
            for (String[] p : m) {
                List<X509Certificate> c = realCatalog().find(p[0]).certs;
                check(c.size() == 2, p[0] + " certs " + c.size());
                for (int i = 0; i < 2 && i < c.size(); i++) {
                    String sha = Bytes.hex(java.security.MessageDigest.getInstance("SHA-256").digest(c.get(i).getEncoded()));
                    check(p[i + 1].equals(sha), p[0] + " certificate " + i + ": " + sha);
                }
            }
        });
        test("catalog: what the published builds give each model (stable, newest beta, trial or computer, install, stock)", () -> {
            Catalog c = realCatalog();
            Catalog.Entry z = c.find("G0082"), h = c.find("G0130"), h48 = c.find("G0148"), rs = c.find("G0155"), p6 = c.find("G0058");
            check(z != null && "mt9952".equals(z.board) && "1.0.10".equals(z.build(ReleaseChannel.STABLE).version)
                    && "1.0.11-beta3".equals(z.build(ReleaseChannel.BETA).version), "Z9X: stable 1.0.10 and the newest beta 1.0.11-beta3");
            check(z.stockVersions().equals(Arrays.asList("v6.15.58", "v6.15.62", "v6.15.19")) && z.stock("v6.15.58").install
                    && !z.stock("v6.15.19").install, "Z9X stock rows: 6.15.19 trial only");
            check(z.build(ReleaseChannel.BETA).image.equals("https://github.com/Project-Lumen-OS/lumen-os/releases/download/z9x-1.0.11-beta3/lumen-os-1.0.11-beta3-nogms-system.img")
                    && z.build(ReleaseChannel.BETA).sums.endsWith("/z9x-1.0.11-beta3/SHA256SUMS") && z.build(ReleaseChannel.BETA).install, "Z9X beta files");
            check(h.build(ReleaseChannel.STABLE).stock.equals(Collections.singletonList("v6.16.24")) && !h.build(ReleaseChannel.STABLE).install
                    && h.build(ReleaseChannel.BETA).stock.equals(Arrays.asList("v6.16.24", "v6.17.12")), "HB: 1.0.9 for 6.16.24 only, the beta for both");
            check(h48.build(ReleaseChannel.STABLE) == null && h48.build(ReleaseChannel.BETA) != null && h48.refused.containsKey("v6.16.24")
                    && Catalog.text(h48.refused.get("v6.16.24"), "ru").contains("6.17.12") && Catalog.text(h48.refused.get("v6.16.24"), "de").startsWith("This G0148"),
                    "G0148: a beta only, 6.16.24 refused with its text (other languages: English)");
            check("Product_dapengse".equals(h.product) && "Product_dapengfhm".equals(h48.product) && "Product_dapeng".equals(z.product), "products");
            check(h.configCheck && h48.configCheck && !z.configCheck, "config folder check");
            // the X50 Ultra and the Ultra Max install from the trial on 1.2.66 and 1.3.38, 1.2.64 and 1.2.54 give a trial only
            for (String x : new String[] { "G0111", "G0100" }) {
                Catalog.Entry e = c.find(x);
                check(e.build(ReleaseChannel.STABLE) == null && "1.0.10-beta3".equals(e.build(ReleaseChannel.BETA).version)
                        && e.stockVersions().equals(Arrays.asList("v1.2.64", "v1.2.54", "v1.3.38", "v1.2.66")) && !e.stock("v1.2.64").install
                        && !e.stock("v1.2.54").install && e.stock("v1.2.66").install && e.stock("v1.3.38").install,
                        x + ": a beta only, install from the trial on 1.2.66 and 1.3.38: " + e.stockVersions());
            }
            Catalog.Build rb = rs.build(ReleaseChannel.BETA);
            check(rb != null && "1.0.10-beta1".equals(rb.version) && rb.trial && !rb.install && "system_dsu.img".equals(rb.imageName)
                    && rb.size == 719769600L && rb.stock.equals(Arrays.asList("v1.1.42", "v1.1.78", "v1.1.66")) && "mt9681".equals(rs.board), "RS30: its beta, trial only");
            check(p6 != null && !p6.hasTrial() && p6.builds.size() == 2, "Play 6: builds from the computer installer only");
            // G0118 (the Z9X Flagship, the HB's third code): the HB beta as the G0148 in this catalog, which is made without
            // the rules for a trial; the signed catalog gives it no row until an image names it (ro.lumen.models)
            Catalog.Entry h18 = c.find("G0118");
            check(h18 != null && h18.build(ReleaseChannel.STABLE) == null && h18.build(ReleaseChannel.BETA) != null
                    && h18.build(ReleaseChannel.BETA).image.equals(h48.build(ReleaseChannel.BETA).image)
                    && "Product_dapenghm".equals(h18.product) && h18.configCheck && h18.refused.containsKey("v6.16.24")
                    && h18.stockVersions().equals(Collections.singletonList("v6.17.12")),
                    "G0118: the HB beta on 6.17.12 as the G0148, its own stock product, 6.16.24 refused");
            check(c.find("G0119") == null, "no build published, not in the catalog");
            // the published DLP controller is model data (the registry's dlp_controller, tools/devices/dlp_parts.py): the
            // rows of the models with a published fact carry it, every other row none
            for (String x : new String[] { "G0111", "G0100" }) {
                check(c.find(x) != null && "TI DLPC8455".equals(c.find(x).dlpController), x + ": DLP controller " + (c.find(x) == null ? null : c.find(x).dlpController));
            }
            for (Catalog.Entry e : new Catalog.Entry[] { z, h, h48, rs, p6, h18 }) {
                check("".equals(e.dlpController), e.code + ": no published DLP controller, none in its row: " + e.dlpController);
            }
            check(c.releases.equals("https://github.com/Project-Lumen-OS/lumen-os/releases") && c.guide.startsWith("https://github.com/"), "links");
        });
        test("catalog: signature with the list key only, strict format, nothing odd accepted", () -> {
            byte[] b = Bytes.utf8(testCatalogJson());
            List<X509Certificate> mine = Collections.singletonList(IDX_CERT);
            check(Catalog.parse(b, sign(IDX, b), mine, true).find("G0130") != null, "good catalog refused");
            Msg plain = null;
            try { Catalog.parse(b, sign(IDX, b), mine); } catch (Catalog.Bad x) { plain = x.msg; }
            check(plain == Msg.CATALOG_BAD, "an http address taken outside the tests: " + plain);
            for (String c : new String[] { "other key", "no signature", "changed after signing" }) {
                byte[] sig = "other key".equals(c) ? sign(IDX2, b) : "no signature".equals(c) ? null : sign(IDX, b);
                byte[] data = "changed after signing".equals(c) ? Bytes.utf8(testCatalogJson().replace("\"v6.16.24\"", "\"v6.16.25\"")) : b;
                Msg got = null;
                try { Catalog.parse(data, sig, mine, true); } catch (Catalog.Bad x) { got = x.msg; }
                check(got == Msg.CATALOG_BAD_SIG, c + ": " + got);
            }
            Msg got = null;
            try { Catalog.parse(b, sign(IDX, b), Collections.<X509Certificate>emptyList(), true); } catch (Catalog.Bad x) { got = x.msg; }
            check(got == Msg.CATALOG_BAD_SIG, "no list certificate in the app: " + got);
            String j = testCatalogJson();
            String[][] content = {
                { "plain http image", j.replace("http://127.0.0.1:" + PORT + "/Project-Lumen-OS/lumen-os/releases/download/rs30", "http://example.org/rs30") },
                { "unknown way", j.replace("\"way\": \"computer\"", "\"way\": \"usb\"") },
                { "unknown channel", j.replace("\"channel\": \"beta\"", "\"channel\": \"nightly\"") },
                { "install on a computer build", j.replaceFirst("(\"way\": \"computer\"[^}]*\"install\": )false", "$1true") },
                { "model twice", j.replace("\"model\": \"G0148\"", "\"model\": \"G0130\"") },
                { "bad model code", j.replace("\"model\": \"G0058\"", "\"model\": \"G58; x\"") },
                { "a lower-case model code", j.replace("\"model\": \"G0058\"", "\"model\": \"g0058\"") },
                { "a model code of five digits", j.replace("\"model\": \"G0058\"", "\"model\": \"G00580\"") },
                { "a model code of two letters", j.replace("\"model\": \"G0058\"", "\"model\": \"GH058\"") },
                { "other kind", j.replace("\"kind\": \"lumen-installer-catalog\"", "\"kind\": \"lumen-installer-devices\"") },
                { "zero serial", j.replaceFirst("\"serial\": [0-9]+", "\"serial\": 0") },
                { "image not whole blocks", j.replace("\"size\": 719769600", "\"size\": 719769601") },
                { "bad sha256", j.replaceFirst("\"sha256\": \"[0-9a-f]{64}\"", "\"sha256\": \"xyz\"") },
                { "build stock outside the model", j.replace("\"stock\": [\"v1.1.42\"", "\"stock\": [\"v1.1.43\"") },
                { "no certificates", j.replaceAll("\"certs\": \\[[^\\]]*\\]", "\"certs\": []") },
                { "a model without builds", j.replaceFirst("\"builds\": \\[.*?\\]\\}\\]?", "\"builds\": []}") },
                { "a text without English", j.replace("\"en\": \"This G0148", "\"xx\": \"This G0148") },
                { "clears leftovers without install", j.replaceFirst("(\"install\": false, \"clears_leftovers\": )false", "$1true") },
                { "a DLP controller with markup", j.replace("\"dlp_controller\": \"TI DLPC8455\"", "\"dlp_controller\": \"<b>TI DLPC8455</b>\"") },
                { "an empty DLP controller", j.replace("\"dlp_controller\": \"TI DLPC8455\"", "\"dlp_controller\": \"\"") },
                { "a DLP controller of two lines", j.replace("\"dlp_controller\": \"TI DLPC8455\"", "\"dlp_controller\": \"TI\\nDLPC8455\"") },
                { "a DLP controller over 80 characters", j.replace("\"dlp_controller\": \"TI DLPC8455\"", "\"dlp_controller\": \"" + "x".repeat(81) + "\"") },
                { "a DLP controller that is no text", j.replace("\"dlp_controller\": \"TI DLPC8455\"", "\"dlp_controller\": 8455") },
            };
            for (String[] c : content) {
                check(!c[1].equals(j), c[0] + ": the case changed nothing");
                byte[] d = Bytes.utf8(c[1]);
                Msg m = null;
                try { Catalog.parse(d, sign(IDX, d), mine, true); } catch (Catalog.Bad x) { m = x.msg; }
                check(m == Msg.CATALOG_BAD, c[0] + ": " + m);
            }
        });
        test("app: knows no model (no model code, board, channel or support table in its code, script or texts)", () -> {
            List<String> hits = new ArrayList<>();
            Pattern p = Pattern.compile("G0(?!000)[0-9]{3}|H0(?!000)[0-9]{3}|mt9[0-9]{3}|mt5[0-9]{3}|horse_popular|goat_elegant|dragon_healthy|z9x-hb|hb-nogms|hb-test|"
                    + "public-nogms|update-(hb|public|z9x|x50)[a-z0-9-]*\\.json|lumen-os-hb-|\\bZ9X\\b|Play 6|\\bX50\\b|RS30|\\bTITAN\\b|dapeng");
            List<File> scan = new ArrayList<>();
            for (String top : new String[] { "src", "assets", "res", "AndroidManifest.xml" }) scan.addAll(files(new File(APP, top)));
            check(scan.size() > 40, "the files the app is made of: " + scan.size());
            for (File f : scan) {
                if (f.getName().endsWith(".pem") || f.getName().endsWith(".png") || !f.isFile()) continue;
                String t = Bytes.utf8(Files.readAllBytes(f.toPath()));
                Matcher mm = p.matcher(t);
                String where = f.getPath().substring(APP.length() + 1);
                while (mm.find()) hits.add(where + ": " + mm.group());
            }
            check(hits.isEmpty(), "model knowledge in the app: " + hits);
            check(new File(APP, "assets/index/index.x509.pem").isFile() && !new File(APP, "assets/certs").exists(), "only the catalog certificate in assets");
            for (String gone : new String[] { "Index", "ModelSupport", "Erofs" })
                check(!new File(APP, "src/org/lumen/installer/core/" + gone + ".java").exists(), "a model table class is back: " + gone);
        });
        test("download: images and app updates through the one shared download (org.lumen.download), speed and time left on screen", () -> {
            List<String> copies = new ArrayList<>();
            try (java.util.stream.Stream<java.nio.file.Path> w = Files.walk(new File(APP, "src").toPath())) {
                w.map(f -> new File(APP, "src").toPath().relativize(f).toString()).filter(n -> n.endsWith("/ParallelDownload.java") || n.endsWith("/Segments.java")).forEach(copies::add);
            }
            Collections.sort(copies);
            check(copies.equals(Arrays.asList("org/lumen/download/ParallelDownload.java", "org/lumen/download/Segments.java")), "a second copy of the shared download in the app: " + copies);
            String http = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/core/Http.java").toPath()));
            check(http.contains("implements ParallelDownload.Opener") && !http.contains("If-Range") && !http.contains("RandomAccessFile"), "Http downloads files on its own again");
            String eng = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/core/Engine.java").toPath()));
            check(eng.split("downloader\\.run\\(", -1).length == 2 && !eng.contains("http.download("), "the engine downloads past the shared download");
            String ws = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/WorkService.java").toPath()));
            String ma = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/MainActivity.java").toPath()));
            check(ws.contains("Snap.I.progress(s, d, t, speed)"), "the speed does not reach the screen");
            check(ma.contains("renderRate(s);") && ma.contains("R.string.dl_rate") && ma.contains("R.plurals.dl_eta"), "no speed and time left on screen");
            for (String f : new String[] { "res/values/strings.xml", "res/values-ru/strings.xml" }) {
                String x = Bytes.utf8(Files.readAllBytes(new File(APP, f).toPath()));
                check(x.contains("<string name=\"dl_rate\">%1$s/") && x.contains("<plurals name=\"dl_eta\">") && x.contains("%d"), f + ": no speed or time left text");
            }
        });
        test("strings: every message in English and Russian with its arguments, every language folder complete (one language per screen), no long dashes or semicolons", () -> {
            Map<String, String> en = strings(new File(APP, "res/values/strings.xml"));
            Map<String, String> ru = strings(new File(APP, "res/values-ru/strings.xml"));
            check(en.keySet().equals(ru.keySet()), "en and ru keys differ: " + diff(en.keySet(), ru.keySet()));
            for (Msg m : Msg.values()) {
                for (Map<String, String> s : Arrays.asList(en, ru)) {
                    String v = s.get(m.key());
                    if (v == null) { fail("no string " + m.key()); continue; }
                    for (int i = 1; i <= 3; i++) check(v.contains("%" + i + "$s") == (i <= m.args), m.key() + " arg %" + i + "$s: " + v);
                }
            }
            // a language the app is not translated into in full shows English everywhere (a Chinese
            // system got English steps next to Chinese version rows): every folder holds every text, ui_lang names it
            File[] folders = new File(APP, "res").listFiles((dir, n) -> n.startsWith("values-") && new File(dir, n + "/strings.xml").isFile());
            check(folders != null && folders.length >= 1, "no translation folder");
            check("en".equals(en.get("ui_lang")) && "ru".equals(ru.get("ui_lang")), "ui_lang en / ru: " + en.get("ui_lang") + " " + ru.get("ui_lang"));
            for (File f : folders == null ? new File[0] : folders) {
                String l = f.getName().substring("values-".length());
                Map<String, String> t = strings(new File(f, "strings.xml"));
                check(t.keySet().equals(en.keySet()), l + " is not complete: " + diff(en.keySet(), t.keySet()));
                check(l.equals(t.get("ui_lang")), l + " ui_lang " + t.get("ui_lang"));
                for (Map.Entry<String, String> e : t.entrySet()) {
                    String v = e.getValue(), ev = en.get(e.getKey());
                    for (int i = 1; i <= 3; i++) check(ev == null || v.contains("%" + i + "$s") == ev.contains("%" + i + "$s"), l + " " + e.getKey() + " arg " + i);
                    check(v.indexOf(';') < 0 && v.indexOf('\uff1b') < 0 && v.indexOf('\u061b') < 0 && v.indexOf('\u2014') < 0 && v.indexOf('\u2013') < 0, l + " " + e.getKey() + ": " + v);
                }
            }
            for (Map<String, String> s : Arrays.asList(en, ru))
                for (Map.Entry<String, String> e : s.entrySet())
                    check(e.getValue().indexOf('\u2014') < 0 && e.getValue().indexOf('\u2013') < 0, "long dash in " + e.getKey());
            check(!en.containsKey("opt_keep_on") && !en.containsKey("msg_no_stick") && !en.containsKey("msg_stick_no_room"), "the download to a USB stick is gone");
        });
        test("buttons: the first press starts its task once, every later press and OK do nothing until it ends, a failure gives the buttons back", () -> {
            ActionGate g = new ActionGate();
            int[] runs = new int[1];
            check(g.press(Task.RESTART, () -> runs[0]++) && g.held() == Task.RESTART, "first press refused");
            check(!g.press(Task.RESTART, () -> runs[0]++) && !g.press(Task.PREPARE, () -> runs[0]++) && !g.press(Task.REMOVE, () -> runs[0]++),
                    "a second press was taken");
            check(runs[0] == 1, "the restart was asked " + runs[0] + " times");
            // the remote during the restart request: OK, BACK and the arrows do nothing, other keys pass
            check(g.swallows(ActionGate.Key.SELECT, false) && g.swallows(ActionGate.Key.BACK, false) && g.swallows(ActionGate.Key.MOVE, false)
                    && !g.swallows(ActionGate.Key.OTHER, false), "keys during the restart request");
            g.end(Task.PREPARE);
            check(g.held() == Task.RESTART, "the end of another task opened the gate");
            g.end(Task.RESTART);   // failed: a restart that went through never ends
            check(g.held() == null && !g.swallows(ActionGate.Key.SELECT, false) && !g.swallows(ActionGate.Key.BACK, false)
                    && !g.swallows(ActionGate.Key.MOVE, false), "a failure did not give the buttons back");
            check(g.press(Task.RESTART, () -> runs[0]++) && runs[0] == 2, "Restart now after a failure: " + runs[0]);
            g.end(Task.RESTART);
            // a download: OK only on Pause or About, the arrows reach them, BACK leaves the screen (it goes on)
            check(g.press(Task.PREPARE, () -> { }), "prepare refused");
            check(g.swallows(ActionGate.Key.SELECT, false) && !g.swallows(ActionGate.Key.SELECT, true) && !g.swallows(ActionGate.Key.MOVE, false)
                    && !g.swallows(ActionGate.Key.BACK, false), "keys during a download");
            g.end(Task.PREPARE);
            // root work: BACK does nothing
            check(g.press(Task.START, () -> { }) && g.swallows(ActionGate.Key.BACK, false) && g.swallows(ActionGate.Key.MOVE, false), "keys during the start");
            g.end(Task.START);
            boolean threw = false;
            try { g.press(Task.START, () -> { throw new IllegalStateException("no service"); }); } catch (IllegalStateException e) { threw = true; }
            check(threw && g.held() == null, "a start that could not be handed over kept the gate: " + g.held());
            for (Task t : Task.values()) {
                boolean dl = t == Task.PREPARE || t == Task.REPLACE || t == Task.REPLACE_KEEP || t == Task.NEXT;
                check(t.pausable == dl, t + " pausable " + t.pausable);
                check(t.backLeaves == (t == Task.CATALOG || dl), t + " back " + t.backLeaves);
                check(Task.of(t.id()) == t, t + " id " + t.id());
            }
            check(Task.of("stop") == null && Task.of("") == null && Task.of("RESTART") == null, "not a task");
        });
        test("buttons: presses from many threads at once start the task exactly once", () -> {
            ActionGate g = new ActionGate();
            java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            List<Thread> ts = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                Thread t = new Thread(() -> {
                    try { go.await(); } catch (InterruptedException e) { return; }
                    for (int k = 0; k < 200; k++) g.press(k % 2 == 0 ? Task.RESTART : Task.START, runs::incrementAndGet);
                });
                ts.add(t);
                t.start();
            }
            go.countDown();
            for (Thread t : ts) t.join();
            check(runs.get() == 1, "started " + runs.get() + " times");
        });
        test("buttons: every task button of the screen goes through the gate, the remote asks the gate, the service opens it when the task ends", () -> {
            String a = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/MainActivity.java").toPath()));
            String w = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/WorkService.java").toPath()));
            int act = a.indexOf("    void act(Task t) {\n"), actEnd = a.indexOf("\n    }\n", act);
            check(act > 0 && count(a, "startForegroundService(") == 1 && a.indexOf("startForegroundService(") > act && a.indexOf("startForegroundService(") < actEnd,
                    "a task reaches the service outside act()");
            check(a.substring(act, actEnd).contains("Snap.I.gate.press(t, () -> {"), "act() does not take the gate");
            check(count(a, "WorkService.task(this, ") == 2 && a.contains("WorkService.task(this, \"stop\")"), "a task intent outside act()");
            for (String b : new String[] { "btn_prepare, v -> act(Task.PREPARE)", "btn_continue, v -> act(Task.PREPARE)", "btn_restart, v -> act(Task.RESTART)",
                    "btn_again, v -> act(Task.AGAIN)" }) check(a.contains("add(R.string." + b + ")"), "button " + b);
            for (String b : new String[] { "btn_start, () -> act(Task.START)", "btn_replace, () -> act(Task.REPLACE)" }) check(a.contains("R.string." + b + ")"), "confirmed " + b);
            // Prepare the new Lumen OS Live asks first: keep (REPLACE_KEEP, never erases) or erase with the reason (REPLACE)
            int ra = a.indexOf("    void replaceAsked() {\n"), raEnd = a.indexOf("\n    }\n", ra);
            String rq = ra > 0 && raEnd > ra ? a.substring(ra, raEnd) : "";
            check(a.contains("add(R.string.btn_replace, v -> replaceAsked());") && rq.contains("R.string.confirm_replace_keep")
                    && rq.contains("() -> act(Task.REPLACE_KEEP)") && rq.contains("getString(R.string.confirm_replace_erase, getString(keepWhy(k)))")
                    && rq.indexOf("act(Task.REPLACE_KEEP)") < rq.indexOf("act(Task.REPLACE)") && rq.contains("if (k == null || k == Engine.Keep.YES) {"),
                    "the replace question: " + rq);
            String rc = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/NextReceiver.java").toPath()));
            check(rc.contains("if (e.state(\"trial.version\").isEmpty() || !new File(REQUEST).exists()) return;")
                    && rc.contains("WorkService.task(c, Task.NEXT.id())") && w.contains("if (t == Task.NEXT && !Snap.I.busy) Snap.I.gate.press(t, () -> { });")
                    && w.contains("Snap.I.armed = e.replaceTrial(t == Task.REPLACE);") && w.contains("Snap.I.armed = e.replaceTrial(false);"),
                    "the request of Lumen OS Live: receiver and service");
            String mf = Bytes.utf8(Files.readAllBytes(new File(APP, "AndroidManifest.xml").toPath()));
            check(mf.contains("android.permission.RECEIVE_BOOT_COMPLETED") && mf.contains("android:name=\".NextReceiver\"")
                    && mf.contains("<action android:name=\"android.intent.action.BOOT_COMPLETED\" />"), "the receiver in the manifest");
            check(count(a, "R.string.btn_remove, () -> act(Task.REMOVE)") == 2, "remove buttons");
            check(a.contains("                if (Snap.I.busy) return;\n                act(Task.CATALOG);\n") && a.contains("            act(Task.CATALOG);\n"), "catalog");
            check(a.contains("        if (Snap.I.gate.swallows(key(e.getKeyCode()), f != null && f.getTag() == OFFERED)) return true;\n"), "the remote does not ask the gate");
            check(a.contains("        if (held != null) key = \"held:\" + held") && a.contains("            first = add(busyLabel(held), v -> { });\n"), "the busy button");
            check(a.contains("        if (asking != null && asking.isShowing()) return;\n"), "a second question can open");
            for (Task t : Task.values()) check(a.contains("case " + t + ":") || t == Task.RESTART && a.contains("default: return R.string.btn_busy_restart;"), "busy label of " + t);
            int fin = w.indexOf("        } finally {\n"), busy = w.indexOf("            Snap.I.busy = false;\n", fin), end = w.indexOf("            Snap.I.gate.end(t);\n", fin);
            check(fin > 0 && busy > fin && end > busy, "the service does not open the gate after the task: " + fin + " " + busy + " " + end);
            check(w.contains("if (t != null && t != Snap.I.task) Snap.I.gate.end(t);"), "a task the service did not run keeps the gate");
        });
        test("screen: Stable by default and a Beta switch only for a model with both builds, one line for a beta only, no download to a stick", () -> {
            String a = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/MainActivity.java").toPath()));
            check(a.contains("        boolean beta = show && s.det != null && s.det.betaOffered;\n"), "choice condition");
            check(a.contains("        boolean only = show && s.det != null && s.det.betaOnly;\n"), "line condition");
            int ib = a.indexOf("        if (beta) {\n"), io = a.indexOf("        } else if (only) {\n"), ie = a.indexOf("    void toggleForce() {");
            check(ib > 0 && ib < io && io < ie, "blocks " + ib + " " + io + " " + ie);
            Matcher mm = Pattern.compile("R\\.string\\.opt_version_(stable|beta)(_hint)?\\b").matcher(a);
            int n = 0;
            while (mm.find()) { n++; check(mm.start() > ib && mm.start() < io, "Stable / Beta text outside the choice at " + mm.start()); }
            check(n == 4, n + " Stable / Beta texts");
            check(a.contains("getString(R.string.opt_version_beta, s.det.betaVersion)") && a.contains("getString(R.string.opt_version_stable, s.det.stableVersion)"),
                    "the choice names the build versions");
            int il = a.indexOf("R.string.opt_version_beta_only");
            check(il > io && il < ie && il == a.lastIndexOf("R.string.opt_version_beta_only"), "the beta-only line at " + il);
            check(!a.contains("keepOnStick") && !a.contains("opt_keep"), "the download to a USB stick is still on the screen");
            Map<String, String> en = strings(new File(APP, "res/values/strings.xml"));
            check("Only a beta version is available".equals(en.get("opt_version_beta_only")) && en.get("opt_version_beta_hint").startsWith("A beta is a test version."),
                    "en " + en.get("opt_version_beta_only") + " / " + en.get("opt_version_beta_hint"));
        });
        test("screen: no Close button, BACK closes the app wherever the gate lets it through, the sideways keys stay in their row", () -> {
            String a = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/MainActivity.java").toPath()));
            check(!a.contains("btn_close"), "a Close button on the screen");
            for (String f : new String[] { "res/values/strings.xml", "res/values-ru/strings.xml" })
                check(!strings(new File(APP, f)).containsKey("btn_close"), "btn_close still in " + f);
            int dk = a.indexOf("    @Override public boolean dispatchKeyEvent(KeyEvent e) {\n"), dkEnd = a.indexOf("\n    }\n", dk);
            String k = dk > 0 && dkEnd > dk ? a.substring(dk, dkEnd) : "";
            int gate = k.indexOf("if (Snap.I.gate.swallows("), back = k.indexOf("        if (key(e.getKeyCode()) == ActionGate.Key.BACK) {\n");
            check(gate > 0 && back > gate, "BACK is not handled after the gate: " + gate + " " + back);
            check(k.contains("            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) backDown = true;\n"
                    + "            else if (e.getAction() == KeyEvent.ACTION_UP && backDown && !e.isCanceled()) finish();\n            return true;\n"),
                    "BACK does not close the app");
            check(a.contains("        h.removeCallbacks(tick);\n        backDown = false;\n"), "a BACK pressed before a pause closes the app later");
            check(a.contains("            first = addDumpButtons(d);\n") && a.contains("return Engine.dumpAllowed(d) ? addTo(buttons, contrib.dumpLabel(getString(R.string.btn_dump)), v -> askDump()) : null;"),
                    "a refused model: the system info is not the first button");
            check(a.split("if \\(dump != null\\) first = dump;", -1).length == 3 && a.split("Button dump = spark \\? addDumpButtons\\(d\\) : null;", -1).length == 3
                    && a.contains("if (spark && key.matches(\"idle|continue|refused|nocatalog\")) key += \":spark\";"),
                    "a new firmware without a report from this projector: the report button leads (Sparks card)");
            check(a.contains("final View f = first != null ? first : forceBox.getVisibility() == View.VISIBLE ? forceRow : null;"),
                    "no button: the start anyway row does not take the focus");
            int lf = a.indexOf("    void linkFocus() {\n"), lfEnd = a.indexOf("\n    }\n", lf);
            String l = lf > 0 && lfEnd > lf ? a.substring(lf, lfEnd) : "";
            check(l.contains("new LinearLayout[] { forceBox, options, version, buttons }"), "rows of the focus chain");
            check(l.contains("first.setNextFocusLeftId(ownId(first));") && l.contains("last.setNextFocusRightId(ownId(last));")
                    && l.contains("v.setNextFocusLeftId(View.NO_ID);") && l.contains("v.setNextFocusRightId(View.NO_ID);"),
                    "LEFT / RIGHT leave a row");
        });
        test("root job: only known actions, keys and safe values; stale status lines ignored", () -> {
            boolean t1 = false, t2 = false, t3 = false;
            try { new Root.Job("flash", "0123456789abcdef"); } catch (IllegalArgumentException e) { t1 = true; }
            try { new Root.Job("install", "0123456789abcdef").put("IMG", "/data/x;reboot"); } catch (IllegalArgumentException e) { t2 = true; }
            try { new Root.Job("install", "0123456789abcdef").put("CMD", "x"); } catch (IllegalArgumentException e) { t3 = true; }
            check(t1 && t2 && t3, "bad job accepted");
            Root.Result r = Root.parse("LUMENINST_START aaaa\nLUMENINST_DONE aaaa\nLUMENINST_START bbbb\nKV a=1\nLOG hi\nLUMENINST_FAIL bbbb sha image\n", "bbbb");
            check(r.started && r.failed && !r.done && "sha".equals(r.failCode) && "image".equals(r.failDetail) && "1".equals(r.kv("a")), "parse");
            Root.Result s = Root.parse("LUMENINST_START aaaa\nLUMENINST_DONE aaaa\n", "bbbb");
            check(!s.started && !s.done, "stale done counted");
        });
        test("avb: Java tail == avbtool add_hashtree_footer (same key and salt), and avbtool verifies it", () -> {
            long[] sizes = { 4096, 8192, 129 * 4096, 128 * 4096, (3L << 20) + 7 * 4096, 128L * 128 * 4096 + 4096 };
            int i = 0;
            for (long n : sizes) {
                File img = randomFile(new File(TMP, "avb_" + n + ".img"), n, 100 + i++);
                File tail = new File(TMP, "avb_" + n + ".tail");
                AvbTail.Result r = AvbTail.build(img, tail, SALT, AVB, null, null);
                AvbTail.selfCheck(tail, n);
                File ref = new File(TMP, "avb_" + n + ".ref.img");
                Files.copy(img.toPath(), ref.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                run(null, "python3", AVBTOOL, "add_hashtree_footer", "--image", ref.getAbsolutePath(), "--partition_name", "system",
                        "--do_not_generate_fec", "--hash_algorithm", "sha256", "--algorithm", "SHA256_RSA4096",
                        "--key", AVB_PEM, "--salt", Bytes.hex(SALT));
                byte[] all = Files.readAllBytes(ref.toPath());
                byte[] avbTail = Arrays.copyOfRange(all, (int) n, all.length);
                byte[] mine = Files.readAllBytes(tail.toPath());
                check(Arrays.equals(avbTail, mine), "size " + n + ": tail differs from avbtool (" + mine.length + " vs " + avbTail.length + ")");
                check(r.total == all.length, "size " + n + ": total " + r.total + " != " + all.length);
                File cat = new File(TMP, "avb_" + n + ".cat.img");
                Files.write(cat.toPath(), concat(Files.readAllBytes(img.toPath()), mine));
                avbVerify(cat);
                for (File f : new File[] { img, tail, ref, cat }) f.delete();
            }
        });
        test("avb: self-check catches a damaged tail", () -> {
            long n = 200 * 4096;
            File img = randomFile(new File(TMP, "avbbad.img"), n, 9);
            File tail = new File(TMP, "avbbad.tail");
            AvbTail.Result r = AvbTail.build(img, tail, SALT, AVB, null, null);
            byte[] t = Files.readAllBytes(tail.toPath());
            int[] spots = { 5, (int) (r.vbmetaOffset - n) + 300, (int) (r.vbmetaOffset - n) + 256 + 40, t.length - 40 };
            for (int s : spots) {
                byte[] b = t.clone();
                b[s] ^= 0x40;
                Files.write(tail.toPath(), b);
                boolean threw = false;
                try { AvbTail.selfCheck(tail, n); } catch (IOException e) { threw = true; }
                check(threw, "damage at " + s + " not caught");
            }
            boolean threw = false;
            try { AvbTail.build(randomFile(new File(TMP, "odd.img"), 4097, 1), tail, SALT, AVB, null, null); } catch (IOException e) { threw = true; }
            check(threw, "image not a multiple of 4096 accepted");
        });
        test("avb: an image that already carries its own footer (a trial image like the RS30's) gets the outer footer, avbtool verifies it", () -> {
            File img = IMG_FOOTER;
            File tail = new File(TMP, "footer.tail");
            AvbTail.Result r = AvbTail.build(img, tail, SALT, AVB, null, null);
            AvbTail.selfCheck(tail, img.length());
            File cat = new File(TMP, "footer.cat.img");
            Files.write(cat.toPath(), concat(Files.readAllBytes(img.toPath()), Files.readAllBytes(tail.toPath())));
            check(r.total == cat.length() && cat.length() % 4096 == 0, "total " + r.total + " / " + cat.length());
            avbVerify(cat);
            byte[] head = Arrays.copyOf(Files.readAllBytes(cat.toPath()), (int) IMG_PLAIN.length());
            check(Arrays.equals(head, Files.readAllBytes(IMG_PLAIN.toPath())), "the file system part changed");
            cat.delete();
            tail.delete();
        });
    }

    static byte[] concat(byte[] a, byte[] b) { byte[] c = Arrays.copyOf(a, a.length + b.length); System.arraycopy(b, 0, c, a.length, b.length); return c; }

    /** what Engine.dumpUrls answers when the unit's value is taken as it is, no filter on it (the merge base for the unit's
     *  property; the catalog's list is filtered to Lumen names in every build since the catalog round) */
    static List<String> legacyDumpUrls(Catalog c, String unit) {
        String image = c == null ? "" : String.join(" ", org.lumen.report.ReportUrl.ours(c.reports));
        return unit.isEmpty() && image.isEmpty() ? org.lumen.report.ReportUrl.DEFAULTS : org.lumen.report.ReportUrl.choose(unit, image);
    }

    static byte[] fx(String n) throws IOException { return Files.readAllBytes(new File(APP, "test/fixtures/" + n).toPath()); }

    static List<File> files(File f) {
        List<File> out = new ArrayList<>();
        File[] l = f.listFiles();
        if (l == null) { if (f.isFile()) out.add(f); return out; }
        for (File c : l) out.addAll(files(c));
        return out;
    }

    /** the real certificates of a model, from the catalog built from the recorded releases */
    static List<X509Certificate> appCerts(String model) throws Exception { return realCatalog().find(model).certs; }

    static Map<String, String> strings(File f) throws IOException {
        Map<String, String> m = new java.util.TreeMap<>();
        Matcher x = Pattern.compile("<string name=\"([^\"]+)\">(.*?)</string>", Pattern.DOTALL).matcher(Bytes.utf8(Files.readAllBytes(f.toPath())));
        while (x.find()) m.put(x.group(1), x.group(2));
        return m;
    }

    static String diff(java.util.Set<String> a, java.util.Set<String> b) {
        java.util.Set<String> d = new java.util.TreeSet<>(a);
        d.removeAll(b);
        java.util.Set<String> e = new java.util.TreeSet<>(b);
        e.removeAll(a);
        return d + " / " + e;
    }

    // =========================================================================================== script
    static Root.Result script(FakeProjector fp, Root.Job j) throws Exception {
        return fp.root(j, null, 60_000L);
    }

    /** the shells that the root script has to run under: that of this computer and mksh, which every projector has */
    static List<String> shells() {
        List<String> shells = new ArrayList<>(Arrays.asList("/bin/sh"));
        String mk = System.getenv("LI_MKSH");
        if (mk == null || mk.isEmpty()) for (String c : new String[] { "/opt/homebrew/bin/mksh", "/usr/local/bin/mksh", "/usr/bin/mksh", "/bin/mksh" }) if (new File(c).canExecute()) { mk = c; break; }
        if (mk != null && new File(mk).canExecute()) shells.add(mk);
        else if ("1".equals(System.getenv("LI_NO_MKSH"))) System.out.println("     WARN: no mksh, the stock shell run is skipped (LI_NO_MKSH=1)");
        else fail("no mksh for the stock shell run: brew install mksh (Mac), apt install mksh (Linux), LI_MKSH=path, or LI_NO_MKSH=1 to skip");
        return shells;
    }

    /** a job in the room of lumen_jump.sh on a projector of its own, the image and its tail beside it */
    static Root.Job roomJob(FakeProjector fp, String action) throws Exception {
        File img = new File(fp.files, "image.img"), tail = new File(fp.files, "image.tail");
        if (!img.exists()) Files.copy(IMG_PLAIN.toPath(), img.toPath());
        Bytes.writeFile(tail, new byte[4096]);
        return new Root.Job(action, Root.newNonce()).put("IMG", img.getAbsolutePath()).put("TAIL", tail.getAbsolutePath())
                .put("IMG_SIZE", String.valueOf(img.length())).put("TAIL_SIZE", "4096").put("TOTAL", String.valueOf(img.length() + 4096))
                .put("USERDATA", "8589934592").put("IMG_SHA", Bytes.sha256File(img, null, null)).put("TAIL_SHA", Bytes.sha256File(tail, null, null))
                .put("NEED_KIB", "1").put("MODEL", "G0130").put("JUMP_META", "cache");
    }

    /** the trial services of the made-up projector that still run */
    static List<String> gsids(FakeProjector fp) throws Exception {
        List<String> alive = new ArrayList<>();
        File pids = new File(fp.root, "gsid.pids");
        if (pids.exists()) for (String p : Bytes.utf8(Files.readAllBytes(pids.toPath())).trim().split("\\s+"))
            // killed a moment ago: given half a second to be gone
            for (int i = 0; ; i++) {
                if (!ProcessHandle.of(Long.parseLong(p)).map(ProcessHandle::isAlive).orElse(false)) break;
                if (i == 10) { alive.add(p); break; }
                Thread.sleep(50);
            }
        return alive;
    }

    static void scriptTests() throws Exception {
        test("room: every call of the trial tool gets a trial service that nobody has asked before (that of Android 11 ends after its last client, the next one is outside the room), under both shells", () -> {
            for (String sh : shells()) {
                String tag = new File(sh).getName() + ": ";
                FakeProjector fp = projector("room_" + new File(sh).getName(), "G0130");
                fp.shell = sh;
                Root.Result pr = script(fp, roomJob(fp, "probe"));
                check(pr.done && "0".equals(pr.kv("trial_installed")) && "1".equals(pr.kv("gsi_tool")), tag + "probe: " + pr.failCode + " " + pr.kv);
                Root.Result in = script(fp, roomJob(fp, "install"));
                check(in.done && "1".equals(in.kv("armed")) && fp.gsiImage().length() == IMG_PLAIN.length() + 4096, tag + "install: " + in.failCode + " " + in.failDetail + " " + in.log);
                new File(fp.root, "metadata/gsi/dsu/one_shot_boot").delete();
                Root.Result en = script(fp, roomJob(fp, "enable"));
                check(en.done && fp.calls().contains("gsi_tool enable --single-boot"), tag + "enable: " + en.failCode + " " + en.log);
                Root.Result dump = script(fp, roomJob(fp, "dump"));
                String said = Bytes.utf8(Files.readAllBytes(new File(fp.files, "root/dump/gsi_status.txt").toPath()));
                check(dump.done && said.startsWith("installed"), tag + "the system info asks outside: " + said);
                check(script(fp, roomJob(fp, "remove")).done && !fp.gsiImage().exists(), tag + "remove: " + fp.calls());
                check(!fp.calls().contains("outside "), tag + "a call was answered outside the room: " + fp.calls());
                int asked = 0;
                for (String c : fp.calls().split("\n")) if (c.startsWith("gsi_tool ")) asked++;
                check(asked > 8 && Files.readAllLines(new File(fp.root, "gsid.pids").toPath()).size() == asked, tag + asked + " calls");
                check(gsids(fp).isEmpty(), tag + "left running: " + gsids(fp));
                check(!fp.calls().contains("crashed"), tag + "started while the name of the last one was still listed: " + fp.calls());
                // one that crashes at its start is started again
                fp.flag("gsid_crash_once", true);
                pr = script(fp, roomJob(fp, "probe"));
                check(pr.done && fp.calls().contains("gsid crashed") && pr.log.contains("gsi_tool: normal") && !fp.calls().contains("outside ") && gsids(fp).isEmpty(), tag + "after a crash: " + pr.log);
                // a projector without the tool: still said so
                FakeProjector no = projector("room_no_" + new File(sh).getName(), "G0130");
                no.shell = sh;
                new File(no.bin, "gsi_tool").delete();
                check("0".equals(script(no, roomJob(no, "probe")).kv("gsi_tool")) && "no_gsi_tool".equals(script(no, roomJob(no, "install")).failCode), tag + "no tool");
            }
        });
        test("room: one that init has started outside the room stays, that of the room ends with it; outside a room no trial service is touched", () -> {
            FakeProjector fp = projector("room_end", "G0130");
            Root.Result in = script(fp, roomJob(fp, "install"));
            check(in.done && gsids(fp).isEmpty(), "left running: " + gsids(fp));
            // the last one of the next job counts as one outside: it stays
            File g = new File(fp.bin, "gsid");
            FakeProjector.exe(g, Bytes.utf8(Files.readAllBytes(g.toPath())).replace("exec sleep", "echo $$ >\"$F/gsid.outside\"\nexec sleep"));
            Root.Result pr = script(fp, roomJob(fp, "probe"));
            List<String> on = gsids(fp);
            check(pr.done && on.size() == 1, "one outside the room was ended: " + on);
            for (String p : on) ProcessHandle.of(Long.parseLong(p)).ifPresent(ProcessHandle::destroyForcibly);
            String jump = Bytes.utf8(Files.readAllBytes(new File("assets/lumen_jump.sh").toPath()));
            check(!Pattern.compile("gsid\\s*&").matcher(jump).find(), "a service started without waiting for it");
            FakeProjector fn = projector("room_none", "G0130");
            Root.Job j = roomJob(fn, "install");
            j.params.remove("JUMP_META");
            check(script(fn, j).done && !new File(fn.root, "gsid.pids").exists() && !fn.calls().contains("setprop"), "without a room: " + fn.calls());
        });
        test("room: a trial service that does not answer ends the job with a word of its own, in time and before the tool is called", () -> {
            for (String sh : shells()) {
                FakeProjector fp = projector("room_dumb_" + new File(sh).getName(), "G0130");
                fp.shell = sh;
                fp.flag("gsid_dumb", true);
                Root.Result r = script(fp, roomJob(fp, "install"));
                check(r.failed && "gsid_room".equals(r.failCode) && r.failDetail.contains("does not answer") && !fp.calls().contains("gsi_tool install"),
                        sh + ": " + r.failCode + " " + r.failDetail + " " + fp.calls());
                check(gsids(fp).isEmpty(), sh + " left running: " + gsids(fp));
            }
        });
        test("script: a failed install names the code and the last words of the trial tool, not those of the wipe after it; the trial service's own error comes first", () -> {
            for (String sh : shells()) for (boolean room : new boolean[] { false, true }) {
                String tag = new File(sh).getName() + (room ? " in a room: " : ": ");
                FakeProjector fp = projector("why_" + new File(sh).getName() + room, "G0130");
                fp.shell = sh;
                fp.flag("fail_half", true);
                Root.Job j = roomJob(fp, "install");
                if (!room) j.params.remove("JUMP_META");
                Root.Result r = script(fp, j);
                check(r.failed && "gsi_install".equals(r.failCode) && "rc 74, half an install".equals(r.failDetail) && fp.calls().contains("gsi_tool wipe")
                        && r.kv("trial_left").isEmpty(), tag + r.failCode + " " + r.failDetail + " " + r.kv);
                // the log of the system: only since the call, only errors of gsid
                FakeProjector.exe(new File(fp.bin, "logcat"), "#!/bin/sh\ncase \"$*\" in '-d -v raw -t '[01][0-9]-[0-3][0-9]' '*':'*':'*.000' -s gsid:E') ;; *) echo \"asked $*\"; exit 0 ;; esac\n"
                        + "echo '--------- beginning of system'\necho 'first error'\necho 'Failed to mkdir /metadata/gsi/dsu/dsu: No such file or directory'\n");
                Root.Job k = roomJob(fp, "install");
                if (!room) k.params.remove("JUMP_META");
                r = script(fp, k);
                check("rc 74, Failed to mkdir /metadata/gsi/dsu/dsu: No such file or directory".equals(r.failDetail) && r.log.contains("gsid: first error")
                        && r.log.contains("gsi_tool: half an install"), tag + r.failDetail + " " + r.log);
            }
        });
        test("script: the bar that the trial tool draws in front of its error in the same line (a carriage return, a step, colours) is no reason", () -> {
            StringBuilder bar = new StringBuilder();
            for (int i = 0; i <= 80; i++) bar.append(String.format("\r%-15s%6d%% \u001b[32m[%s%s\u001b[0m\u001b[32m]\u001b[0m", "write system", i * 100 / 80, "=".repeat(i), "-".repeat(80 - i)));
            for (String sh : shells()) {
                FakeProjector fp = projector("bar_" + new File(sh).getName(), "G0130");
                fp.shell = sh;
                for (String[] c : new String[][] {
                        { bar + "Could not commit live image data: error code 1\n", "rc 74, Could not commit live image data: error code 1" },
                        { bar + "Could not commit [80%] of it\n" + bar + "\n", "rc 74, Could not commit [80%] of it" },
                        { "no bytes left in stream\n" + bar, "rc 74, no bytes left in stream" },
                        { bar + "\n", "rc 74" } }) {
                    Bytes.writeFile(new File(fp.root, "fail_half"), Bytes.utf8(c[0]));
                    Root.Job j = roomJob(fp, "install");
                    j.params.remove("JUMP_META");
                    Root.Result r = script(fp, j);
                    check("gsi_install".equals(r.failCode) && c[1].equals(r.failDetail), sh + ": " + r.failCode + " [" + r.failDetail + "] and not " + c[1]);
                }
            }
        });
        test("room: files that the wipe after a failed install has left are seen and named, in the data and in the metadata; the next install clears them first", () -> {
            for (String sh : shells()) {
                FakeProjector fp = projector("room_left_" + new File(sh).getName(), "G0130");
                fp.shell = sh;
                fp.flag("fail_half", true);
                File half = new File(fp.root, "data/gsi/dsu/userdata_gsi.img.0000"), mark = new File(fp.root, "metadata/gsi/dsu/install_dir"), last = new File(fp.root, "metadata/gsi/dsu/active");
                check(last.createNewFile(), "the name of the last trial stays after every wipe and is none");
                Root.Result r = script(fp, roomJob(fp, "install"));
                check("gsi_install".equals(r.failCode) && r.kv("trial_left").isEmpty() && !half.exists() && last.exists() && count(fp.calls(), "gsi_tool wipe") == 1, sh + " clean: " + r.kv + " " + r.log);
                fp.flag("wipe_nothing", true);
                r = script(fp, roomJob(fp, "install"));
                check("gsi_install".equals(r.failCode) && "1".equals(r.kv("trial_left")) && half.exists() && r.log.contains("left: " + half.getPath()), sh + " data: " + r.kv + " " + r.log);
                check(half.delete() && mark.createNewFile(), "one file in the metadata alone");
                fp.flag("fail_half", false);
                fp.flag("fail_install", true);
                r = script(fp, roomJob(fp, "install"));
                check("1".equals(r.kv("trial_left")) && r.log.contains("left: " + mark.getPath()), sh + " metadata: " + r.kv + " " + r.log);
                // the check before a start hears how much it is, and nothing of it for a trial that is installed
                Bytes.writeFile(half, new byte[3 << 20]);
                r = script(fp, roomJob(fp, "probe"));
                check(r.kvLong("trial_left_kib", 0) >= 3072 && r.kvLong("trial_left_kib", 0) < 4096, sh + " the room they take: " + r.kv);
                File installed = new File(fp.root, "metadata/gsi/dsu/install_status");
                check(installed.createNewFile(), "a trial");
                r = script(fp, roomJob(fp, "probe"));
                check("1".equals(r.kv("trial_installed")) && !r.kv.containsKey("trial_left_kib"), sh + " an installed one: " + r.kv);
                check(installed.delete() && half.delete(), "gone");
                // the check before the install ends the job: what the first removal has left is said too
                r = script(fp, roomJob(fp, "install").put("NEED_KIB", "99999999"));
                check("no_space".equals(r.failCode) && "1".equals(r.kv("trial_left")), sh + " no space, files left: " + r.failCode + " " + r.kv);
                fp.flag("wipe_nothing", false);
                r = script(fp, roomJob(fp, "install").put("NEED_KIB", "99999999"));
                check("no_space".equals(r.failCode) && r.kv("trial_left").isEmpty() && !mark.exists(), sh + " no space, nothing left: " + r.failCode + " " + r.kv);
                // a first removal that leaves something and a second one that does not: nothing is left
                check(mark.createNewFile(), "a file again");
                fp.flag("wipe_once_nothing", true);
                r = script(fp, roomJob(fp, "install"));
                check("gsi_install".equals(r.failCode) && r.kv.containsKey("trial_left") && r.kv("trial_left").isEmpty() && !mark.exists(), sh + " the second removal: " + r.failCode + " " + r.kv);
                check(mark.createNewFile(), "and again");
                fp.flag("fail_install", false);
                int wipes = count(fp.calls(), "gsi_tool wipe");
                r = script(fp, roomJob(fp, "install"));
                check(r.done && count(fp.calls(), "gsi_tool wipe") == wipes + 1 && fp.calls().lastIndexOf("gsi_tool wipe") < fp.calls().lastIndexOf("gsi_tool install"), sh + " again: " + r.failCode + " " + r.log);
            }
        });
        test("script: probe reports root, gsi_tool, free KiB, super KiB; read only", () -> {
            FakeProjector fp = projector("sprobe", "G0130");
            Root.Result r = script(fp, new Root.Job("probe", Root.newNonce()));
            check(r.done, "probe not done: " + r.failCode + " " + r.log);
            check("G0130".equals(r.kv("model")) && "1".equals(r.kv("gsi_tool")) && "1".equals(r.kv("metadata_gsi")), "kv " + r.kv);
            check(String.valueOf(40L << 20).equals(r.kv("data_free_kib")) && "3383296".equals(r.kv("super_kib")), "space kv " + r.kv);
            check("0".equals(r.kv("trial_installed")) && "1".equals(r.kv("virtual_ab")), "trial kv " + r.kv);
            check(!fp.calls().contains("install") && !fp.calls().contains("wipe") && !fp.calls().contains("enable"), "probe wrote: " + fp.calls());
        });
        test("script: writes only for the model the app checked (MODEL = the projector's own code), even if called directly", () -> {
            // the script knows no model: a write job without MODEL, with another model's code or with junk is refused
            String[][] cases = { { "G0111", null }, { "G0111", "G0082" }, { "G0130", "G0148" }, { "G0130", "G013" }, { "G0118", "" },
                    { "H0062", "G0062" }, { "H0062", "h0062" }, { "G0111", "H0062" } };
            for (String[] c : cases) {
                FakeProjector fp = projector("sw_" + c[0] + "_" + c[1], c[0]);
                File img = new File(fp.files, "image.img"), tail = new File(fp.files, "image.tail");
                Files.copy(IMG_PLAIN.toPath(), img.toPath());
                Bytes.writeFile(tail, new byte[4096]);
                Root.Job j = new Root.Job("install", Root.newNonce()).put("IMG", img.getAbsolutePath()).put("TAIL", tail.getAbsolutePath())
                        .put("IMG_SIZE", String.valueOf(img.length())).put("TAIL_SIZE", "4096").put("TOTAL", String.valueOf(img.length() + 4096))
                        .put("USERDATA", "8589934592").put("IMG_SHA", Bytes.sha256File(img, null, null))
                        .put("TAIL_SHA", Bytes.sha256File(tail, null, null)).put("NEED_KIB", "1");
                if (c[1] != null && !c[1].isEmpty()) j.put("MODEL", c[1]);
                Root.Result r = script(fp, j);
                String what = c[0] + " with MODEL=" + c[1];
                check(r.failed && "not_allowed".equals(r.failCode), what + ": " + r.failCode);
                check(!fp.calls().contains("gsi_tool install"), what + ": gsi_tool install ran");
                Root.Job en = new Root.Job("enable", Root.newNonce());
                if (c[1] != null && !c[1].isEmpty()) en.put("MODEL", c[1]);
                Root.Result e = script(fp, en);
                check(e.failed && "not_allowed".equals(e.failCode), what + " enable: " + e.failCode);
            }
            // the same job with the projector's own code goes on (to the next check: nothing installed here)
            FakeProjector fp = projector("sw_own", "G0111");
            Root.Result r = script(fp, new Root.Job("enable", Root.newNonce()).put("MODEL", "G0111"));
            check(r.failed && "not_installed".equals(r.failCode), "own model: " + r.failCode);
            // a model code of another letter (the overseas H0062) is a model code too
            FakeProjector fh = projector("sw_own_h", "H0062");
            Root.Result rh = script(fh, new Root.Job("enable", Root.newNonce()).put("MODEL", "H0062"));
            check(rh.failed && "not_installed".equals(rh.failCode), "own model of another letter: " + rh.failCode);
            // a projector that reports a code of a shape no catalog has (3 or 13 characters): nothing written for it
            for (String odd : new String[] { "G01", "G0111G0111G01" }) {
                FakeProjector fo = projector("sw_odd" + odd.length(), "G0111");
                fo.props.put("ro.boot.xgimi.modelname", odd);
                Root.Result ro = script(fo, new Root.Job("enable", Root.newNonce()).put("MODEL", odd));
                check(ro.failed && "not_allowed".equals(ro.failCode), "own model " + odd + ": " + ro.failCode);
            }
            String sh = Bytes.utf8(Files.readAllBytes(new File(SCRIPT).toPath()));
            check(!Pattern.compile("G0[0-9]{3}").matcher(sh).find() && !sh.contains("WRITE_MODELS"), "the script names a model");
        });
        test("script: enable without a picture store, or from an APK without lumen_carry.sh, arms and copies nothing", () -> {
            FakeProjector fp = projector("scarry", "G0111");
            fp.props.put("ro.vendor.build.fingerprint", "XGIMI/horse_popular/horse_popular:14/UP1A/1.2.64:user/release-keys");
            Bytes.writeFile(new File(fp.root, "metadata/gsi/dsu/install_status"), Bytes.utf8("ok"));
            Root.Result r = script(fp, new Root.Job("enable", Root.newNonce()).put("MODEL", "G0111"));
            check(r.done && "1".equals(r.kv("armed")) && "none".equals(r.kv("carry")), "no store: " + r.failCode + " " + r.kv);
            check(!new File(fp.root, "metadata/lumen_carry").exists(), "a copy without a store");
            File db = new File(fp.root, "data/xgimidisp.db");
            db.getParentFile().mkdirs();
            Bytes.writeFile(db, Bytes.utf8("SQLite format 3\u0000rows"));
            fp.withCarry = false;
            r = script(fp, new Root.Job("enable", Root.newNonce()).put("MODEL", "G0111"));
            check(r.done && "1".equals(r.kv("armed")) && "none".equals(r.kv("carry")), "no script: " + r.failCode + " " + r.kv);
            check(!new File(fp.root, "metadata/lumen_carry").exists(), "a copy without the script");
            fp.withCarry = true;
            r = script(fp, new Root.Job("enable", Root.newNonce()).put("MODEL", "G0111"));
            check(r.done && "saved".equals(r.kv("carry")) && new File(fp.root, "metadata/lumen_carry/xgimidisp.db").isFile(), "store: " + r.kv);
            check(!new File(fp.files, "root/carry.out").exists(), "carry.out left behind");
        });
        test("script: the statistics choice of the screen goes to /metadata/lumen_choice, only 0 or 1, never a failure", () -> {
            FakeProjector fp = projector("schoice", "G0111");
            fp.props.put("ro.vendor.build.fingerprint", "XGIMI/horse_popular/horse_popular:14/UP1A/1.2.64:user/release-keys");
            Bytes.writeFile(new File(fp.root, "metadata/gsi/dsu/install_status"), Bytes.utf8("ok"));
            File ch = new File(fp.root, "metadata/lumen_choice");
            for (String v : new String[] { "0", "1" }) {
                Root.Result r = script(fp, new Root.Job("enable", Root.newNonce()).put("MODEL", "G0111").put("STATS", v));
                check(r.done && "saved".equals(r.kv("choice")) && ("LUMEN-CHOICE-V1\nstats=" + v + "\n").equals(Bytes.utf8(Files.readAllBytes(ch.toPath()))),
                        "stats " + v + ": " + r.kv);
                check(!new File(fp.root, "metadata/lumen_choice.tmp").exists(), "no temporary file left");
            }
            for (String v : new String[] { "", "2", "yes" }) {
                Root.Job j = new Root.Job("enable", Root.newNonce()).put("MODEL", "G0111");
                if (!v.isEmpty()) j.put("STATS", v);
                Root.Result r = script(fp, j);
                check(r.done && "1".equals(r.kv("armed")) && "none".equals(r.kv("choice")), "stats '" + v + "': " + r.kv);
            }
        });
        test("script: job.conf with shell syntax is ignored, not run", () -> {
            FakeProjector fp = projector("sinj", "G0130");
            File rd = new File(fp.files, "root");
            rd.mkdirs();
            File sc = new File(rd, "lumen_installer.sh");
            Files.copy(new File(SCRIPT).toPath(), sc.toPath());
            File pwn = new File(fp.root, "pwned");
            Bytes.writeFile(new File(rd, "job.conf"), Bytes.utf8("ACTION=probe$(touch " + pwn + ")\nNONCE=00000000000000aa\nIMG=`touch " + pwn + "`\n"));
            File st = new File(rd, "status.txt");
            Bytes.writeFile(st, new byte[0]);
            Root.Result r = fp.runScript(sc, st, "00000000000000aa", null);
            check(r.failed && "bad_job".equals(r.failCode), "injected action accepted: " + r.failCode);
            check(!pwn.exists(), "injected command ran");
        });
        test("script: not root -> not_root, nothing run", () -> {
            FakeProjector fp = projector("suid", "G0130");
            Bytes.writeFile(new File(fp.root, "uid"), Bytes.utf8("10123\n"));
            Root.Result r = script(fp, new Root.Job("probe", Root.newNonce()));
            check(r.failed && "not_root".equals(r.failCode), "uid: " + r.failCode);
        });
        test("script: shell syntax (sh -n)", () -> run(null, "/bin/sh", "-n", SCRIPT));
    }

    // =========================================================================================== flows
    static Tgt RS30() { return new Tgt("G0155", ReleaseChannel.BETA); }

    static Pub ver(String v) {
        Pub p = new Pub();
        p.version = v;
        return p;
    }

    static String day(long serial) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT);
        f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return f.format(new java.util.Date(serial * 1000L));
    }

    static long servedSerial() { return Long.parseLong(Json.num(CAT, "serial")); }

    /** the catalog served now with another serial */
    static String withSerial(long serial) { return testCatalogJson().replaceFirst("\"serial\": [0-9]+", "\"serial\": " + serial); }

    /** the catalog served now with its serial raised by add (CAT keeps it for the next publish) */
    static void serial(long add) throws Exception {
        CAT.put("serial", servedSerial() + add);
        publishCatalog();
    }

    static void flowTests() throws Exception {
        test("flow HB: check, download, verify, prepare, start; gsi_tool gets image + footer; one-shot armed", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("hb", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll(), "prepareAll: " + r);
            check(r.has(Msg.HANDOVER_NO) && "1.0.9".equals(r.argsOf(Msg.HANDOVER_NO)), "handover message: " + r.msgs);
            check(!fp.calls().contains("gsi_tool install"), "installed before start");
            long tail = e.tailFile().length();
            // the user's picture store of the XGIMI system and the names of their own modes (lumen_carry.sh save)
            fp.props.put("ro.vendor.build.fingerprint", "XGIMI/goat_elegant/goat_elegant:14/UP1A/6.16.24:user/release-keys");
            File db = new File(fp.root, "data/xgimidisp.db");
            db.getParentFile().mkdirs();
            Bytes.writeFile(db, Bytes.utf8("SQLite format 3\u0000picture rows of the user"));
            new File(fp.root, "settings").mkdirs();
            Bytes.writeFile(new File(fp.root, "settings/system.customize_data_key"), Bytes.utf8("[{\"id\":101,\"name\":\"Night\"}]"));
            check(e.start(), "start: " + r);
            File carry = new File(fp.root, "metadata/lumen_carry");
            String cc = Bytes.utf8(Bytes.readFile(new File(carry, "carry.conf"), 1 << 16));
            check(cc.contains("\nmodel=G0130\n") && cc.contains("\nfile=xgimidisp.db " + Bytes.sha256File(db, null, null) + " " + db.length() + "\n")
                    && cc.contains("\nset=system:customize_data_key "), "picture copy for Lumen OS Live: " + cc);
            check(Arrays.equals(Files.readAllBytes(new File(carry, "xgimidisp.db").toPath()), Files.readAllBytes(db.toPath())), "picture copy differs");
            check(r.log.toString().contains("carry: result saved"), "carry not in the log: " + r.log);
            String calls = fp.calls();
            long total = IMG_PLAIN.length() + tail;
            check(calls.contains("gsi_tool install --gsi-size " + total + " --userdata-size 8589934592 --no-reboot"), "install call: " + calls);
            check(calls.indexOf("gsi_tool enable --single-boot") > calls.indexOf("gsi_tool install"), "enable after install: " + calls);
            check(!Pattern.compile("(?m)^reboot").matcher(calls).find(), "rebooted on its own");
            check(new File(fp.root, "metadata/gsi/dsu/one_shot_boot").exists(), "one-shot not armed");
            File g = fp.gsiImage();
            check(g.length() == total, "gsi stream " + g.length() + " != " + total);
            byte[] head = new byte[(int) IMG_PLAIN.length()];
            try (RandomAccessFile f = new RandomAccessFile(g, "r")) { f.readFully(head); }
            check(Arrays.equals(head, Files.readAllBytes(IMG_PLAIN.toPath())), "image part of the stream differs");
            avbVerify(g);
            check(!e.imageFile().exists() && !e.tailFile().exists(), "download not freed after the install");
            check("1.0.9".equals(e.state("trial.version")), "trial not recorded");
            // nobody has refused statistics, so Lumen OS Live gets no choice, and the installed system asks in its own setup
            check(!new File(fp.root, "metadata/lumen_choice").exists(), "a choice that nobody made");
            PingSink.take();
            e.reboot();   // the fake projector never goes down
            check(matches(fp.calls(), "(?m)^reboot") == 1 && r.last() == Msg.REBOOT_FAILED, "reboot: " + r);
            // one statistics ping before the restart: the event, the unit of the serial, never the serial
            List<String> pings = PingSink.take();
            String unit = org.lumen.privacy.UnitId.of(e.unitSerial);
            check(pings.size() == 1 && pings.get(0).contains(",\"event\":\"live_prepare\"}") && pings.get(0).contains("\"unit\":\"" + unit + "\"")
                    && pings.get(0).contains("\"version\":\"1.0.9\"") && pings.get(0).contains("\"trial\":true")
                    && !pings.get(0).contains("serial") && (e.unitSerial.isEmpty() || !pings.get(0).contains(e.unitSerial)), "the Live ping: " + pings);
            Rec r2 = new Rec();
            // up to 1.0.17 the app had a switch: who had turned it off there has refused, and the next system hears that
            java.util.Properties kept = new java.util.Properties();
            try (java.io.InputStream in = new java.io.FileInputStream(new File(e.imageFile().getParentFile(), "state.properties"))) { kept.load(in); }
            kept.setProperty("stats", "0");
            try (java.io.OutputStream out = new java.io.FileOutputStream(new File(e.imageFile().getParentFile(), "state.properties"))) { kept.store(out, null); }
            Engine e2 = engine(fp, r2);
            check(!e2.check() && e2.trial == TrialState.OURS && r2.has(Msg.TRIAL_INSTALLED), "second check: " + r2);
            new File(fp.root, "metadata/gsi/dsu/one_shot_boot").delete();   // first stage consumed it
            Bytes.writeFile(db, Bytes.utf8("SQLite format 3\u0000changed on the XGIMI system"));
            check(e2.enableAgain() && new File(fp.root, "metadata/gsi/dsu/one_shot_boot").exists(), "enable again: " + r2);
            check("LUMEN-CHOICE-V1\nstats=0\n".equals(Bytes.utf8(Files.readAllBytes(new File(fp.root, "metadata/lumen_choice").toPath()))), "a refusal from before");
            check(Arrays.equals(Files.readAllBytes(new File(carry, "xgimidisp.db").toPath()), Files.readAllBytes(db.toPath())),
                    "enable again did not take the newer picture store");
            check(e2.removeTrial() && fp.calls().contains("gsi_tool wipe") && !fp.gsiImage().exists(), "remove: " + r2);
            Rec r3 = new Rec();
            check(engine(fp, r3).check(), "check after remove: " + r3);
        });
        test("restart: two presses of Restart now ask for one restart, a projector still running after the wait shows why and offers the button again", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("hbrestart", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            ActionGate g = new ActionGate();
            List<Thread> work = new ArrayList<>();
            // the service as WorkService runs it: the task on its own thread, the gate opens when it ends
            Runnable service = () -> {
                Thread t = new Thread(() -> { try { e.reboot(); } finally { g.end(Task.RESTART); } });
                work.add(t);
                t.start();
            };
            check(g.press(Task.RESTART, service), "first press");
            check(!g.press(Task.RESTART, service) && g.swallows(ActionGate.Key.SELECT, false) && g.swallows(ActionGate.Key.BACK, false),
                    "a second press during the restart request was taken");
            for (int i = 0; i < work.size(); i++) work.get(i).join();
            check(work.size() == 1 && count(fp.rootActions.toString(), "reboot") == 1 && matches(fp.calls(), "(?m)^reboot") == 1, "restarts asked: " + fp.rootActions);
            check(!fp.routes.isEmpty() && fp.routes.stream().allMatch("service"::equals), "a restart before any check takes the route of the projector's row: " + fp.routes);
            check(r.last() == Msg.REBOOT_FAILED && r.has(Msg.REBOOTING) && g.held() == null, "after the wait: " + r + " gate " + g.held());
            check(g.press(Task.RESTART, service), "Restart now after the failure");
            for (int i = 0; i < work.size(); i++) work.get(i).join();
            check(matches(fp.calls(), "(?m)^reboot") == 2, "second restart: " + fp.calls());
            // the projector gets the whole wait to go down before the button comes back
            Engine.Config slow = cfg();
            slow.rebootWaitMs = 2500;
            Rec r3 = new Rec();
            new Engine(fp, slow, r3).reboot();
            // the wait alone, however slow the root job was, rounded up: Thread.sleep counts whole milliseconds and may wake
            // a fraction of one early by System.nanoTime
            long ms = (System.nanoTime() - fp.rootReturnedNs + 999_999) / 1_000_000;
            check(ms >= 2500 && r3.last() == Msg.REBOOT_FAILED, "gave up " + ms + " ms after the restart request was taken: " + r3);
            Rec r2 = new Rec();
            fp.rootAvailable = false;
            engine(fp, r2).reboot();
            check(r2.last() == Msg.ROOT_UNAVAILABLE && !r2.has(Msg.REBOOT_FAILED) && matches(fp.calls(), "(?m)^reboot") == 3, "no service access: " + r2);
        });
        // ---- the catalog decides: a model is offered only when the catalog has a build for it and its stock version
        test("catalog: a model code with no build (G0119) or a code nobody knows: no build yet with the releases page, no release, no root", () -> {
            resetServer();
            for (String code : new String[] { "G0119", "G0999", "" }) {
                FakeProjector fp = projector("nob_" + code, "G0118");
                fp.props.put("ro.boot.xgimi.modelname", code);
                Rec r = new Rec();
                Engine e = engine(fp, r);
                check(!e.check() && r.last() == Msg.NO_BUILD, code + ": " + r.msgs);
                String[] a = r.argsOf(Msg.NO_BUILD).split("\\|");
                check(a.length == 2 && a[0].equals(code.isEmpty() ? "?" : code) && a[1].equals(Json.str(CAT, "releases")) && a[1].endsWith("/Project-Lumen-OS/lumen-os/releases"), code + " args " + Arrays.toString(a));
                check(fp.rootActions.isEmpty() && onlyCatalogRequested() && !e.canStart(), code + ": root " + fp.rootActions + " net " + requests());
            }
        });
        test("catalog: the same app offers a model as soon as the catalog has a build for it (RS30 taken out, then published)", () -> {
            resetServer();
            models(CAT).remove(ixEntry(CAT, "G0155"));
            publishCatalog();
            FakeProjector fp = projector("rsnone", "G0155");
            Rec r = new Rec();
            check(!engine(fp, r).check() && r.last() == Msg.NO_BUILD, "without a build: " + r.msgs);
            resetServer();
            publish(RS30(), IMG_FOOTER, ver("1.0.10-beta1"));
            Rec r2 = new Rec();
            Engine e = engine(fp, r2);
            check(e.check() && "1.0.10-beta1".equals(e.version) && e.det.betaOnly && !e.det.betaOffered, "with a build: " + r2);
        });
        test("network only: a model whose builds only a computer installs (G0058) has no build in the app, no guide, no trial, no root", () -> {
            resetServer();
            FakeProjector fp = projector("p6", "G0058");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(!e.check() && r.last() == Msg.NO_BUILD, "p6: " + r.msgs);
            check(r.argsOf(Msg.NO_BUILD).equals("G0058|" + Json.str(CAT, "releases")), "args " + r.argsOf(Msg.NO_BUILD));
            check(fp.rootActions.isEmpty() && onlyCatalogRequested(), "root " + fp.rootActions);
        });
        test("catalog: stock versions: unknown to the model, refused with the catalog's own text, listed by no build", () -> {
            resetServer();
            FakeProjector a = projector("st_unknown", "G0130");
            a.props.put("ro.vendor.build.version.incremental", "v6.18.3");
            Rec ra = new Rec();
            check(!engine(a, ra).check() && ra.last() == Msg.MODEL_STOCK_UNSUPPORTED && ra.argsOf(Msg.MODEL_STOCK_UNSUPPORTED).equals("G0130|v6.18.3|v6.16.24, v6.17.12"), "unknown: " + ra.msgs);
            FakeProjector b = projector("st_refused", "G0148");
            b.props.put("ro.vendor.build.version.incremental", "v6.16.24");
            Rec rb = new Rec();
            check(!engine(b, rb).check() && rb.last() == Msg.CATALOG_NOTE && rb.argsOf(Msg.CATALOG_NOTE).startsWith("This G0148"), "refused: " + rb.msgs);
            Engine.Config ru = cfg();
            ru.lang = "ru";
            Rec rr = new Rec();
            check(!new Engine(b, ru, rr).check() && rr.argsOf(Msg.CATALOG_NOTE).contains("6.17.12") && !rr.argsOf(Msg.CATALOG_NOTE).startsWith("This"), "ru: " + rr.argsOf(Msg.CATALOG_NOTE));
            Pub p = beta8();
            p.vendorOk = Arrays.asList("v6.16.24");
            publish(HB().asBeta(), IMG_PLAIN, p);
            FakeProjector c = projector("st_nobuild", "G0130");
            c.props.put("ro.vendor.build.version.incremental", "v6.17.12");
            Rec rc = new Rec();
            check(!engine(c, rc).check() && rc.last() == Msg.STOCK_UNSUPPORTED && rc.argsOf(Msg.STOCK_UNSUPPORTED).equals("v6.17.12|v6.16.24"), "no build lists it: " + rc.msgs);
            for (FakeProjector f : new FakeProjector[] { a, b, c }) check(f.rootActions.isEmpty() && !imageRequested(), "root or image");
        });
        test("force: a known model on a stock version the catalog does not list: offered unticked, ticked runs the trial steps with the newest trial build, trial only; never remembered, never for an unknown model, a refused version, a computer model or a locked bootloader", () -> {
            resetServer();
            publishBoth();
            FakeProjector a = projector("force_unknown", "G0130");
            a.props.put("ro.vendor.build.version.incremental", "v6.18.3");
            Rec ra = new Rec();
            Engine ea = engine(a, ra);
            Engine.Detection d = ea.detect();
            check(d.verdict == Msg.MODEL_STOCK_UNSUPPORTED && d.forceOffered && !d.forced && !d.ok() && !ea.canStart(), "offered, not ticked: " + d.verdict);
            ea.setForce(true);
            d = ea.detect();
            check(d.verdict == Msg.FORCED && d.forced && d.ok() && d.build != null && d.build.trial && d.build.channel == ReleaseChannel.BETA
                    && !d.betaOffered && !d.betaOnly, "ticked: the newest beta trial build: " + d.verdict + " " + (d.build == null ? "-" : d.build.version));
            check(String.join("|", d.args).equals("v6.18.3|" + d.build.version), "ticked: the message names the stock and the build: " + String.join("|", d.args));
            check(ea.prepareAll() && ea.canStart() && ea.trialOnly() && ea.handover() == 0, "ticked: check, download, verify, prepare, a trial only: " + ra);
            check(a.rootActions.contains("probe"), "ticked: the root probe still checks the model: " + a.rootActions);
            check(!engine(a, new Rec()).detect().forced, "the choice is not remembered by a new run");
            ea.setForce(false);
            check(ea.detect().verdict == Msg.MODEL_STOCK_UNSUPPORTED && !ea.canStart(), "unticked again: refused");
            String[][] never = { { "G0082", "X9999", "v1.0.0", "orange" }, { "G0148", "G0148", "v6.16.24", "orange" },
                                 { "G0058", "G0058", "v9.9.9", "orange" }, { "G0130", "G0130", "v6.18.3", "green" } };
            Msg[] want = { Msg.NO_BUILD, Msg.CATALOG_NOTE, Msg.NO_BUILD, Msg.NOT_ORANGE };
            for (int i = 0; i < never.length; i++) {
                FakeProjector f = projector("force_never" + i, never[i][0]);
                f.props.put("ro.boot.xgimi.modelname", never[i][1]);
                f.props.put("ro.vendor.build.version.incremental", never[i][2]);
                f.props.put("ro.boot.verifiedbootstate", never[i][3]);
                Engine e = engine(f, new Rec());
                e.setForce(true);
                Engine.Detection x = e.detect();
                check(x.verdict == want[i] && (i == 3 || !x.forced) && !x.ok() && (i == 3 || !x.forceOffered), "never " + never[i][1] + " " + never[i][2] + ": " + x.verdict);
            }
        });
        test("dump: the stock system info, a few MB: the stock settings app only for a firmware the catalog does not know and then slim (no pictures, videos, signature or large libraries, each listed), every line of the script's table with commands.txt, the A/B firmware hashed, a partition in one copy never read, the model's own config text without calibration, personal data removed, sent in parts with the serial only as a header", () -> {
            resetServer();
            FakeProjector fp = projector("dump", "G0111");
            fp.props.put("ro.serialno", "SN1234567890X");
            fp.props.put("persist.sys.device_name", "Anna Living Room");
            File bn = new File(fp.root, "dev/block/by-name");
            Bytes.writeFile(new File(bn, "boot_a"), Bytes.utf8("BOOT-A Linux version 5.4.0-test\n"));
            Bytes.writeFile(new File(bn, "boot_b"), Bytes.utf8("BOOT-B\n"));
            Bytes.writeFile(new File(bn, "persist"), Bytes.utf8("SECRET-PERSIST\n"));
            Bytes.writeFile(new File(bn, "uenv"), Bytes.utf8("serialno=SN1234567890X\n"));
            Bytes.writeFile(new File(bn, "tvconfig_a"), Bytes.utf8("TVCONFIG-ONE-COPY\n"));
            FakeProjector.exe(new File(fp.bin, "settings"), "#!/bin/sh\necho android_id=abcdef1234567890\necho screen_off_timeout=600000\necho bluetooth_name=Anna TV\n");
            // the stock settings app: its APK (any app may read it) and its own settings (root)
            File apk = new File(fp.root, "system/priv-app/release_838_newsettings/release_838_newsettings.apk");
            apk.getParentFile().mkdirs();
            byte[] dex = new byte[300 * 1024];
            new java.util.Random(3).nextBytes(dex);
            java.io.ByteArrayOutputStream ab = new java.io.ByteArrayOutputStream();
            try (java.util.zip.ZipOutputStream az = new java.util.zip.ZipOutputStream(ab)) {
                Object[][] ents = { { "AndroidManifest.xml", Bytes.utf8("MANIFEST") }, { "classes.dex", dex },
                        { "resources.arsc", Bytes.utf8("ARSC") }, { "res/layout/main.xml", Bytes.utf8("<LinearLayout/>") },
                        { "assets/menu.json", Bytes.utf8("{\"menu\":1}") }, { "lib/arm64-v8a/libsmall.so", new byte[4096] },
                        { "lib/arm64-v8a/libpag.so", new byte[(2 << 20) + 1] }, { "res/drawable/bg.png", new byte[5000] },
                        { "res/raw/intro.MP4", new byte[7000] }, { "assets/a.pag", new byte[300] }, { "res/font/inter.ttf", new byte[90] },
                        { "META-INF/CERT.RSA", new byte[64] } };
                for (Object[] en : ents) {
                    az.putNextEntry(new java.util.zip.ZipEntry((String) en[0]));
                    az.write((byte[]) en[1]);
                    az.closeEntry();
                }
            }
            byte[] apkBytes = ab.toByteArray();
            Bytes.writeFile(apk, apkBytes);
            fp.apps.put("com.android.newsettings", new Host.App("com.android.newsettings", 60302030, "x"));
            fp.apkFiles.put("com.android.newsettings", Arrays.asList(apk));
            writeTree(new File(fp.root, "data/data/com.android.newsettings/shared_prefs/settings.xml"), (
                    "<map>\n    <string name=\"wifi_ssid\">HomeNet-5G</string>\n    <int name=\"screen_saver_time\" value=\"5\" />\n"
                    + "    <string name=\"weather_city\">Kazan</string>\n</map>\n"));
            writeTree(new File(fp.root, "data/data/com.android.newsettings/shared_prefs/account_token.xml"), "<map>TOKEN-SECRET</map>\n");
            // the XGIMI config: this model's text files, never another model's, never calibration
            File xc = new File(fp.root, "mnt/vendor/xgimiconfig");
            writeTree(new File(xc, "G0111/dlp/dlp.ini"), "DlpType = 13;\nextFPGAType = 3;\n");
            writeTree(new File(xc, "G0111/dlp/cali/lut1d.ini"), "CALI-SECRET\n");
            writeTree(new File(xc, "G0100/system.ini"), "OTHER-MODEL\n");
            PartSrv ps = new PartSrv();
            try {
                Engine.Config c = cfg();
                c.dumpUrls = Arrays.asList(ps.url());
                Rec r = new Rec();
                Engine e = new Engine(fp, c, r);
                e.detect();
                check(e.dump() && r.argsOf(Msg.DUMP_SENT).equals("LR-DUMP01") && !r.has(Msg.DUMP_NO_ROOT), "sent: " + r);
                check(fp.rootActions.contains("dump"), "the root dump job ran: " + fp.rootActions);
                check("dump".equals(ps.heads.get("X-Lumen-Kind")) && "g0111".equals(ps.heads.get("X-Lumen-Model"))
                        && org.lumen.privacy.UnitId.of("SN1234567890X").equals(ps.heads.get("X-Lumen-Unit")) && !ps.heads.containsKey("X-Lumen-Serial")
                        && "v1.2.64".equals(ps.heads.get("X-Lumen-Version")), "headers: the unit, never the serial " + ps.heads);
                Map<String, byte[]> zb = ps.entries();
                Map<String, String> z = new java.util.TreeMap<>();
                for (Map.Entry<String, byte[]> en : zb.entrySet()) if (!en.getKey().endsWith(".apk")) z.put(en.getKey(), Bytes.utf8(en.getValue()));
                check(zb.keySet().stream().noneMatch(k -> k.startsWith("apk/")), "a firmware the catalog knows: no settings app: " + zb.keySet());
                String all = String.join("\n", z.values());
                String cmds = z.getOrDefault("root/commands.txt", "");
                String[] names = { "getprop", "partitions", "by_name", "lpdump", "slot_hashes", "mounts", "cmdline", "kernel", "cpu", "proc", "sys",
                        "dmesg", "logcat", "packages", "permissions", "services", "processes", "xgimi_packages", "settings", "settings_app",
                        "build_props", "init", "vintf", "vendor_configs", "tvconfig", "xgimiconfig", "xgimi_files", "net", "audio_mixer", "anr",
                        "updates", "dumpsys_window", "dumpsys_package", "dumpsys_surfaceflinger", "dumpsys_audio", "dumpsys_media_audio_policy",
                        "dumpsys_hdmi_control", "dumpsys_tv_input", "dumpsys_display", "dumpsys_activity_activities", "dumpsys_bluetooth_manager" };
                for (String n : names) check(cmds.contains("\n" + n + " rc=") || cmds.startsWith(n + " rc="), "commands.txt names " + n);
                check(cmds.contains("logcat rc=") && cmds.contains("| logcat -d -b all -v threadtime"), "the whole log, every buffer");
                check(z.containsKey("summary.txt") && z.get("summary.txt").contains("model: G0111") && z.get("summary.txt").contains("root: yes")
                        && z.get("summary.txt").contains("settings app: com.android.newsettings (" + apkBytes.length + " bytes, not sent: the catalog knows this firmware)"),
                        "summary " + z.get("summary.txt"));
                check(z.getOrDefault("contents.txt", "").contains("root/getprop.txt ") && !z.getOrDefault("contents.txt", "").contains("apk/"), "contents.txt lists the entries");
                check(cmds.contains("logcat rc=") && cmds.split("\n").length >= names.length, "the table ran line by line (printf, no here-document)");
                String sh = z.getOrDefault("root/slot_hashes.txt", "");
                check(sh.contains("boot_a " + Bytes.hex(java.security.MessageDigest.getInstance("SHA-256").digest(Bytes.utf8("BOOT-A Linux version 5.4.0-test\n"))))
                        && sh.contains("Linux version 5.4.0-test") && !sh.contains("persist") && !sh.contains("uenv") && !sh.contains("tvconfig"),
                        "A/B firmware hashed, one-copy and unpaired partitions not: " + sh);
                check(z.getOrDefault("root/by_name.txt", "").contains("persist ") && z.getOrDefault("root/by_name.txt", "").contains("uenv "), "by-name lists every partition");
                check(!all.contains("SECRET-PERSIST") && !all.contains("TVCONFIG-ONE-COPY"), "no content of a partition in one copy");
                check(!all.contains("SN1234567890X") && !all.contains("Anna Living Room") && !all.contains("abcdef1234567890") && !all.contains("Anna TV"),
                        "serial, the projector's name, ids and names are not in the zip");
                check(z.getOrDefault("root/getprop.txt", "").contains("[ro.serialno]: [<") && z.getOrDefault("root/settings.txt", "").contains("screen_off_timeout=600000"),
                        "denied keys keep their name, other settings stay");
                String sa = z.getOrDefault("root/settings_app.txt", "");
                check(sa.contains("== package com.android.newsettings") && sa.contains("screen_saver_time") && sa.contains("value=\"5\"")
                        && sa.contains("wifi_ssid") && !all.contains("HomeNet-5G") && !all.contains("Kazan") && !all.contains("TOKEN-SECRET")
                        && sa.contains("account_token.xml (left out)"), "the settings app's own settings without network, place or token: " + sa);
                String xg = z.getOrDefault("root/xgimiconfig.txt", "");
                check(xg.contains("DlpType = 13;") && !all.contains("CALI-SECRET") && !all.contains("OTHER-MODEL") && xg.contains("lut1d.ini (left out)"),
                        "the model's config text, no calibration, no other model: " + xg);
                check(!new File(fp.files, "root/dump").exists() && !new File(fp.files, "dump/lumen-dump.zip").exists() && e.state("dump.upload").isEmpty(),
                        "nothing left in the app's dir");
                check(ps.parts >= 1, "sent in parts: " + ps.parts);
                // the script's table never reads Wi-Fi, accounts, keys, DRM or the user's notifications and places
                String script = Bytes.utf8(Files.readAllBytes(new File(System.getenv("LI_SCRIPT")).toPath()));
                String table = script.substring(script.indexOf("  DUMPSYS='"), script.indexOf("  cap_of() {"));
                for (String never : new String[] { " wifi", "account", "keystore", "notification", "location", "clipboard", " user ",
                        "media.drm", "credential", "device_policy", "backup", "tvcertificate", "/data/misc/wifi", "xgimisps", "xgimicri" })
                    check(!table.contains(never), "never in the dump table: " + never);
                // the root probe of the check reads the serial for the Sparks card (memory only)
                e.check();
                check("SN1234567890X".equals(e.unitSerial), "the probe's serial: " + e.unitSerial + " " + r);
                // a firmware the catalog does not know: the settings app goes slim
                fp.props.put("ro.vendor.build.version.incremental", "v1.2.70");
                resetServer();
                Rec r4 = new Rec();
                Engine e4 = new Engine(fp, c, r4);
                e4.detect();
                check(e4.dump() && r4.has(Msg.DUMP_SENT), "a new firmware: sent " + r4);
                Map<String, byte[]> zb4 = ps.entries();
                byte[] slim = zb4.get("apk/com.android.newsettings/release_838_newsettings.slim.apk");
                Map<String, byte[]> se = new java.util.TreeMap<>();
                if (slim != null) try (java.util.zip.ZipInputStream zi = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(slim))) {
                    for (java.util.zip.ZipEntry en; (en = zi.getNextEntry()) != null; ) se.put(en.getName(), zi.readAllBytes());
                }
                check(se.keySet().equals(new java.util.TreeSet<>(Arrays.asList("AndroidManifest.xml", "classes.dex", "resources.arsc",
                        "res/layout/main.xml", "assets/menu.json", "lib/arm64-v8a/libsmall.so", "lumen-left-out.txt"))) && Arrays.equals(se.get("classes.dex"), dex),
                        "the slim APK keeps code and texts: " + se.keySet());
                String lo = se.containsKey("lumen-left-out.txt") ? Bytes.utf8(se.get("lumen-left-out.txt")) : "";
                check(lo.startsWith("left out of release_838_newsettings.apk (" + apkBytes.length + " bytes)") && lo.contains("\nlib/arm64-v8a/libpag.so " + ((2 << 20) + 1) + " ")
                        && lo.contains("\nres/drawable/bg.png 5000 ") && lo.contains("\nres/raw/intro.MP4 7000 ") && lo.contains("\nassets/a.pag 300 ")
                        && lo.contains("\nres/font/inter.ttf 90 ") && lo.contains("\nMETA-INF/CERT.RSA 64 ") && lo.split("\n").length == 7, "left out, listed: " + lo);
                String sum4 = Bytes.utf8(zb4.getOrDefault("summary.txt", new byte[0])), con4 = Bytes.utf8(zb4.getOrDefault("contents.txt", new byte[0]));
                check(sum4.contains("settings app: com.android.newsettings (" + apkBytes.length + " bytes, sent without media)")
                        && con4.contains("apk/com.android.newsettings/release_838_newsettings.slim.apk " + apkBytes.length + " bytes, ")
                        && con4.contains("left out: apk/com.android.newsettings/release_838_newsettings.slim.apk 6 entries (" + ((2 << 20) + 1 + 5000 + 7000 + 300 + 90 + 64) + " bytes)"),
                        "summary and contents of a slim APK: " + sum4 + con4);
                check(slim != null && slim.length < 340 * 1024 && !new File(fp.files, "dump/slim.tmp").exists(), "slim and no temp file left: " + (slim == null ? -1 : slim.length));
                fp.props.put("ro.vendor.build.version.incremental", "v1.2.64");
                // no root route: the app's own part goes out, said so
                fp.rootAvailable = false;
                Rec r2 = new Rec();
                Engine e2 = new Engine(fp, c, r2);
                e2.detect();
                check(e2.dump() && r2.has(Msg.DUMP_NO_ROOT) && r2.has(Msg.DUMP_SENT), "without root: " + r2);
                fp.rootAvailable = true;
                // too little free memory: nothing made, said with the numbers
                fp.appFree = 100L << 20;
                Rec r3 = new Rec();
                Engine e3 = new Engine(fp, c, r3);
                e3.detect();
                check(!e3.dump() && r3.argsOf(Msg.DUMP_NO_SPACE).equals("100|600") && !new File(fp.files, "dump/lumen-dump.zip").exists(), "no space: " + r3);
                fp.appFree = 64L << 30;
                // on Lumen OS or in a trial: no dump button
                Engine.Detection t = new Engine.Detection();
                t.verdict = Msg.IN_TRIAL;
                Engine.Detection l = new Engine.Detection();
                l.verdict = Msg.ALREADY_LUMEN;
                Engine.Detection n = new Engine.Detection();
                n.verdict = Msg.NO_BUILD;
                check(!Engine.dumpAllowed(t) && !Engine.dumpAllowed(l) && Engine.dumpAllowed(n) && !Engine.dumpAllowed(null), "where the dump is offered");
            } finally {
                ps.stop();
            }
        });
        test("dump: the root script splits its table the way the stock shell does (no unquoted | in a ${..%..} or ${..#..} pattern: mksh reads it as \"or\" and every line was skipped up to 1.0.11), writes variable text with printf, and uses no here-document", () -> {
            String script = Bytes.utf8(Files.readAllBytes(new File(SCRIPT).toPath()));
            java.util.regex.Pattern bar = java.util.regex.Pattern.compile("\\$\\{[A-Za-z_][A-Za-z0-9_]*(%%?|##?)[^}\"]*\\|");
            int n = 0;
            for (String line : script.split("\n")) {
                if (line.trim().startsWith("#")) continue;
                n++;
                check(!bar.matcher(line).find(), "an unquoted | in a pattern: " + line.trim());
                check(!line.contains("<<"), "a here-document: " + line.trim());
            }
            check(n > 300 && script.contains("name=${line%%\"|\"*}; cmd=${line#*\"|\"}"), "the quoted split is there");
            String loop = script.substring(script.indexOf("  C=$D/commands.txt; E=$D/errors.txt"), script.indexOf("  kv dump_cmds "));
            check(!loop.contains("echo \"$name") && loop.contains("printf '%s rc=%s bytes=%s s=%s | %s\\n'"), "commands.txt lines by printf");
            check(script.indexOf("  kv dump_dir \"$D\"") < script.indexOf("  dump_table() {"), "the folder is named before the table runs");
        });

        test("dump on five stock models (the properties of G0082 G0125 G0078 G0110 G0171), under /bin/sh and mksh (the stock sh): every table line runs into its own file, the logs (logcat -b all, the last boot, pstore, dmesg), the partition table (lpdump, super's metadata only), slots, the trial's and update_engine's state, recovery logs, df; a failing or missing tool is named with its words in root/errors.txt and counted in the summary", () -> {
            List<String> shells = shells();
            String script = Bytes.utf8(Files.readAllBytes(new File(SCRIPT).toPath()));
            // the table's names, read from the script itself
            List<String> table = new ArrayList<>();
            String tb = script.substring(script.indexOf("  dump_table() {"), script.indexOf("    for v in $DUMPSYS; do"));
            java.util.regex.Matcher tm = java.util.regex.Pattern.compile("\n      '([a-z0-9_]+)\\|").matcher(tb);
            while (tm.find()) table.add(tm.group(1));
            String ds = script.substring(script.indexOf("  DUMPSYS='") + 11);
            for (String v : ds.substring(0, ds.indexOf('\'')).trim().split("\\s+"))
                table.add("dumpsys_" + (v.startsWith("activity_") ? v : v.replace('.', '_').toLowerCase(java.util.Locale.ROOT)));
            // the slow lines the script runs after the dumpsys ones (the budget leaves them out first)
            String tail = script.substring(script.indexOf("    # the slow ones last"));
            tail = tail.substring(0, tail.indexOf("\n  }\n"));
            java.util.regex.Matcher tt = java.util.regex.Pattern.compile("\n      '([a-z0-9_]+)\\|").matcher(tail);
            while (tt.find()) table.add(tt.group(1));
            check(table.size() > 80 && table.containsAll(Arrays.asList("getprop", "logcat", "logcat_last", "pstore", "dmesg", "partitions", "lpdump",
                    "lpdump_all", "super_head", "slots", "bootctl", "gsi_status", "live", "update_engine", "updates", "recovery", "df")), "the table: " + table);
            String[][] models = { { "G0082", "2" }, { "G0125", "3" }, { "G0078", "3" }, { "G0110", "2" }, { "G0171", "3" } };
            for (String sh : shells) for (String[] mo : models) {
                String m = mo[0], tag = m + " " + new File(sh).getName() + ": ";
                resetServer();
                FakeProjector fp = projector("dump5_" + m + "_" + new File(sh).getName(), m);
                fp.shell = sh;
                fp.props.putAll(Props.parse(Bytes.utf8(Files.readAllBytes(new File(APP, "test/fixtures/stock/" + m + ".txt").toPath()))));
                // G0125 has no bootctl, lpdump fails on G0078: both must be named in errors.txt
                fp.dumpTools("G0125".equals(m) ? "bootctl" : "-");
                fp.flag("lpdump_fail", "G0078".equals(m));
                int end = fp.superHead(65536, Integer.parseInt(mo[1]));
                byte[] head = Arrays.copyOf(Bytes.readFile(new File(fp.root, "dev/block/mmcblk0p20"), 4 << 20), end);
                writeTree(new File(fp.root, "data/misc/recovery/last_install"), "/data/ota_package/update.zip\n1\ntime_total: 312\n");
                writeTree(new File(fp.root, "cache/recovery/last_log"), "RECOVERY-LAST-LOG Starting recovery\n");
                writeTree(new File(fp.root, "cache/recovery/last_log.1"), "RECOVERY-OLDER-RUN --wipe_data\n");
                writeTree(new File(fp.root, "data/misc/update_engine/prefs/previous-slot"), "1");
                writeTree(new File(fp.root, "sys/fs/pstore/console-ramoops-0"), "PSTORE-LAST-KERNEL panic none\n");
                if ("G0171".equals(m)) {   // a Live installed and armed
                    writeTree(new File(fp.root, "metadata/gsi/dsu/install_status"), "ok\n");
                    writeTree(new File(fp.root, "metadata/gsi/dsu/one_shot_boot"), "1\n");
                }
                PartSrv ps = new PartSrv();
                try {
                    Engine.Config c = cfg();
                    c.dumpUrls = Arrays.asList(ps.url());
                    Rec r = new Rec();
                    Engine e = new Engine(fp, c, r);
                    e.detect();
                    check(e.dump() && r.has(Msg.DUMP_SENT) && !r.has(Msg.DUMP_NO_ROOT), tag + "sent with root: " + r);
                    Map<String, String> z = new java.util.TreeMap<>();
                    Map<String, byte[]> zb = ps.entries();
                    for (Map.Entry<String, byte[]> en : zb.entrySet()) z.put(en.getKey(), Bytes.utf8(en.getValue()));
                    String cmds = z.getOrDefault("root/commands.txt", ""), errs = z.getOrDefault("root/errors.txt", "");
                    String[] lines = cmds.split("\n");
                    check(lines.length == table.size(), tag + "one commands.txt line per table line: " + lines.length + " of " + table.size());
                    for (int i = 0; i < table.size() && i < lines.length; i++) {
                        String n = table.get(i);
                        check(lines[i].startsWith(n + " rc="), tag + "line " + i + " is " + n + ": " + lines[i]);
                        check(z.containsKey("root/" + n + ".txt"), tag + "root/" + n + ".txt is in the zip");
                    }
                    String sum = z.getOrDefault("summary.txt", "");
                    int failedN = 0;
                    for (String l : errs.split("\n")) if (l.matches("^[a-z0-9_]+ rc=-?[0-9]+: .*")) failedN++;
                    check(sum.contains("root: yes\n") && sum.contains("root commands: " + table.size() + " run, " + failedN + " failed or empty (root/errors.txt)\n"),
                            tag + "summary " + sum);
                    check(z.getOrDefault("root/getprop.txt", "").contains("[ro.boot.xgimi.modelname]: [" + m + "]"), tag + "getprop");
                    check(z.getOrDefault("root/logcat.txt", "").contains("LOGCAT-ALL -d -b all -v threadtime"), tag + "logcat -b all");
                    check(z.getOrDefault("root/logcat_last.txt", "").contains("LAST-BOOT-LOG"), tag + "the last boot's log");
                    check(z.getOrDefault("root/pstore.txt", "").contains("PSTORE-LAST-KERNEL"), tag + "pstore");
                    check(z.getOrDefault("root/dmesg.txt", "").contains("DMESG-KERNEL"), tag + "dmesg");
                    check(z.getOrDefault("root/df.txt", "").contains("1K-blocks"), tag + "df");
                    String slot = Props.get(fp.props, "ro.boot.slot_suffix");
                    check(z.getOrDefault("root/slots.txt", "").contains("ro.boot.slot_suffix=" + slot + "\n")
                            && z.getOrDefault("root/slots.txt", "").contains("ro.virtual_ab.enabled=true"), tag + "slots " + z.get("root/slots.txt"));
                    check(z.getOrDefault("root/gsi_status.txt", "").startsWith("G0171".equals(m) ? "installed" : "normal"), tag + "gsi_tool status");
                    check(!"G0171".equals(m) || z.getOrDefault("root/live.txt", "").contains("one_shot_boot"), tag + "the Live's markers listed");
                    check(z.getOrDefault("root/update_engine.txt", "").contains("onStatusUpdate(IDLE (0), 0)")
                            && z.getOrDefault("root/update_engine.txt", "").contains("previous-slot=1")
                            && z.getOrDefault("root/update_engine.txt", "").contains("Update state: none"), tag + "update_engine " + z.get("root/update_engine.txt"));
                    check(z.getOrDefault("root/recovery.txt", "").contains("time_total: 312") && z.getOrDefault("root/recovery.txt", "").contains("RECOVERY-LAST-LOG")
                            && z.getOrDefault("root/recovery.txt", "").contains("RECOVERY-OLDER-RUN"),
                            tag + "recovery logs, every rotated last_log.N");
                    // super: exactly the metadata area, never a byte after it
                    String shd = z.getOrDefault("root/super_head.txt", "");
                    check(shd.startsWith("super metadata: metadata_max_size 65536 slots " + mo[1] + ", bytes 0-" + end + ", base64\n"), tag + "super head line: "
                            + shd.substring(0, Math.min(120, shd.length())));
                    byte[] got = shd.indexOf('\n') < 0 ? new byte[0] : java.util.Base64.getMimeDecoder().decode(shd.substring(shd.indexOf('\n') + 1));
                    check(Arrays.equals(got, head), tag + "super's metadata area byte for byte (" + got.length + " of " + end + ")");
                    check(!String.join("\n", z.values()).contains("PARTITION-DATA-NEVER-READ"), tag + "no partition byte");
                    if ("G0078".equals(m)) {
                        check(z.getOrDefault("root/lpdump.txt", "").contains("Failed to read metadata.") && errs.contains("lpdump rc=66: exit code 66 | lpdump\n    Failed to read metadata.\n"),
                                tag + "a failing lpdump with its words: " + errs);
                    } else {
                        check(z.getOrDefault("root/lpdump.txt", "").contains("Name: system_a") && z.getOrDefault("root/lpdump_all.txt", "").contains("Name: system_b")
                                && !errs.contains("lpdump rc="), tag + "lpdump: " + errs);
                    }
                    check("G0125".equals(m) == errs.contains("bootctl rc=127: tool not found or not runnable"), tag + "a missing bootctl named: " + errs);
                    check(!"G0125".equals(m) || z.getOrDefault("root/root_env.txt", "").contains("bootctl NOT FOUND"), tag + "root_env names the missing tool");
                    check(z.getOrDefault("app/root_job.txt", "").contains("ended: done") && z.getOrDefault("app/root_job.txt", "").contains("KV dump_cmds=" + table.size()),
                            tag + "the root job as the app saw it: " + z.get("app/root_job.txt"));
                } finally {
                    ps.stop();
                }
            }
        });

        test("dump: time limits: a hanging command and a hanging table function are stopped, the lines after the budget are listed as skipped, the job ends in time; the Lumen leftovers and misc are read", () -> {
            resetServer();
            FakeProjector fp = projector("dump_limits", "G0082");
            fp.dumpTools();
            // a real time limit (the default stub ignores it), a command that hangs (dumpsys), a table function that hangs
            // in a child (the slot hashes' sha256sum)
            FakeProjector.exe(new File(fp.bin, "timeout"), "#!/bin/sh\nkt() { for c in $(pgrep -P \"$1\"); do kt \"$c\"; done; kill -9 \"$1\" 2>/dev/null; }\n"
                    + "s=$1; shift\n\"$@\" &\np=$!\nn=0\n"
                    + "while kill -0 $p 2>/dev/null; do [ $n -ge $((s * 10)) ] && { kt $p; exit 124; }; sleep 0.1; n=$((n + 1)); done\nwait $p\n");
            FakeProjector.exe(new File(fp.bin, "dumpsys"), "#!/bin/sh\nexec sleep 40\n");
            FakeProjector.exe(new File(fp.bin, "sha256sum"), "#!/bin/sh\nexec sleep 40\n");
            for (String p : new String[] { "boot_a", "boot_b" }) Files.write(new File(fp.root, "dev/block/by-name/" + p).toPath(), new byte[4096]);
            byte[] misc = new byte[40960];
            byte[] cmd = "boot-recovery".getBytes(StandardCharsets.US_ASCII), args = "recovery\n--wipe_data\n--reason=lumen-dsu-install\n".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(cmd, 0, misc, 0, cmd.length);
            System.arraycopy(args, 0, misc, 64, args.length);
            Files.write(new File(fp.root, "dev/block/by-name/misc").toPath(), misc);
            File db = new File(fp.root, "data/system/dropbox"); db.mkdirs();
            Files.write(new File(db, "SYSTEM_LAST_KMSG@1795887729000.txt").toPath(), "[   19.968861][    T1] System Reboot  (boot_reason=0xD1)\n".getBytes(StandardCharsets.UTF_8));
            File rs = new File(fp.root, "metadata/lumen_rescue"); rs.mkdirs();
            Files.write(new File(rs, "log.txt").toPath(), "1128-174100 up 9s start 3 of _b\n".getBytes(StandardCharsets.UTF_8));
            fp.extraEnv.put("LI_DUMP_ROW_S", "2");
            fp.extraEnv.put("LI_DUMP_FN_S", "3");
            fp.extraEnv.put("LI_DUMP_BUDGET_S", "12");
            long t0 = System.nanoTime();
            Root.Result sr = fp.root(new Root.Job("dump", Root.newNonce()), null, 120_000);
            long secs = (System.nanoTime() - t0) / 1_000_000_000L;
            check(sr.done, "the job ends: " + sr);
            File d = new File(fp.files, "root/dump");
            String cmds = new String(Files.readAllBytes(new File(d, "commands.txt").toPath()), StandardCharsets.UTF_8);
            // the script's own clock: the budget, plus the last line it started (at most a function's limit) and slack
            long spent = 0;
            for (java.util.regex.Matcher sm = java.util.regex.Pattern.compile(" s=([0-9]+) ").matcher(cmds); sm.find(); ) spent += Long.parseLong(sm.group(1));
            check(spent <= 12 + 3 + 4, "the table kept its budget: " + spent + " s\n" + cmds);
            check(secs < 90, "the job ended: " + secs + " s");
            String errs = new String(Files.readAllBytes(new File(d, "errors.txt").toPath()), StandardCharsets.UTF_8);
            check(cmds.contains("slot_hashes rc=124"), "the hanging function is stopped: " + cmds);
            check(errs.contains("skipped: the 12 s of the whole table were used up"), "the rest is listed as skipped: " + errs);
            check(cmds.indexOf("getprop rc=0") >= 0 && cmds.indexOf("lumen_left rc=") >= 0 && cmds.indexOf("misc rc=0") >= 0, "the first lines ran: " + cmds);
            check(!cmds.contains("tvconfig rc="), "the slow trees come last and are left out by the budget: " + cmds);
            String left = new String(Files.readAllBytes(new File(d, "lumen_left.txt").toPath()), StandardCharsets.UTF_8);
            check(left.contains("boot_reason=0xD1") && left.contains("start 3 of _b"), "the last kernel log and the rescue record: " + left);
            String m = new String(Files.readAllBytes(new File(d, "misc.txt").toPath()), StandardCharsets.UTF_8);
            check(m.contains("boot-recovery") && m.contains("--reason=lumen-dsu-install"), "the bootloader message: " + m);
            check(sr.kv.getOrDefault("dump_skipped", "0").matches("[1-9][0-9]*"), "skipped counted: " + sr.kv);
        });

        test("dump: a root job that does not end (stopped in the middle of the table) still gives the files it made, the summary says partial, app/root_job.txt says why", () -> {
            resetServer();
            FakeProjector fp = projector("dump_partial", "G0082");
            fp.dumpTools("dmesg");
            // dmesg stops its own root script (only its ancestor that runs lumen_installer.sh)
            FakeProjector.exe(new File(fp.bin, "dmesg"), "#!/bin/sh\np=$PPID\nwhile [ \"${p:-1}\" -gt 1 ]; do\n"
                    + "  case \"$(ps -o command= -p \"$p\" 2>/dev/null)\" in *lumen_installer.sh*) kill -9 \"$p\"; exit 0 ;; esac\n"
                    + "  p=$(ps -o ppid= -p \"$p\" 2>/dev/null | tr -d ' ')\ndone\nexit 0\n");
            PartSrv ps = new PartSrv();
            try {
                Engine.Config c = cfg();
                c.dumpUrls = Arrays.asList(ps.url());
                Rec r = new Rec();
                Engine e = new Engine(fp, c, r);
                e.detect();
                check(e.dump() && r.has(Msg.DUMP_SENT) && !r.has(Msg.DUMP_NO_ROOT), "sent: " + r);
                Map<String, String> z = new java.util.TreeMap<>();
                for (Map.Entry<String, byte[]> en : ps.entries().entrySet()) z.put(en.getKey(), Bytes.utf8(en.getValue()));
                String sum = z.getOrDefault("summary.txt", "");
                check(sum.contains("root: partial (the job did not end in time)\n") && sum.contains("root commands: 7 run, "), "summary " + sum);
                check(z.containsKey("root/getprop.txt") && z.getOrDefault("root/logcat.txt", "").contains("LOGCAT-ALL") && z.containsKey("root/pstore.txt")
                        && !z.containsKey("root/dmesg.txt") && !z.containsKey("root/lpdump.txt"), "the files made before the stop: " + z.keySet());
                check(z.getOrDefault("app/root_job.txt", "").contains("ended: no end in time, the files so far are kept"), "root_job " + z.get("app/root_job.txt"));
                check(!new File(fp.files, "root/dump").exists(), "nothing left in the app's dir");
            } finally {
                ps.stop();
            }
        });

        test("dump without root: app/root_job.txt says the root route did not answer, the summary has no root commands", () -> {
            resetServer();
            FakeProjector fp = projector("dump_noroot", "G0110");
            fp.rootAvailable = false;
            PartSrv ps = new PartSrv();
            try {
                Engine.Config c = cfg();
                c.dumpUrls = Arrays.asList(ps.url());
                Rec r = new Rec();
                Engine e = new Engine(fp, c, r);
                e.detect();
                check(e.dump() && r.has(Msg.DUMP_NO_ROOT), "sent without root: " + r);
                Map<String, String> z = new java.util.TreeMap<>();
                for (Map.Entry<String, byte[]> en : ps.entries().entrySet()) z.put(en.getKey(), Bytes.utf8(en.getValue()));
                check(z.getOrDefault("summary.txt", "").contains("root: no\nroot commands: -\n"), "summary " + z.get("summary.txt"));
                check(z.getOrDefault("app/root_job.txt", "").contains("started: no (no answer from the root route)"), "root_job " + z.get("app/root_job.txt"));
                check(z.keySet().stream().noneMatch(k -> k.startsWith("root/")), "no root part: " + z.keySet());
            } finally {
                ps.stop();
            }
        });

        test("dump: the upload speed for the minutes left: nothing the first seconds, then bytes per second over the last 20 s, a resumed upload counts from its first answer", () -> {
            Engine.Rate rt = new Engine.Rate();
            check(rt.at(1_000, 5_000_000) == 0 && rt.at(3_999, 5_030_000) == 0, "too early: no speed");
            check(rt.at(4_000, 5_040_000) == 13_333, "40 KB in 3 s");
            check(rt.at(11_000, 5_110_000) == 11_000, "110 KB in 10 s");
            check(rt.at(21_000, 5_210_000) == 10_500, "the whole window: 210 KB in 20 s");
            check(rt.at(22_000, 5_400_000) == 20_554, "the oldest answer left the window: 370 KB in 18 s");
            check(Engine.Rate.WINDOW_MS == 20_000 && Engine.Rate.MIN_MS == 3_000, "window and first seconds");
        });
        test("dump: a break keeps the zip and its upload, the next press (a new app start) goes on where the server stopped, the catalog's report addresses come first", () -> {
            resetServer();
            FakeProjector fp = projector("dumpresume", "G0130");
            fp.props.put("ro.serialno", "SN0000RESUME");
            fp.props.put("ro.vendor.build.version.incremental", "v6.99.1");   // a firmware the catalog does not know: the slim APK goes
            File apk = new File(fp.root, "system/priv-app/x/release_838_newsettings.apk");
            apk.getParentFile().mkdirs();
            byte[] dex = new byte[1500 * 1024];
            new java.util.Random(4).nextBytes(dex);
            java.io.ByteArrayOutputStream ab = new java.io.ByteArrayOutputStream();
            try (java.util.zip.ZipOutputStream az = new java.util.zip.ZipOutputStream(ab)) {
                az.putNextEntry(new java.util.zip.ZipEntry("classes.dex"));
                az.write(dex);
                az.closeEntry();
            }
            Bytes.writeFile(apk, ab.toByteArray());
            fp.apps.put("com.android.newsettings", new Host.App("com.android.newsettings", 1, "x"));
            fp.apkFiles.put("com.android.newsettings", Arrays.asList(apk));
            PartSrv ps = new PartSrv();
            try {
                Engine.Config c = cfg();
                c.dumpUrls = Arrays.asList(ps.url());
                ps.limited = true;   // the first part is kept, the others answer 429: the upload waits
                Rec r = new Rec();
                Engine e = new Engine(fp, c, r);
                e.detect();
                check(!e.dump() && r.has(Msg.DUMP_PAUSED) && new File(fp.files, "dump/lumen-dump.zip").isFile(), "paused, kept: " + r);
                String up = e.state("dump.upload");
                check(up.matches("[0-9a-f]{32}"), "the upload id kept: " + up);
                long had = ps.have();
                check(had > 0, "the server has a part: " + had);
                ps.limited = false;
                int before = ps.parts;
                Rec r2 = new Rec();
                Engine e2 = new Engine(fp, c, r2);   // a new start of the app: the state file is read again
                e2.detect();
                check(e2.dump() && r2.has(Msg.DUMP_RESUMING) && r2.argsOf(Msg.DUMP_SENT).equals("LR-DUMP01") && !r2.has(Msg.DUMP_COLLECTING),
                        "went on with the same zip, not collected again: " + r2);
                check(ps.minOffsetAfter(before) >= had && ps.uploads() == 1, "only what the server lacked: from " + ps.minOffsetAfter(before) + ", had " + had);
                Map<String, byte[]> zb = ps.entries();
                byte[] slimGot = zb.get("apk/com.android.newsettings/release_838_newsettings.slim.apk");
                byte[] dexGot = null;
                if (slimGot != null) try (java.util.zip.ZipInputStream zi = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(slimGot))) {
                    for (java.util.zip.ZipEntry en; (en = zi.getNextEntry()) != null; ) if (en.getName().equals("classes.dex")) dexGot = zi.readAllBytes();
                }
                check(Arrays.equals(dexGot, dex), "the whole zip arrived");
                check(!new File(fp.files, "dump/lumen-dump.zip").exists() && e2.state("dump.upload").isEmpty(), "done: nothing kept");
                // a refusal of the server (not a break): the zip goes, nothing to go on with
                ps.refuse = true;
                Rec r3 = new Rec();
                Engine e3 = new Engine(fp, c, r3);
                e3.detect();
                check(!e3.dump() && r3.has(Msg.DUMP_FAILED) && !new File(fp.files, "dump/lumen-dump.zip").exists() && e3.state("dump.upload").isEmpty(), "refused: " + r3);
                ps.refuse = false;
                // the addresses: persist.lumen.report.url on this unit, then the signed catalog's list, then the default
                check(e3.dumpUrls(new java.util.HashMap<>()).equals(c.dumpUrls), "the default without a list");
                Map<String, String> pp = new java.util.HashMap<>();
                pp.put("persist.lumen.report.url", "https://direct.example:8446/lumen/v1/report");
                // a release build: a unit's property never sends the info to a name that is not ours
                check(!c.debugBuild && e3.dumpUrls(pp).equals(c.dumpUrls), "release: a foreign address of the unit is ignored: " + e3.dumpUrls(pp));
                String lab = "https://lab.lumen-os.net/lumen/v1/report";
                pp.put("persist.lumen.report.url", " https://direct.example:8446/lumen/v1/report, " + lab + " ");
                check(e3.dumpUrls(pp).equals(Arrays.asList(lab)), "release: only the unit's Lumen names: " + e3.dumpUrls(pp));
                pp.put("persist.lumen.report.url", "https://direct.example:8446/lumen/v1/report");
                c.debugBuild = true;
                check(e3.dumpUrls(pp).equals(Arrays.asList("https://direct.example:8446/lumen/v1/report")), "debug build: the unit's own address");
                c.debugBuild = false;
                String ws = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/WorkService.java").toPath()));
                check(ws.contains("cfg.debugBuild = (app.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;"),
                        "the app sets debugBuild from its own debuggable flag, nothing else");
            } finally {
                ps.stop();
            }
        });
        test("no copy of the firmware to a USB stick: no job in the root script, no button, no text", () -> {
            FakeProjector fp = projector("nostick", "G0111");
            Root.Result sr = fp.root(new Root.Job("dump", Root.newNonce()), null, 60_000);
            check(sr.done, "dump runs");
            check(!Arrays.asList(Root.ACTIONS).contains("stickdump"), "no stickdump job: " + Arrays.toString(Root.ACTIONS));
            boolean task = false;
            for (Task t : Task.values()) task |= t.id().contains("stick");
            check(!task, "no stick task");
            for (String loc : new String[] { "values", "values-ru" }) {
                String str = Bytes.utf8(Files.readAllBytes(new File(APP, "res/" + loc + "/strings.xml").toPath()));
                check(!str.contains("stick_dump") && !str.contains("btn_stick"), loc + ": no stick copy texts");
            }
        });
        test("catalog: per stock version: G0130 on 6.17.12 gets only the beta (the stable build does not list it), on 6.16.24 the choice", () -> {
            resetServer();
            publishBoth();
            FakeProjector fp = projector("hb1712", "G0130");
            fp.props.put("ro.vendor.build.version.incremental", "v6.17.12");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.check() && "1.0.10-beta8".equals(e.version) && e.det.betaOnly && !e.det.betaOffered && e.channel() == ReleaseChannel.STABLE, "6.17.12: " + r);
            FakeProjector f2 = projector("hb1624", "G0130");
            Rec r2 = new Rec();
            Engine e2 = engine(f2, r2);
            check(e2.check() && "1.0.9".equals(e2.version) && e2.det.betaOffered && !e2.det.betaOnly, "6.16.24: " + r2);
        });
        test("catalog: Z9X model code on another board, locked boot loader, Lumen already running, a trial running: refused before root", () -> {
            resetServer();
            Object[][] cases = { { "ro.boot.hardware", "mt9681", Msg.BOARD_MISMATCH }, { "ro.boot.verifiedbootstate", "green", Msg.NOT_ORANGE },
                    { "ro.lumen.version", "1.0.10", Msg.ALREADY_LUMEN }, { "ro.gsid.image_running", "1", Msg.IN_TRIAL } };
            for (Object[] c : cases) {
                FakeProjector fp = projector("ref_" + c[0], "G0082");
                fp.props.put((String) c[0], (String) c[1]);
                Rec r = new Rec();
                check(!engine(fp, r).check() && r.last() == c[2], c[0] + ": " + r.msgs);
                check(fp.rootActions.isEmpty() && !imageRequested(), c[0] + ": root " + fp.rootActions);
            }
        });
        test("catalog: signed with another key, changed after signing, or not a catalog: refused, the kept one stays, no release, no root", () -> {
            resetServer();
            String good = testCatalogJson();
            String[][] cases = { { "other key", good }, { "changed", good }, { "junk", "{\"kind\": \"x\"}" }, { "http image", good } };
            for (String[] c : cases) {
                FakeProjector fp = projector("cs_" + c[0].replace(' ', '_'), "G0130");
                if (c[0].equals("other key")) publishCatalog(withSerial(servedSerial() + 1), IDX2);
                else if (c[0].equals("changed")) {
                    publishCatalog(withSerial(servedSerial() + 1), IDX);
                    Bytes.writeFile(new File(GH, "index/" + Engine.CATALOG_NAME), Bytes.utf8(withSerial(servedSerial() + 1).replace("\"v1.1.42\"", "\"v1.1.43\"")));
                } else if (c[0].equals("junk")) publishCatalog(c[1], IDX);
                else publishCatalog(withSerial(servedSerial() + 1).replace("http://127.0.0.1:" + PORT + "/Project-Lumen-OS/lumen-os/releases/download/z9x-hb-1.0.9", "http://example.org/x"), IDX);
                Rec r = new Rec();
                Engine e = engine(fp, r);
                Msg want = c[0].equals("other key") || c[0].equals("changed") ? Msg.CATALOG_BAD_SIG : Msg.CATALOG_BAD;
                check(!e.check() && r.has(want), c[0] + ": " + r.msgs);
                check(fp.rootActions.isEmpty() && !imageRequested(), c[0] + ": root " + fp.rootActions);
                check(e.currentCatalog() != null && e.currentCatalog().serial == servedSerial(), c[0] + ": the kept catalog was replaced");
                publishCatalog();
            }
        });
        test("newest: a newer build between Prepare and Start is never started (said, the new one prepared and started); the same build under a new serial starts; a lower serial is refused; offline the prepared one starts, never one the catalog went back from", () -> {
            check(Engine.cmpVersion("1.1.0-beta13", "1.1.0-beta12") > 0 && Engine.cmpVersion("1.1.0", "1.1.0-beta99") > 0
                    && Engine.cmpVersion("1.0.10", "1.0.9") > 0 && Engine.cmpVersion("1.0.9", "1.0.10") < 0
                    && Engine.cmpVersion("1.1.0-beta13-test", "1.1.0-beta13") == 0 && Engine.cmpVersion("x", "1.0.9") == 0, "versions");
            Engine.Config off = cfg();
            off.catalogUrl = "http://127.0.0.1:1/Project-Lumen-OS/lumen-installer/releases/download/index/" + Engine.CATALOG_NAME;
            off.retries = 0;
            // 1. prepared 1.0.9, then 1.0.10 is published (new serial): Start refuses, says it, starts nothing
            resetServer();
            publish(HB(), IMG_PLAIN, ver("1.0.9"));
            FakeProjector fp = projector("newest", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll() && !e.imageStale() && e.newerBuild() == null, "prepare 1.0.9: " + r);
            serial(100);
            publish(HB(), IMG_HANDOVER, ver("1.0.10"));
            Rec r1 = new Rec();
            Engine e1 = engine(fp, r1);
            check(!e1.startNewest() && r1.has(Msg.NEWER_BUILD) && "1.0.10".equals(r1.argsOf(Msg.NEWER_BUILD)), "newer at start: " + r1.msgs);
            check(!fp.calls().contains("gsi_tool install") && e1.imageStale() && "1.0.10".equals(e1.newerBuild()), "old started: " + fp.calls());
            // 2. Prepare takes the newest (the old file goes), then Start starts it
            check(e1.prepareAll() && !e1.imageStale() && e1.newerBuild() == null && e1.state("version").equals("1.0.10"), "prepare 1.0.10: " + r1);
            long t1 = e1.tailFile().length();
            check(e1.startNewest() && fp.calls().contains("gsi_tool install --gsi-size " + (IMG_HANDOVER.length() + t1)), "start 1.0.10: " + r1 + " " + fp.calls());
            // 3. the same build under a higher serial starts; a lower serial is refused and nothing starts
            resetServer();
            publish(HB(), IMG_PLAIN, ver("1.0.9"));
            FakeProjector fs = projector("same", "G0130");
            Rec r2 = new Rec();
            Engine e2 = engine(fs, r2);
            check(e2.prepareAll(), "prepare: " + r2);
            long s0 = servedSerial();
            serial(50);
            check(e2.startNewest() && fs.calls().contains("gsi_tool install") && !r2.has(Msg.NEWER_BUILD), "same build, new serial: " + r2.msgs);
            FakeProjector fl = projector("lower", "G0130");
            Rec r3 = new Rec();
            Engine e3 = engine(fl, r3);
            check(e3.prepareAll(), "prepare: " + r3);
            publishCatalog(withSerial(s0 - 10), IDX);
            Rec r4 = new Rec();
            Engine e4 = engine(fl, r4);
            check(!e4.startNewest() && r4.has(Msg.CATALOG_OLD) && !fl.calls().contains("gsi_tool install"), "lower serial: " + r4.msgs + " " + fl.calls());
            // 4. offline: the prepared build of the kept catalog starts
            Rec r5 = new Rec();
            Engine e5 = new Engine(fl, off, r5);
            check(e5.startNewest() && r5.has(Msg.CATALOG_OFFLINE) && fl.calls().contains("gsi_tool install"), "offline start: " + r5.msgs);
            // 5. offline, the kept catalog already names a newer build: the prepared one may start (the newest cannot be read)
            resetServer();
            publish(HB(), IMG_PLAIN, ver("1.0.9"));
            FakeProjector fo = projector("offnewer", "G0130");
            Rec r6 = new Rec();
            Engine e6 = engine(fo, r6);
            check(e6.prepareAll(), "prepare: " + r6);
            serial(100);
            publish(HB(), IMG_HANDOVER, ver("1.0.10"));
            check(engine(fo, new Rec()).refreshCatalog(), "the newer catalog kept");
            long t7 = e6.tailFile().length();
            Rec r7 = new Rec();
            Engine e7 = new Engine(fo, off, r7);
            check(t7 > 0 && e7.startNewest() && fo.calls().contains("gsi_tool install --gsi-size " + (IMG_PLAIN.length() + t7)),
                    "offline, newer in the kept catalog: the prepared 1.0.9 starts: " + r7.msgs + " " + fo.calls());
            // 6. the catalog went back (a withdrawn build was prepared): online nothing starts, offline nothing starts
            resetServer();
            publish(HB(), IMG_HANDOVER, ver("1.0.10"));
            FakeProjector fw = projector("withdrawn", "G0130");
            Rec r8 = new Rec();
            check(engine(fw, r8).prepareAll(), "prepare 1.0.10: " + r8);
            serial(100);
            publish(HB(), IMG_PLAIN, ver("1.0.9"));
            Rec r9 = new Rec();
            Engine e9 = engine(fw, r9);
            check(!e9.startNewest() && r9.has(Msg.BUILD_CHANGED) && !r9.has(Msg.NEWER_BUILD) && "1.0.9".equals(r9.argsOf(Msg.BUILD_CHANGED)), "went back: " + r9.msgs);
            Rec r10 = new Rec();
            check(!new Engine(fw, off, r10).startNewest() && !fw.calls().contains("gsi_tool install"), "went back, offline: " + r10.msgs + " " + fw.calls());
        });
        test("newest: an installed Lumen OS Live of an older build: the check says a newer one is out, Start again is refused while the catalog can be read, offline it works", () -> {
            Engine.Config off = cfg();
            off.catalogUrl = "http://127.0.0.1:1/Project-Lumen-OS/lumen-installer/releases/download/index/" + Engine.CATALOG_NAME;
            off.retries = 0;
            resetServer();
            publish(HB(), IMG_PLAIN, ver("1.0.9"));
            FakeProjector fp = projector("trialold", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll() && e.start() && "1.0.9".equals(e.state("trial.version")), "start 1.0.9: " + r);
            serial(100);
            publish(HB(), IMG_HANDOVER, ver("1.0.10"));
            Rec r1 = new Rec();
            Engine e1 = engine(fp, r1);
            check(!e1.check() && r1.has(Msg.TRIAL_INSTALLED) && "1.0.10".equals(r1.argsOf(Msg.NEWER_BUILD)) && "1.0.10".equals(e1.newerBuild()), "trial old: " + r1.msgs);
            int armed = fp.calls().split("gsi_tool enable", -1).length;
            check(!e1.enableAgain() && r1.has(Msg.NEWER_BUILD) && fp.calls().split("gsi_tool enable", -1).length == armed, "again refused: " + r1.msgs);
            Rec r2 = new Rec();
            Engine e2 = new Engine(fp, off, r2);
            e2.detect();
            check(e2.enableAgain() && fp.calls().split("gsi_tool enable", -1).length == armed + 1, "again offline: " + r2.msgs);
        });
        test("replace: a newer build in place of the installed Lumen OS Live keeps its apps and settings (gsi_tool create-partition, the trial's userdata untouched), said before and after", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, ver("1.0.9"));
            FakeProjector fp = projector("keep", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll() && e.start() && "1.0.9".equals(e.state("trial.version")), "start 1.0.9: " + r);
            File made = new File(fp.root, "data/gsi/dsu/userdata_content");
            Bytes.writeFile(made, Bytes.utf8("apps and settings of the user"));
            new File(fp.root, "metadata/gsi/dsu/one_shot_boot").delete();   // Lumen OS Live ran once
            serial(100);
            publish(HB(), IMG_HANDOVER, ver("1.0.10"));
            Rec r1 = new Rec();
            Engine e1 = engine(fp, r1);
            check(!e1.check() && e1.trial == TrialState.OURS && e1.keep == Engine.Keep.YES && r1.has(Msg.TRIAL_INSTALLED)
                    && "YES".equals(e1.state("replace.keep")), "the verdict before the question: " + e1.keep + " " + r1.msgs);
            // /data with room for the new system beside the kept trial, not for a fresh userdata on top: still kept
            check(e1.needUserdata == 0, "the plan of a kept trial makes no userdata: " + e1.needUserdata);
            fp.dfKib((e1.needSystem + e1.needReserve + e1.needDownload + e1.needMargin + (1L << 30)) >> 10);
            Engine e1b = engine(fp, new Rec());
            check(!e1b.check() && e1b.keep == Engine.Keep.YES, "room for the system alone: " + e1b.keep);
            int installs = count(fp.calls(), "gsi_tool install");
            Rec r2 = new Rec();
            Engine e2 = engine(fp, r2);
            check(e2.replaceTrial(false) && r2.has(Msg.REPLACE_KEEPS) && r2.last() == Msg.STARTED && "1.0.10".equals(e2.state("trial.version")),
                    "replace: " + r2);
            String c = fp.calls();
            check(c.contains("gsi_tool create-partition --partition-name system --size ") && count(c, "gsi_tool install") == installs
                    && !c.contains("gsi_tool wipe"), "the system alone, nothing wiped: " + c);
            check("apps and settings of the user".equals(Bytes.utf8(Bytes.readFile(made, 1 << 10))), "the apps and settings went");
            File g = fp.gsiImage();
            byte[] head = new byte[(int) IMG_HANDOVER.length()];
            try (RandomAccessFile f = new RandomAccessFile(g, "r")) { f.readFully(head); }
            check(Arrays.equals(head, Files.readAllBytes(IMG_HANDOVER.toPath())), "the new system is not 1.0.10");
            avbVerify(g);
            check(new File(fp.root, "metadata/gsi/dsu/one_shot_boot").exists() && !e2.imageFile().exists(), "armed, download freed");
            // the same build again keeps too (not older), and the plan wants no userdata
            Rec r3 = new Rec();
            Engine e3 = engine(fp, r3);
            check(!e3.check() && e3.keep == Engine.Keep.YES, "same build: " + e3.keep);
            check(e3.replaceTrial(false) && e3.needUserdata == 0 && count(fp.calls(), "gsi_tool create-partition --partition-name") == 2,
                    "same build again: " + r3);
        });
        test("replace: when the apps and settings cannot stay (no create-partition, userdata of another size, an older build, too little space) nothing goes without the user's word; with it the old one goes and the new one starts fresh", () -> {
            String[] cases = { "tool", "size", "older", "space" };
            for (String k : cases) {
                resetServer();
                publish(TRIAL(), IMG_PLAIN, ver("1.0.9"));
                FakeProjector fp = projector("nokeep_" + k, "G0130");
                Rec r = new Rec();
                Engine e0 = engine(fp, r);
                check(e0.prepareAll() && e0.start(), k + " start: " + r);
                File made = new File(fp.root, "data/gsi/dsu/userdata_content");
                Bytes.writeFile(made, Bytes.utf8("apps and settings of the user"));
                serial(100);
                Engine.Keep want;
                if (k.equals("tool")) { fp.flag("no_create_partition", true); want = Engine.Keep.NO_TOOL; }
                else if (k.equals("size")) {
                    // a trial made with 4 GiB of userdata (another installer's size): never resized
                    run(null, "sh", "-c", "dd if=/dev/null of='" + new File(fp.root, "data/gsi/dsu/userdata_gsi.img.0000") + "' bs=1 seek=4294967296 2>/dev/null");
                    want = Engine.Keep.NO_SIZE;
                } else if (k.equals("older")) { publish(TRIAL(), IMG_HANDOVER, ver("1.0.8")); want = Engine.Keep.OLDER; }
                else { fp.dfKib(100L << 10); want = Engine.Keep.NO_SPACE; }   // 100 MiB: under the margin alone
                if (!k.equals("older")) publish(TRIAL(), IMG_HANDOVER, ver("1.0.10"));
                Rec r1 = new Rec();
                Engine e1 = engine(fp, r1);
                check(!e1.check() && e1.keep == want, k + " verdict: " + e1.keep);
                String before = fp.calls();
                Rec r2 = new Rec();
                Engine e2 = engine(fp, r2);
                check(!e2.replaceTrial(false) && r2.last() == Msg.REPLACE_ERASES && e2.keep == want, k + " keep only: " + r2.msgs);
                String after = fp.calls().substring(before.length());
                check(!after.contains("wipe") && !after.contains("gsi_tool install") && !after.contains("--partition-name"), k + " wrote: " + after);
                check("apps and settings of the user".equals(Bytes.utf8(Bytes.readFile(made, 1 << 10))) && "1.0.9".equals(e2.state("trial.version")),
                        k + ": the installed Lumen OS Live changed");
                if (k.equals("space")) continue;   // the fresh install needs the space too
                Rec r3 = new Rec();
                Engine e3 = engine(fp, r3);
                check(e3.replaceTrial(true) && r3.has(Msg.REMOVED) && r3.last() == Msg.STARTED, k + " erase agreed: " + r3);
                String fresh = fp.calls().substring(before.length());
                check(fresh.indexOf("gsi_tool wipe") >= 0 && fresh.indexOf("gsi_tool install") > fresh.indexOf("gsi_tool wipe"), k + " order: " + fresh);
                check("fresh".equals(Bytes.utf8(Bytes.readFile(made, 1 << 10)).trim()), k + ": the new one did not start empty");
            }
        });
        test("replace: the verdict's rules (tool, userdata size, model, not older, space) and a newer build of another model never keeps", () -> {
            long ud = 8L << 30;
            check(Engine.keep(true, ud, ud, "G0130", "G0130", "1.0.9", "1.0.10", 10, 10) == Engine.Keep.YES, "newer, room just enough");
            check(Engine.keep(true, ud, ud, "G0130", "G0130", "1.0.10-beta3", "1.0.10-beta3", 10, 1) == Engine.Keep.YES, "the same build");
            check(Engine.keep(true, ud, ud, "G0130", "G0130", "1.0.10-beta3", "1.0.10", 10, 1) == Engine.Keep.YES, "the final after its beta");
            check(Engine.keep(false, ud, ud, "G0130", "G0130", "1.0.9", "1.0.10", 10, 1) == Engine.Keep.NO_TOOL, "no create-partition");
            check(Engine.keep(true, 4L << 30, ud, "G0130", "G0130", "1.0.9", "1.0.10", 10, 1) == Engine.Keep.NO_SIZE, "4 GiB userdata");
            check(Engine.keep(true, 0, ud, "G0130", "G0130", "1.0.9", "1.0.10", 10, 1) == Engine.Keep.NO_SIZE, "no userdata read");
            check(Engine.keep(true, ud, ud, "G0148", "G0130", "1.0.9", "1.0.10", 10, 1) == Engine.Keep.OTHER_MODEL, "another model's trial");
            check(Engine.keep(true, ud, ud, "G0130", "G0130", "1.0.10", "1.0.10-beta3", 10, 1) == Engine.Keep.OLDER, "a beta under its final");
            check(Engine.keep(true, ud, ud, "G0130", "G0130", "1.0.10", "1.0.9", 10, 1) == Engine.Keep.OLDER, "an older build");
            check(Engine.keep(true, ud, ud, "G0130", "G0130", "custom", "1.0.10", 10, 1) == Engine.Keep.OLDER, "a version not ours");
            check(Engine.keep(true, ud, ud, "G0130", "G0130", "1.0.9", "1.0.10", 9, 10) == Engine.Keep.NO_SPACE, "one byte short");
        });
        test("next: Lumen OS Live asked for a newer build before the restart: read and removed by the root job, the app's screen opened, judged (absent, another model, not newer, not in the catalog, not a version), the beta it names chosen, then it replaces the installed one keeping its data", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, ver("1.0.9"));
            FakeProjector fp = projector("next", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll() && e.start(), "start 1.0.9: " + r);
            File made = new File(fp.root, "data/gsi/dsu/userdata_content");
            Bytes.writeFile(made, Bytes.utf8("apps and settings of the user"));
            serial(100);
            publish(TRIAL().asBeta(), IMG_HANDOVER, ver("1.0.10-beta2"));
            File req = new File(fp.root, "metadata/lumen_live_next");
            String show = "org.lumen.installer/org.lumen.installer.MainActivity";
            String[][] cases = {   // request (null: none), what it means here
                { null, "NONE" }, { "version=1.0.10-beta2\nmodels=G0111\n", "OTHER_MODEL" }, { "version=1.0.9\nmodels=G0130\n", "STALE" },
                { "version=1.0.8\nmodels=G0130\n", "STALE" }, { "version=1.0.11\nmodels=G0130\n", "NOT_IN_CATALOG" },
                { "version=custom\nmodels=G0130\n", "BAD" }, { "version=1.0.10-beta2;reboot\nmodels=G0130\n", "NONE" },
            };
            for (String[] c : cases) {
                if (c[0] == null) req.delete(); else Bytes.writeFile(req, Bytes.utf8(c[0]));
                String before = fp.calls();
                Rec rn = new Rec();
                Engine en = engine(fp, rn);
                Engine.Next n = en.liveNext(show);
                String did = fp.calls().substring(before.length());
                check(n.name().equals(c[1]) && !req.exists(), c[0] + ": " + n + " " + rn);
                check(did.contains("am start -n " + show) == (c[0] != null && !c[1].equals("NONE")) && !did.contains("--partition-name")
                        && !did.contains("wipe") && !did.contains("gsi_tool install"), c[0] + " did: " + did);
                check(en.channel() == ReleaseChannel.STABLE, c[0] + ": channel " + en.channel());
            }
            check("apps and settings of the user".equals(Bytes.utf8(Bytes.readFile(made, 1 << 10))), "a refused request touched the data");
            // one image serving three model codes: Lumen OS Live writes all of them
            Bytes.writeFile(req, Bytes.utf8("version=1.0.10-beta2\nmodels=G0130,G0148,G0118\n"));
            Rec rk = new Rec();
            Engine ek = engine(fp, rk);
            check(ek.liveNext(show) == Engine.Next.OK && "1.0.10-beta2".equals(rk.argsOf(Msg.NEXT_ASKED)) && ek.channel() == ReleaseChannel.BETA
                    && !req.exists(), "the beta it names: " + rk);
            check(ek.replaceTrial(false) && "1.0.10-beta2".equals(ek.state("trial.version")) && rk.has(Msg.REPLACE_KEEPS), "replaced: " + rk);
            check("apps and settings of the user".equals(Bytes.utf8(Bytes.readFile(made, 1 << 10))), "the apps and settings went");
            // the rules alone: this app's trial of this model only
            Catalog.Entry three = entry("G0130");
            check(Engine.judgeNext("1.0.10", "G0130", "G0130", "G0148", "1.0.9", three) == Engine.Next.NOT_OURS, "another model's trial");
            check(Engine.judgeNext("1.0.10", "G0130", "G0130", "G0130", "", three) == Engine.Next.NOT_OURS, "no trial of this app");
            check(Engine.judgeNext("1.0.10", "G0130", "", "G0130", "1.0.9", three) == Engine.Next.OTHER_MODEL, "an unknown projector");
            check(Engine.judgeNext("1.0.10", "G01300", "G0130", "G0130", "1.0.9", three) == Engine.Next.OTHER_MODEL, "a code that only starts alike");
        });
        test("script: replace keeps the trial's userdata (refused without a trial, with userdata of another size, without create-partition; a failure after the old system went removes the trial); next reads and removes the request and opens only a named screen; remove takes the request along", () -> {
            FakeProjector fp = projector("sreplace", "G0130");
            File img = new File(fp.files, "image.img"), tail = new File(fp.files, "image.tail");
            Files.copy(IMG_PLAIN.toPath(), img.toPath());
            Bytes.writeFile(tail, new byte[4096]);
            java.util.function.Function<String, Root.Job> job = a -> {
                try {
                    return new Root.Job(a, Root.newNonce()).put("IMG", img.getAbsolutePath()).put("TAIL", tail.getAbsolutePath())
                            .put("IMG_SIZE", String.valueOf(img.length())).put("TAIL_SIZE", "4096").put("TOTAL", String.valueOf(img.length() + 4096))
                            .put("USERDATA", "8589934592").put("IMG_SHA", Bytes.sha256File(img, null, null))
                            .put("TAIL_SHA", Bytes.sha256File(tail, null, null)).put("NEED_KIB", "1").put("MODEL", "G0130");
                } catch (IOException x) { throw new RuntimeException(x); }
            };
            Root.Result none = script(fp, job.apply("replace"));
            check(none.failed && "not_installed".equals(none.failCode), "no trial: " + none.failCode);
            Root.Result ins = script(fp, job.apply("install"));
            check(ins.done, "install: " + ins.failCode);
            Root.Result pr = script(fp, new Root.Job("probe", Root.newNonce()));
            check("8589934592".equals(pr.kv("trial_userdata")) && "1".equals(pr.kv("gsi_keep")), "probe: " + pr.kv);
            File made = new File(fp.root, "data/gsi/dsu/userdata_content");
            Bytes.writeFile(made, Bytes.utf8("apps"));
            Root.Result ok = script(fp, job.apply("replace"));
            check(ok.done && "1".equals(ok.kv("kept")) && "1".equals(ok.kv("armed")) && "apps".equals(Bytes.utf8(Bytes.readFile(made, 64))),
                    "replace: " + ok.failCode + " " + ok.log);
            check(fp.calls().contains("gsi_tool create-partition --partition-name system --size " + (img.length() + 4096)), "call: " + fp.calls());
            run(null, "sh", "-c", "dd if=/dev/null of='" + new File(fp.root, "data/gsi/dsu/userdata_gsi.img.0000") + "' bs=1 seek=4294967296 2>/dev/null");
            Root.Result size = script(fp, job.apply("replace"));
            check(size.failed && "keep_size".equals(size.failCode) && "4294967296".equals(script(fp, new Root.Job("probe", Root.newNonce())).kv("trial_userdata")),
                    "another size: " + size.failCode);
            run(null, "sh", "-c", "dd if=/dev/null of='" + new File(fp.root, "data/gsi/dsu/userdata_gsi.img.0000") + "' bs=1 seek=8589934592 2>/dev/null");
            fp.flag("no_create_partition", true);
            Root.Result tool = script(fp, job.apply("replace"));
            check(tool.failed && "keep_tool".equals(tool.failCode) && "0".equals(script(fp, new Root.Job("probe", Root.newNonce())).kv("gsi_keep")),
                    "no create-partition: " + tool.failCode);
            fp.flag("no_create_partition", false);
            check(!fp.calls().contains("wipe"), "a refusal wiped: " + fp.calls());
            fp.flag("fail_replace", true);
            Root.Result bad = script(fp, job.apply("replace"));
            check(bad.failed && "gsi_replace".equals(bad.failCode) && fp.calls().contains("gsi_tool wipe")
                    && !new File(fp.root, "metadata/gsi/dsu/install_status").exists(), "failed replace: " + bad.failCode);
            fp.flag("fail_replace", false);
            // next: absent, present (read, removed, the screen opened only with SHOW), junk lines dropped
            File req = new File(fp.root, "metadata/lumen_live_next");
            Root.Result n0 = script(fp, new Root.Job("next", Root.newNonce()).put("SHOW", "org.lumen.installer/org.lumen.installer.MainActivity"));
            check(n0.done && "".equals(n0.kv("next_version")) && !fp.calls().contains("am start"), "no request: " + n0.kv);
            Bytes.writeFile(req, Bytes.utf8("version=1.0.10-beta2\nmodels=G0130,G0148\n"));
            Root.Result n1 = script(fp, new Root.Job("next", Root.newNonce()));
            check(n1.done && "1.0.10-beta2".equals(n1.kv("next_version")) && "G0130,G0148".equals(n1.kv("next_models")) && !req.exists()
                    && !fp.calls().contains("am start"), "request without SHOW: " + n1.kv);
            Bytes.writeFile(req, Bytes.utf8("version=1.0.10 $(reboot)\nmodels=G0130\n"));
            Root.Result n2 = script(fp, new Root.Job("next", Root.newNonce()).put("SHOW", "org.lumen.installer/org.lumen.installer.MainActivity"));
            check(n2.done && "".equals(n2.kv("next_version")) && !req.exists() && !fp.calls().contains("am start")
                    && !Pattern.compile("(?m)^reboot").matcher(fp.calls()).find(), "junk request: " + n2.kv);
            Bytes.writeFile(req, Bytes.utf8("version=1.0.10\nmodels=G0130\n"));
            Root.Result n3 = script(fp, new Root.Job("next", Root.newNonce()).put("SHOW", "org.lumen.installer/org.lumen.installer.MainActivity"));
            check(n3.done && "1".equals(n3.kv("shown")) && fp.calls().contains("am start -n org.lumen.installer/org.lumen.installer.MainActivity"),
                    "the screen: " + n3.kv);
            Bytes.writeFile(req, Bytes.utf8("version=1.0.10\nmodels=G0130\n"));
            check(script(fp, new Root.Job("remove", Root.newNonce())).done && !req.exists(), "remove left the request");
        });
        test("catalog: an older catalog (smaller serial) is refused, the kept one stays; a newer one replaces it", () -> {
            resetServer();
            long s = servedSerial();
            FakeProjector fp = projector("older", "G0130");
            seed(fp, withSerial(s + 100));
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(!e.check() && r.has(Msg.CATALOG_OLD) && r.argsOf(Msg.CATALOG_OLD).equals(s + "|" + (s + 100)), "older: " + r.msgs);
            check(e.currentCatalog().serial == s + 100 && !imageRequested() && fp.rootActions.isEmpty(), "kept " + e.currentCatalog().serial);
            publishCatalog(withSerial(s + 200), IDX);
            publish(HB(), IMG_PLAIN, new Pub());
            publishCatalog(withSerial(s + 200), IDX);
            Rec r2 = new Rec();
            Engine e2 = engine(fp, r2);
            check(e2.check() && e2.currentCatalog().serial == s + 200, "newer: " + r2);
            check(Bytes.utf8(Bytes.readFile(new File(fp.files, Engine.CATALOG_NAME), 1 << 20)).contains("\"serial\": " + (s + 200)), "newer not kept");
        });
        test("dump: persist.lumen.report.url off (any entry that is no https address) sends nothing in every build type, before the address filter; with the live signed catalogs", () -> {
            resetServer();
            long s = servedSerial();
            FakeProjector fp = projector("reportsoff", "G0130");
            String ours = "https://stats.lumen-os.net/lumen/v1/report", old = "https://old.example/lumen/v1/report";
            String lab = "https://lab.lumen-os.net/lumen/v1/report", direct = "https://direct.example:8446/lumen/v1/report";
            seed(fp, testCatalogJson().replaceFirst("\"serial\": [0-9]+", "\"serial\": " + (s + 100) + ", \"reports\": [\"" + ours + "\", \"" + old + "\"]"));
            Engine e = engine(fp, new Rec());
            List<Catalog> cats = new java.util.ArrayList<>();
            cats.add(null);                       // no catalog kept
            cats.add(e.currentCatalog());         // the old format, a fixed copy: ours first, then a name that is no Lumen name
            check(e.currentCatalog().reports.equals(Arrays.asList(ours, old)), "the old two-address format: " + e.currentCatalog().reports);
            // the new format, a fixed copy: our address alone (the regenerated live catalogs list one)
            seed(fp, testCatalogJson().replaceFirst("\"serial\": [0-9]+", "\"serial\": " + (s + 101) + ", \"reports\": [\"" + ours + "\"]"));
            check(e.currentCatalog().reports.equals(Arrays.asList(ours)), "the new one-address format: " + e.currentCatalog().reports);
            cats.add(e.currentCatalog());
            // LI_LIVECAT: the three live signed catalogs (catalog.json, catalog-v2.json, catalog-v3.json with their .sig and the
            // list certificate index.x509.pem), fetched read-only; the signature is verified like the app does
            String live = System.getenv("LI_LIVECAT");
            int liveSeen = 0;
            if (live != null && !live.isEmpty()) {
                X509Certificate idx = cert(new File(live, "index.x509.pem"));
                for (String n : new String[] { "catalog.json", "catalog-v2.json", "catalog-v3.json" }) {
                    Catalog c = Catalog.parse(Files.readAllBytes(new File(live, n).toPath()), Files.readAllBytes(new File(live, n + ".sig").toPath()),
                            Arrays.asList(idx));
                    // the live catalogs of before the change list two addresses, the regenerated ones only ours: both are read
                    check(c.reports.contains(ours) && c.reports.size() >= 1 && c.reports.size() <= 2, n + " lists our report address (and maybe one more): " + c.reports);
                    cats.add(c);
                    liveSeen++;
                }
                check(liveSeen == 3, "three live catalogs");
            }
            String[] bans = { "off", "OFF", " off ", "off,", ",", "https://", "none", "0", "ftp://x", "http://stats.lumen-os.net/lumen/v1/report",
                    ours + " off", "off " + ours, direct + ",off", ours + " http://x.example/lumen/v1/report" };
            for (Catalog c : cats) {
                String what = c == null ? "no catalog" : "catalog " + c.serial + " " + c.reports;
                for (String v : bans) {
                    check(legacyDumpUrls(c, v.trim()).isEmpty(), "the merge base read '" + v + "' as off: " + legacyDumpUrls(c, v.trim()));
                    for (boolean dbg : new boolean[] { false, true }) {
                        List<String> got = Engine.reportAddresses(c, v, dbg, org.lumen.report.ReportUrl.DEFAULTS);
                        check(got.isEmpty(), "unit '" + v + "' (debug build " + dbg + ", " + what + ") must send nothing: " + got);
                    }
                }
                // everything else: a debug build answers as the merge base did; a release build only to Lumen names
                String[] rest = { "", "   ", ours, lab, old, direct, direct + ", " + lab, " " + lab + " ", old + " " + ours };
                for (String v : rest) {
                    check(Engine.reportAddresses(c, v, true, org.lumen.report.ReportUrl.DEFAULTS).equals(legacyDumpUrls(c, v.trim())),
                            "debug build, unit '" + v + "' as before: " + Engine.reportAddresses(c, v, true, org.lumen.report.ReportUrl.DEFAULTS));
                    List<String> got = Engine.reportAddresses(c, v, false, org.lumen.report.ReportUrl.DEFAULTS);
                    check(!got.isEmpty() && org.lumen.report.ReportUrl.ours(got).equals(got), "release build, unit '" + v + "' (" + what + ") only Lumen names: " + got);
                }
                List<String> fromCatalog = c == null ? org.lumen.report.ReportUrl.DEFAULTS : org.lumen.report.ReportUrl.ours(c.reports);
                check(fromCatalog.isEmpty() ? true : Engine.reportAddresses(c, "", false, org.lumen.report.ReportUrl.DEFAULTS).equals(fromCatalog),
                        "release build, no unit address: the catalog's Lumen names " + fromCatalog);
                check(Engine.reportAddresses(c, " " + direct, false, org.lumen.report.ReportUrl.DEFAULTS).equals(fromCatalog),
                        "release build, a foreign address of the unit is ignored, the catalog's names stand");
                check(Engine.reportAddresses(c, ours + ", " + direct, false, org.lumen.report.ReportUrl.DEFAULTS).equals(Arrays.asList(ours)),
                        "release build: the unit's own Lumen name");
            }
            // the engine itself (release build by default): the property of the unit with the kept catalog
            check(!cfg().debugBuild, "a release build by default");
            Map<String, String> pp = new java.util.HashMap<>();
            check(e.dumpUrls(pp).equals(Arrays.asList(ours)), "no property: the catalog's Lumen names: " + e.dumpUrls(pp));
            for (String v : new String[] { "off", " off ", "" , direct }) {
                pp.put("persist.lumen.report.url", v);
                List<String> got = e.dumpUrls(pp);
                check(v.equals("off") || v.equals(" off ") ? got.isEmpty() : got.equals(Arrays.asList(ours)), "engine, unit '" + v + "': " + got);
            }
            if (liveSeen == 0) System.out.println("note: LI_LIVECAT not set, the live catalogs were not read");
        });
        test("catalog: of its report list only the names under a Lumen domain are taken, none of them = the app's default", () -> {
            resetServer();
            long s = servedSerial();
            FakeProjector fp = projector("reports", "G0130");
            String ours = "https://stats.lumen-os.net/lumen/v1/report", old = "https://old.example/lumen/v1/report";
            seed(fp, testCatalogJson().replaceFirst("\"serial\": [0-9]+", "\"serial\": " + (s + 100)
                    + ", \"reports\": [\"" + old + "\", \"" + ours + "\"]"));
            Engine e = engine(fp, new Rec());
            check(e.currentCatalog().reports.equals(Arrays.asList(old, ours)), "the catalog's list as signed: " + e.currentCatalog().reports);
            check(e.dumpUrls(new java.util.HashMap<>()).equals(Arrays.asList(ours)), "only ours: " + e.dumpUrls(new java.util.HashMap<>()));
            seed(fp, testCatalogJson().replaceFirst("\"serial\": [0-9]+", "\"serial\": " + (s + 200) + ", \"reports\": [\"" + old + "\"]"));
            Engine e2 = engine(fp, new Rec());
            check(e2.currentCatalog().serial == s + 200 && e2.dumpUrls(new java.util.HashMap<>()).equals(cfg().dumpUrls)
                    && cfg().dumpUrls.equals(org.lumen.report.ReportUrl.DEFAULTS),
                    "none of ours: the default " + e2.dumpUrls(new java.util.HashMap<>()));
        });
        test("catalog: the first start downloads it and keeps it; offline with a kept one says its day; offline without one says so", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("first", "G0130");
            noCache(fp);
            Rec r0 = new Rec();
            Engine e0 = engine(fp, r0);
            check(e0.detect().verdict == Msg.CATALOG_MISSING, "detect with no catalog: " + e0.det.verdict);
            check(e0.check() && new File(fp.files, Engine.CATALOG_NAME).isFile() && new File(fp.files, Engine.CATALOG_NAME + ".sig").isFile(), "first: " + r0);
            Engine.Config off = cfg();
            off.catalogUrl = "http://127.0.0.1:1/Project-Lumen-OS/lumen-installer/releases/download/index/" + Engine.CATALOG_NAME;
            off.retries = 0;
            Rec r = new Rec();
            Engine e = new Engine(fp, off, r);
            check(!e.check() && r.has(Msg.CATALOG_OFFLINE) && r.argsOf(Msg.CATALOG_OFFLINE).equals(day(servedSerial())), "offline: " + r.msgs);
            check(e.det != null && e.det.ok() && e.det.catalogSerial == servedSerial(), "the kept catalog gives the verdict: " + (e.det == null ? null : e.det.verdict));
            FakeProjector fq = projector("offnone", "G0130");
            noCache(fq);
            Rec r2 = new Rec();
            Engine e2 = new Engine(fq, off, r2);
            check(!e2.check() && r2.has(Msg.NET_FAILED) && !r2.has(Msg.CATALOG_OFFLINE) && e2.det.verdict == Msg.CATALOG_MISSING, "no catalog: " + r2.msgs);
            check(fq.rootActions.isEmpty(), "root without a catalog");
        });
        test("catalog: catalog-v3.json only (catalog.json and catalog-v2.json stay the files of 1.0.3 and 1.0.4 to 1.0.14): never downloaded, their kept copies never read, each file its own serial", () -> {
            check(Engine.CATALOG_URL.equals("https://github.com/Project-Lumen-OS/lumen-installer/releases/download/index/catalog-v3.json")
                    && Engine.CATALOG_NAME.equals("catalog-v3.json"), "the address: " + Engine.CATALOG_URL);
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            long s = servedSerial();
            // the file of 1.0.3 on the server says something else (a newer serial, a code this app refuses): never read
            byte[] v1 = Bytes.utf8(withSerial(s + 500).replace("\"model\": \"G0058\"", "\"model\": \"g0058\""));
            Bytes.writeFile(new File(GH, "index/catalog.json"), v1);
            Bytes.writeFile(new File(GH, "index/catalog.json.sig"), sign(IDX, v1));
            // the file of 1.0.4 to 1.0.14 too (a newer serial, a stock version that file never has): never read
            byte[] v2 = Bytes.utf8(withSerial(s + 600).replace("\"model\": \"G0058\"", "\"model\": \"g0058\""));
            Bytes.writeFile(new File(GH, "index/catalog-v2.json"), v2);
            Bytes.writeFile(new File(GH, "index/catalog-v2.json.sig"), sign(IDX, v2));
            // an update from 1.0.3 or 1.0.14 leaves its kept catalog.json / catalog-v2.json, here newer than the
            // catalog-v3.json served: other files
            FakeProjector fp = projector("v3only", "G0130");
            byte[] kept1 = Bytes.utf8(withSerial(s + 400)), kept2 = Bytes.utf8(withSerial(s + 450));
            Bytes.writeFile(new File(fp.files, "catalog.json"), kept1);
            Bytes.writeFile(new File(fp.files, "catalog.json.sig"), sign(IDX, kept1));
            Bytes.writeFile(new File(fp.files, "catalog-v2.json"), kept2);
            Bytes.writeFile(new File(fp.files, "catalog-v2.json.sig"), sign(IDX, kept2));
            resetRequests();
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.check() && !r.has(Msg.CATALOG_OLD) && e.currentCatalog().serial == s, "catalog-v3.json " + s + " beside kept older files " + (s + 400) + ", " + (s + 450) + ": " + r.msgs);
            for (String q : requests()) check(!q.contains("/catalog.json") && !q.contains("/catalog-v2.json"), "a file of an older app requested: " + q);
            check(Arrays.equals(Bytes.readFile(new File(fp.files, "catalog.json"), 1 << 20), kept1), "the kept file of 1.0.3 changed");
            check(Arrays.equals(Bytes.readFile(new File(fp.files, "catalog-v2.json"), 1 << 20), kept2), "the kept file of 1.0.14 changed");
        });
        test("catalog: a model code of another capital letter (TITAN Noir Pro H0062): no build yet until listed, then offered like any model, its config folder checked", () -> {
            resetServer();
            FakeProjector fp = projector("titan", "H0062");
            Rec r0 = new Rec();
            check(!engine(fp, r0).check() && r0.last() == Msg.NO_BUILD && r0.argsOf(Msg.NO_BUILD).startsWith("H0062|"), "not listed: " + r0.msgs);
            // its entry: the X50 Ultra build under the TITAN code, its own stock version, its own config folder checked
            Map<String, Object> h = ixMap(toJson(ixEntry(CAT, "G0111")).replace("\"v1.2.64\"", "\"v1.2.99\""));
            recode(h, "H0062");
            h.put("name", "XGIMI TITAN Noir Pro");
            h.put("product", null);
            h.put("config_check", true);
            h.put("config_file", "/mnt/vendor/xgimiconfig/H0062/system.ini");
            models(CAT).add(h);
            publish(new Tgt("H0062", ReleaseChannel.BETA), IMG_PLAIN, ver("1.0.10-beta3"));
            FakeProjector fq = projector("titan_listed", "H0062");
            Rec r1 = new Rec();
            check(!engine(fq, r1).check() && r1.last() == Msg.MODEL_CONFIG_MISSING, "no config folder of its code: " + r1.msgs);
            // a projector that starts by a jump runs the script in a room of its own: what the list names has to be mounted there too (it was not in 1.0.18, and every Play 6 was refused)
            String jump = new String(Bytes.readFile(new File("assets/lumen_jump.sh"), 1 << 20), java.nio.charset.StandardCharsets.UTF_8);
            java.util.regex.Matcher room = Pattern.compile("mountinfo \\| grep -E \"(\\^/\\([^\"]+)\"").matcher(jump);
            check(room.find() && Pattern.compile(room.group(1)).matcher("/mnt/vendor/xgimiconfig").find(), "the room lacks the settings of the maker");
            File cf = new File(fq.root, "mnt/vendor/xgimiconfig/H0062/system.ini");
            cf.getParentFile().mkdirs();
            Bytes.writeFile(cf, Bytes.utf8("[H0062]\n"));
            Rec r2 = new Rec();
            Engine e = engine(fq, r2);
            check(e.check() && "1.0.10-beta3".equals(e.version) && "H0062".equals(e.det.code) && e.det.betaOnly && e.canStart(), "listed: " + r2);
            FakeProjector fx = projector("titan_x50", "G0111");
            Rec r3 = new Rec();
            check(engine(fx, r3).check(), "the X50 Ultra beside it: " + r3);
        });
        test("catalog-v3: a projector of another maker (JMGO KD11CN) by the catalog alone: its match rule, stock 1.1.52.6 from its stock property, its maker in the texts, its note, root over its own adb, Live only; XGIMI beside it unchanged", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            publish(new Tgt("G0155", ReleaseChannel.BETA), IMG_FOOTER, ver("1.0.10-beta1"));
            CAT.remove("makers");
            publishCatalog();
            FakeProjector f0 = jmgo("jmgo_none");
            Rec r0 = new Rec();
            check(!engine(f0, r0).check() && r0.last() == Msg.NO_BUILD && r0.argsOf(Msg.NO_BUILD).startsWith("?|") && f0.rootActions.isEmpty(),
                    "no row, no maker: not supported yet, no root: " + r0.msgs + " " + f0.rootActions);
            // its maker known (the catalog's makers): named by its model property, still no build
            List<Object> makers = new ArrayList<>();
            Map<String, Object> mk = new LinkedHashMap<>();
            mk.put("maker", "JMGO");
            mk.put("model_props", new ArrayList<>(Arrays.asList("ro.boot.jmgo.device")));
            mk.put("stock_prop", "ro.build.version.incremental");
            Map<String, Object> adb = new LinkedHashMap<>();
            adb.put("route", "adb");
            mk.put("root", adb);
            makers.add(mk);
            CAT.put("makers", makers);
            publishCatalog();
            Rec rm = new Rec();
            Engine em = engine(jmgo("jmgo_maker"), rm);
            check(!em.check() && rm.last() == Msg.NO_BUILD && rm.argsOf(Msg.NO_BUILD).startsWith("KD11CN|") && "JMGO".equals(em.det.maker)
                    && "1.1.52.6".equals(em.det.stock), "maker known: " + rm.msgs);
            // its row: the RS30 build under the JMGO code and release, its own rules and stock system
            Map<String, Object> j = ixMap(toJson(ixEntry(CAT, "G0155")).replace("\"v1.1.42\"", "\"1.1.52.6\"").replace("/rs30-", "/jmgo-kd11cn-"));
            j.put("model", "KD11CN");
            j.put("name", "JMGO N5S Ultra Max");
            j.put("board", "mt9952");
            // its product checked in the property its row names (not the XGIMI one)
            j.put("product", "KD11CN_an64_cd");
            j.put("product_prop", "ro.product.name");
            j.put("config_check", false);
            j.remove("config_file");
            j.put("match", ixMap("{\"m\": [{\"all\": [{\"prop\": \"ro.boot.jmgo.device\", \"equals\": \"KD11CN\"}, {\"prop\": \"ro.build.fingerprint\", \"matches\": \"JMGO/KD11CN.*\"}]}]}").get("m"));
            j.put("maker", "JMGO");
            j.put("stock_prop", "ro.build.version.incremental");
            j.put("root", adb);
            Map<String, Object> note = new LinkedHashMap<>();
            note.put("en", "First test build for JMGO.");
            note.put("ru", "Первая тестовая сборка для JMGO.");
            j.put("note", note);
            for (Object b : (List<Object>) j.get("builds")) ((Map<String, Object>) b).put("install", false);
            models(CAT).add(j);
            publish(new Tgt("KD11CN", ReleaseChannel.BETA), IMG_FOOTER, ver("1.0.10-beta1"));
            // the fingerprint rule does not hold (another firmware): no row
            FakeProjector fw = jmgo("jmgo_otherfw");
            fw.props.put("ro.build.fingerprint", "OTHER/KD11CN:14/x");
            Rec rw = new Rec();
            check(!engine(fw, rw).check() && rw.last() == Msg.NO_BUILD, "a rule does not hold: " + rw.msgs);
            // its adb does not answer: said what to turn on, nothing written
            FakeProjector fa = jmgo("jmgo_noadb");
            fa.rootAvailable = false;
            Rec ra = new Rec();
            check(!engine(fa, ra).check() && ra.last() == Msg.ROOT_DEBUG_UNAVAILABLE && fa.routes.equals(Arrays.asList("adb")), "no adb: " + ra.msgs + " " + fa.routes);
            FakeProjector fq = jmgo("jmgo_listed");
            // a property of the XGIMI name with another value: the app checks the one the row names
            fq.props.put("ro.vendor.xgimi.product.name", "Other_product");
            Rec r1 = new Rec();
            Engine e = engine(fq, r1);
            check(e.check() && "KD11CN".equals(e.det.code) && "JMGO".equals(e.det.maker) && "First test build for JMGO.".equals(e.det.note)
                    && "1.0.10-beta1".equals(e.version) && e.det.betaOnly && e.canStart(), "listed: " + r1);
            check(fq.lastConf.contains("MODEL_PROP=ro.boot.jmgo.device\n") && fq.lastConf.contains("PRODUCT_PROP=ro.product.name\n") && !fq.lastConf.contains("CONFIG_FILE"),
                    "probe job: " + fq.lastConf);
            check(e.prepareAll() && e.trialOnly() && e.start(), "the trial starts (Live only): " + r1);
            check(!fq.routes.isEmpty() && fq.routes.stream().allMatch("adb"::equals) && fq.lastConf.contains("MODEL=KD11CN\n"), "routes " + fq.routes + " " + fq.lastConf);
            // the same row in Russian: its own note
            Engine.Config ru = cfg();
            ru.lang = "ru";
            Rec r2 = new Rec();
            Engine e2 = new Engine(jmgo("jmgo_ru"), ru, r2);
            check(e2.check() && "Первая тестовая сборка для JMGO.".equals(e2.det.note), "ru note: " + e2.det.note);
            // an XGIMI projector beside it: its own rules and route from its row, XGIMI in its texts, no note
            FakeProjector fx = projector("jmgo_x", "G0130");
            Rec r3 = new Rec();
            Engine ex = engine(fx, r3);
            check(ex.check() && "XGIMI".equals(ex.det.maker) && ex.det.note.isEmpty() && fx.routes.stream().allMatch("service"::equals)
                    && fx.lastConf.contains("MODEL_PROP=ro.boot.xgimi.modelname\n") && fx.lastConf.contains("PRODUCT_PROP=ro.vendor.xgimi.product.name\n")
                    && fx.lastConf.contains("CONFIG_FILE=/mnt/vendor/xgimiconfig/G0130/system.ini\n"), "XGIMI beside it: " + r3 + " " + fx.routes + " " + fx.lastConf);
            // an XGIMI unit that names its code only in the older property is still found (its second rule set)
            FakeProjector fo = projector("jmgo_xold", "G0155");
            fo.props.remove("ro.boot.xgimi.modelname");
            fo.props.put("ro.xgimi.modelname", "G0155");
            Rec r4 = new Rec();
            Engine eo = engine(fo, r4);
            check(eo.check() && "G0155".equals(eo.det.code) && fo.lastConf.contains("MODEL_PROP=ro.xgimi.modelname\n"), "older property: " + r4 + " " + fo.lastConf);
            models(CAT).remove(j);
            CAT.remove("makers");
            publishCatalog();
        });
        test("jump: a stock system that cannot start a trial: every job runs in the room, its module comes once and only with the sum of the list, the trial is armed", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            Map<String, Object> row = ixEntry(CAT, "G0130");
            byte[] module = Bytes.utf8("a kernel module");
            File there = new File(GH, "z9x-hb-jump/start.ko");
            there.getParentFile().mkdirs();
            Bytes.writeFile(there, module);
            String start = "{\"route\": \"jump\", \"module\": \"" + base() + "z9x-hb-jump/start.ko\", \"size\": " + module.length + ", \"sha256\": \""
                    + Bytes.sha256Hex(module) + "\", \"args\": [\"wdt=60\", \"dtb_at=0x23000000\"], \"kernels\": [\"" + "a".repeat(64) + "\", \"" + "b".repeat(64)
                    + "\"], \"keep\": [\"debugserver\", \"feeder\"], \"metadata\": \"cache\"}";
            row.put("start", ixMap(start));
            publishCatalog();
            FakeProjector fp = projector("jump_ok", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.check() && e.prepareAll() && e.start(), "the trial is written: " + r);
            String calls = Bytes.utf8(Files.readAllBytes(fp.calls.toPath()));
            check(calls.contains("room /mnt/lumen_room ") && calls.contains("/cache") && calls.contains("gsi_tool install"), "in the room: " + calls);
            // an install that fails: the screen says what the tool said, and that nothing is left only when the room has seen that
            for (boolean left : new boolean[] { false, true }) {
                FakeProjector ff = projector("jump_fail_" + left, "G0130");
                ff.flag("fail_half", true);
                if (left) Bytes.writeFile(new File(ff.root, "fail_half"), Bytes.utf8("half an install" + " and more".repeat(40) + "\n"));
                ff.flag("wipe_nothing", left);
                Rec rf = new Rec();
                Engine ef = engine(ff, rf);
                check(ef.check() && ef.prepareAll() && !ef.start(), "failed: " + rf);
                String said = rf.argsOf(left ? Msg.START_FAILED_LEFT : Msg.START_FAILED);
                check((left ? said.startsWith("gsi_install: rc 74, half an install and more") && said.endsWith("...") && said.length() < 140 : said.equals("gsi_install: rc 74, half an install"))
                                && !rf.has(left ? Msg.START_FAILED : Msg.START_FAILED_LEFT),
                        "left " + left + ": " + rf.msgs);
                ff.flag("fail_half", false);
                ff.flag("wipe_nothing", false);
                check(ef.start(), "the next try: " + rf.msgs);
            }
            // files of a broken install (the power went) take the room that the next one needs. It removes them first, so the check before it counts that room as free
            FakeProjector ff = projector("jump_full", "G0130");
            Rec rf = new Rec();
            Engine ef = engine(ff, rf);
            check(ef.check() && ef.prepareAll() && ef.check(), "prepared: " + rf);
            byte[] junk = new byte[8 << 20];
            new java.util.Random(1).nextBytes(junk);
            File half = new File(ff.root, "data/gsi/dsu/userdata_gsi.img.0000");
            Bytes.writeFile(half, junk);
            ff.flag("df_trial", true);
            long need = Long.parseLong(ef.state("need.bytes")) / 1024;
            ff.dfKib(need + 2048);   // 2 MiB more than the plan without those files, 6 MiB less with them
            check(ef.startNewest() && ff.calls().lastIndexOf("gsi_tool wipe") < ff.calls().lastIndexOf("gsi_tool install"), "files left: " + rf + " " + ff.calls());
            // not enough even without them: refused as before, nothing is written or removed
            FakeProjector fz = projector("jump_full_more", "G0130");
            Bytes.writeFile(new File(fz.root, "data/gsi/dsu/userdata_gsi.img.0000"), junk);
            fz.flag("df_trial", true);
            fz.dfKib(need - 2048);
            Rec rz = new Rec();
            check(!engine(fz, rz).check() && rz.last() == Msg.NO_SPACE && !fz.calls().contains("gsi_tool wipe"), "too full: " + rz + " " + fz.calls());
            check(fp.lastConf.contains("JUMP_SHA=" + Bytes.sha256Hex(module) + "\n") && fp.lastConf.contains("JUMP_ARGS=wdt=60,dtb_at=0x23000000\n")
                    && fp.lastConf.contains("JUMP_META=cache\n") && fp.lastConf.contains("JUMP_KEEP=debugserver,feeder\n") && fp.lastConf.contains("JUMP_KERNELS=" + "a".repeat(64) + "," + "b".repeat(64) + "\n"), "job: " + fp.lastConf);
            // a module with another sum: no root job at all
            Bytes.writeFile(there, Bytes.utf8("another module!"));
            FakeProjector fb = projector("jump_bad", "G0130");
            Rec rb = new Rec();
            check(!engine(fb, rb).check() && fb.rootActions.isEmpty(), "another module: " + rb + " " + fb.rootActions);
            // a projector beside it has none of it
            for (String[] bad : new String[][] {{"\"jump\"", "\"walk\""}, {"wdt=60", "wdt=60 rm"}, {"\"cache\"", "\"../x\""}, {"\"size\": ", "\"size\": -"}}) {
                row.put("start", ixMap(start.replace(bad[0], bad[1])));
                publishCatalog();
                FakeProjector fw = projector("jump_word", "G0130");
                check(!engine(fw, new Rec()).check() && fw.rootActions.isEmpty(), "taken: " + bad[1]);
            }
            row.remove("start");
            publishCatalog();
            FakeProjector fn = projector("jump_none", "G0130");
            Rec rn = new Rec();
            check(engine(fn, rn).check() && !fn.lastConf.contains("JUMP"), "no start in the list: " + fn.lastConf);
        });
        test("catalog-v3: the match rules and the stock system keys are checked (root route, properties, files, note), a model code of capitals and digits and a stock version without v are taken", () -> {
            Map<String, Object> c = ixMap(testCatalogJson());
            Map<String, Object> j = ixMap(toJson(ixEntry(c, "G0155")).replace("\"v1.1.42\"", "\"1.1.52.6\""));
            j.put("model", "KD11CN");
            j.put("maker", "JMGO");
            j.put("match", ixMap("{\"m\": [{\"all\": [{\"prop\": \"ro.boot.jmgo.device\", \"equals\": \"KD11CN\"}]}]}").get("m"));
            j.put("root", ixMap("{\"route\": \"adb\"}"));
            j.remove("product_prop");
            j.remove("config_file");
            models(c).add(j);
            byte[] ok = Bytes.utf8(toJson(c));
            Catalog cat = Catalog.parse(ok, sign(IDX, ok), Collections.singletonList(IDX_CERT), true);
            Catalog.Entry k = cat.find("KD11CN");
            check(k != null && Catalog.ROUTE_ADB.equals(k.root.route) && "JMGO".equals(k.maker) && k.note.isEmpty() && k.productProp == null
                    && "1.1.52.6".equals(k.stock.get(0).version) && "ro.boot.jmgo.device".equals(k.match.get(0).codeProp), "taken");
            Catalog.Entry x = cat.find("G0155");
            check(x != null && Catalog.ROUTE_SERVICE.equals(x.root.route) && "debugserver".equals(x.root.service) && "XGIMI".equals(x.maker)
                    && x.match.size() == 2, "XGIMI row from the catalog");
            Map<String, String> pr = new HashMap<>();
            pr.put("ro.boot.jmgo.device", "KD11CN");
            check(cat.match(pr) == k, "found by its rule");
            pr.put("ro.boot.jmgo.device", "KD12CN");
            check(cat.match(pr) == null, "another code in the property");
            String[] bad = { "\"root\": {\"route\": \"su\"}", "\"root\": {\"route\": \"service\", \"service\": \"x\"}", "\"maker\": \"<b>\"",
                    "\"match\": [{\"all\": []}]", "\"match\": [{\"all\": [{\"prop\": \"ro.boot.jmgo.device\", \"equals\": \"KD12CN\"}]}]",
                    "\"match\": [{\"all\": [{\"prop\": \"ro boot\", \"equals\": \"KD11CN\"}]}]",
                    "\"match\": [{\"all\": [{\"prop\": \"ro.a.b\", \"equals\": \"KD11CN\", \"matches\": \"K.*\"}]}]",
                    "\"match\": [{\"all\": [{\"prop\": \"ro.a.b\", \"equals\": \"KD11CN\"}, {\"prop\": \"ro.c.d\", \"matches\": \"(\"}]}]",
                    "\"config_file\": \"/mnt/../x\"", "\"stock_prop\": \"RO.X\"",
                    "\"model\": \"kd11cn\", \"match\": [{\"all\": [{\"prop\": \"ro.boot.jmgo.device\", \"equals\": \"kd11cn\"}]}]", "\"note\": {\"ru\": \"x\"}", "\"model\": \"KD1\"", "\"model\": \"kd11cn\"",
                    "\"model\": \"KD11CNKD11CNK\"" };
            for (String b : bad) {
                Map<String, Object> y = ixMap(toJson(c));
                Map<String, Object> yj = ixEntry(y, "KD11CN");
                Map<String, Object> one = ixMap("{" + b + "}");
                yj.putAll(one);
                byte[] x1 = Bytes.utf8(toJson(y));
                boolean refused = false;
                try { Catalog.parse(x1, sign(IDX, x1), Collections.singletonList(IDX_CERT), true); } catch (Catalog.Bad e) { refused = true; }
                check(refused, b + " taken");
            }
            // makers: a projector no row matches, named by its maker's property
            Map<String, Object> y = ixMap(toJson(c));
            y.put("makers", ixMap("{\"m\": [{\"maker\": \"ACME\", \"model_props\": [\"ro.boot.acme.model\"], \"root\": {\"route\": \"adb\"}}]}").get("m"));
            byte[] x2 = Bytes.utf8(toJson(y));
            Catalog cy = Catalog.parse(x2, sign(IDX, x2), Collections.singletonList(IDX_CERT), true);
            Map<String, String> acme = new HashMap<>();
            acme.put("ro.boot.acme.model", "A7");
            check(cy.match(acme) == null && cy.maker(acme) != null && "A7".equals(cy.maker(acme).code(acme)) && "ACME".equals(cy.maker(acme).maker)
                    && Catalog.STOCK_PROP.equals(cy.maker(acme).stockProp), "makers");
            y.put("makers", ixMap("{\"m\": [{\"maker\": \"ACME\", \"model_props\": []}]}").get("m"));
            byte[] x3 = Bytes.utf8(toJson(y));
            boolean refused = false;
            try { Catalog.parse(x3, sign(IDX, x3), Collections.singletonList(IDX_CERT), true); } catch (Catalog.Bad e) { refused = true; }
            check(refused, "a maker without model properties taken");
        });
        test("adb route (AdbShell): root on a userdebug adbd, the shell is root after its restart; already root asks nothing; a user firmware stays without root; a key wanted is refused; the script path is checked", () -> {
            try (FakeAdbd d = new FakeAdbd()) {
                List<String> said = new ArrayList<>();
                check(d.client().ensureRoot(8000, said::add) && d.root, "root: " + d.services);
                check(d.services.get(0).equals("shell:id -u") && d.services.contains("root:") && d.services.get(d.services.size() - 1).equals("shell:id -u"), "asked " + d.services);
                check(said.size() == 1 && said.get(0).contains("restarting adbd as root"), "said " + said);
                d.services.clear();
                check(d.client().ensureRoot(8000, said::add) && d.services.equals(Arrays.asList("shell:id -u")), "already root: " + d.services);
                String cmd = AdbShell.detached("/data/user/0/org.lumen.installer/files/root/lumen_installer.sh");
                check("".equals(d.client().run(cmd, 5000)) && d.services.get(d.services.size() - 1).equals(cmd)
                        && cmd.startsWith("shell:nohup /system/bin/sh /data/user/0/org.lumen.installer/files/root/lumen_installer.sh ") && cmd.endsWith(" &"), "detached: " + cmd);
            }
            try (FakeAdbd d = new FakeAdbd()) {
                d.rootAllowed = false;
                List<String> said = new ArrayList<>();
                check(!d.client().ensureRoot(2500, said::add) && !d.root && said.get(0).contains("cannot run as root"), "user firmware: " + said);
            }
            try (FakeAdbd d = new FakeAdbd()) {
                d.wantsKey = true;
                boolean key = false;
                try { d.client().ensureRoot(2000, x -> { }); } catch (AdbShell.KeyNeeded k) { key = true; }
                check(key && d.services.isEmpty(), "a key wanted: " + d.services);
            }
            for (String bad : new String[] { "/data/a b.sh", "/data/a;reboot", "/data/$(x)" }) {
                boolean refused = false;
                try { AdbShell.detached(bad); } catch (IllegalArgumentException e) { refused = true; }
                check(refused, "script path taken: " + bad);
            }
            // nobody listening: an IOException, never a hang
            int free;
            try (java.net.ServerSocket ss = new java.net.ServerSocket(0)) { free = ss.getLocalPort(); }
            boolean io = false;
            try { new AdbShell("127.0.0.1", free, 1000).uid(); } catch (IOException e) { io = true; }
            check(io, "no daemon answered without an error");
        });
        test("catalog: the release does not match the catalog (sha256, size on the server): refused before the download", () -> {
            for (int k = 0; k < 2; k++) {
                resetServer();
                Pub p = new Pub();
                if (k == 0) p.catalogSha = "00000000000000000000000000000000000000000000000000000000000000aa";
                else p.catalogSize = IMG_PLAIN.length() + 4096;
                publish(HB(), IMG_PLAIN, p);
                FakeProjector fp = projector("mm" + k, "G0130");
                Rec r = new Rec();
                check(!engine(fp, r).check() && r.last() == Msg.CATALOG_MISMATCH, k + ": " + r.msgs);
                check(!imageRequested(), k + ": image requested");
            }
        });
        test("catalog: SHA256SUMS signed with a key the catalog does not give this model, or changed after signing: refused before the image", () -> {
            for (int k = 0; k < 2; k++) {
                resetServer();
                Pub p = new Pub();
                if (k == 0) p.sumsKey = OTA2; else p.tamperSums = true;
                publish(HB(), IMG_PLAIN, p);
                Rec r = new Rec();
                check(!engine(projector("sums" + k, "G0130"), r).check() && r.last() == Msg.SUMS_BAD_SIG, k + ": " + r.msgs);
                check(!imageRequested(), k + ": image requested");
            }
        });
        // ---- Version: Stable (default) / Beta (the newest beta), from the catalog; the choice lives in the state file
        test("channel: Stable is the default with a beta published; the choice names both versions; only the stable release is read", () -> {
            resetServer();
            publishBoth();
            FakeProjector fp = projector("chs", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.channel() == ReleaseChannel.STABLE && e.check() && "1.0.9".equals(e.version), "check: " + r);
            check(e.det.betaOffered && !e.det.betaOnly && "1.0.9".equals(e.det.stableVersion) && "1.0.10-beta8".equals(e.det.betaVersion), "choice " + e.det.stableVersion + "/" + e.det.betaVersion);
            String q = String.join("\n", requests());
            check(q.contains("/z9x-hb-1.0.9/") && !q.contains("1.0.10-beta8"), "Stable read the beta: " + q);
            check(e.imageUrl.endsWith("/z9x-hb-1.0.9/lumen-os-hb-1.0.9-nogms-system.img"), "url " + e.imageUrl);
        });
        test("channel: Beta chosen reads the newest beta; install open (the catalog says so); remembered; back to Stable", () -> {
            resetServer();
            publishBoth();
            FakeProjector fp = projector("chb", "G0130");
            engine(fp, new Rec()).setChannel(ReleaseChannel.BETA);
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.channel() == ReleaseChannel.BETA && e.check() && "1.0.10-beta8".equals(e.version), "remembered beta: " + r);
            check(e.imageUrl.endsWith("/z9x-hb-1.0.10-beta8/lumen-os-hb-1.0.10-beta8-nogms-system.img") && !String.join("\n", requests()).contains("/z9x-hb-1.0.9/"), "url " + e.imageUrl);
            check(e.download() && e.verify() && r.has(Msg.HANDOVER_YES) && e.prepare() && !e.trialOnly(), "beta chain: " + r);
            e.setChannel(ReleaseChannel.STABLE);
            Rec r2 = new Rec();
            Engine e2 = engine(fp, r2);
            check(e2.check() && "1.0.9".equals(e2.version) && !e2.imageFile().exists(), "stable again (the beta download dropped): " + r2);
        });
        test("channel: an unknown stored value is Stable", () -> {
            resetServer();
            publishBoth();
            FakeProjector fp = projector("chu", "G0130");
            Bytes.writeFile(new File(fp.files, "state.properties"), Bytes.utf8("channel=Beta\n"));
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.channel() == ReleaseChannel.STABLE && e.check() && "1.0.9".equals(e.version), "unknown value: " + r);
        });
        test("channel: a beta only (Z9X HB G0148, X50 Ultra Max, RS30): no choice, the beta is read whatever is stored, the HB installs, the other two are trial only", () -> {
            for (String[] m : new String[][] { { "G0148", "1.0.10-beta12" }, { "G0100", "1.0.10-beta3" }, { "G0155", "1.0.10-beta1" } }) {
                resetServer();
                publish(new Tgt(m[0], ReleaseChannel.BETA), m[0].equals("G0155") ? IMG_FOOTER : IMG_PLAIN, ver(m[1]));
                for (ReleaseChannel c : ReleaseChannel.values()) {
                    FakeProjector fp = projector("bo_" + m[0] + c, m[0]);
                    Rec r = new Rec();
                    Engine e = engine(fp, r);
                    e.setChannel(c);
                    check(e.check() && m[1].equals(e.version) && e.det.betaOnly && !e.det.betaOffered && e.trialOnly() != m[0].equals("G0148"), m[0] + " " + c + ": " + r);
                }
            }
        });
        test("channel: a Beta whose SHA256SUMS is signed with another key is refused, the Stable still works", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            Pub b = beta8();
            b.sumsKey = OTA2;
            publish(HB().asBeta(), IMG_PLAIN, b);
            FakeProjector fp = projector("chsig", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            e.setChannel(ReleaseChannel.BETA);
            check(!e.check() && r.last() == Msg.SUMS_BAD_SIG && !imageRequested(), "beta: " + r.msgs);
            e.setChannel(ReleaseChannel.STABLE);
            Rec r2 = new Rec();
            check(engine(fp, r2).check(), "stable: " + r2);
        });
        // ---- what a finished XGIMI update left: what the check says is what this build's install really does
        test("leftovers: Z9X stable 1.0.10 does not clear them (said, install closed, the trial works); Beta 1.0.11-beta3 clears them (install open)", () -> {
            resetServer();
            publish(Z9X(), IMG_PLAIN, ver("1.0.10"));
            publish(Z9X().asBeta(), IMG_HANDOVER, ver("1.0.11-beta3"));
            FakeProjector a = projector("cowst", "G0082");
            a.mapped("system_a-cow", 7, 1730048);
            a.mapped("vendor_a-cow", 8, 2097152);
            Rec ra = new Rec();
            Engine ea = engine(a, ra);
            check(ea.check() && ra.has(Msg.CHECK_OK_LEFTOVERS_KEPT) && !ra.has(Msg.CHECK_OK_LEFTOVERS) && ra.argsOf(Msg.CHECK_OK_LEFTOVERS_KEPT).endsWith("|1869"), "stable: " + ra);
            check(ea.download() && ea.verify() && ra.has(Msg.HANDOVER_NO_LEFTOVERS) && !ra.has(Msg.HANDOVER_NO) && ea.handover() == 0 && ea.trialOnly()
                    && ea.closed() == Engine.Closed.LEFTOVERS && ea.prepare() && ea.start(), "stable trial: " + ra);
            FakeProjector b = projector("cowbe", "G0082");
            b.mapped("system_a-cow", 7, 1730048);
            Rec rb = new Rec();
            Engine eb = engine(b, rb);
            eb.setChannel(ReleaseChannel.BETA);
            check(eb.check() && rb.has(Msg.CHECK_OK_LEFTOVERS) && !rb.has(Msg.CHECK_OK_LEFTOVERS_KEPT), "beta: " + rb);
            check(eb.download() && eb.verify() && rb.has(Msg.HANDOVER_YES) && eb.handover() == 1 && !eb.trialOnly(), "beta install open: " + rb);
            FakeProjector c = projector("cownone", "G0082");
            Rec rc = new Rec();
            Engine ec = engine(c, rc);
            check(ec.check() && rc.has(Msg.CHECK_OK) && ec.download() && ec.verify() && ec.handover() == 1, "stable without leftovers: install open " + rc);
            FakeProjector d = projector("cowmark", "G0082");
            d.mapped("system_a-cow", 7, 1730048);
            Bytes.writeFile(new File(d.root, "metadata/ota/rollback-indicator"), new byte[0]);
            Rec rd = new Rec();
            check(!engine(d, rd).check() && rd.last() == Msg.LEFTOVERS_STICK && rd.argsOf(Msg.LEFTOVERS_STICK).equals("845"), "unusual: " + rd);
            FakeProjector f = projector("cowmerge", "G0082");
            f.mapped("system_a-cow", 7, 1730048);
            Bytes.writeFile(new File(f.root, "metadata/ota/state"), new byte[] {0x08, 0x03});
            Rec rf = new Rec();
            check(!engine(f, rf).check() && rf.last() == Msg.OTA_PENDING, "merging: " + rf);
        });
        test("flow Z9X on stock 6.15.19: the trial starts, the install stays closed (the catalog's stock line)", () -> {
            resetServer();
            publish(Z9X(), IMG_HANDOVER, ver("1.0.10"));
            FakeProjector fp = projector("z19", "G0082");
            fp.props.put("ro.vendor.build.version.incremental", "v6.15.19");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll() && r.has(Msg.HANDOVER_NO_STOCK) && !r.has(Msg.HANDOVER_NO) && e.closed() == Engine.Closed.STOCK && e.trialOnly() && e.start(), "6.15.19: " + r);
        });
        // ---- a trial that cannot install itself names why: the X50 Ultra Max on stock 1.3.38 after an XGIMI update was told
        // "not open on this model" although the model and the firmware are open (its builds do not clear the update's leftovers)
        test("trial only names its cause: leftovers this build does not clear, a stock version not open, a build without installer", () -> {
            resetServer();
            Pub open = ver("1.0.10");
            open.install = true;
            publish(Z9X(), IMG_HANDOVER, open);
            FakeProjector a = projector("whycow", "G0082");
            a.mapped("system_a-cow", 7, 1730048);
            a.mapped("vendor_a-cow", 8, 2097152);
            Rec ra = new Rec();
            Engine ea = engine(a, ra);
            check(ea.prepareAll() && ea.trialOnly() && ea.closed() == Engine.Closed.LEFTOVERS && ra.has(Msg.CHECK_OK_LEFTOVERS_KEPT)
                    && ra.has(Msg.HANDOVER_NO_LEFTOVERS) && !ra.has(Msg.HANDOVER_NO) && "1.0.10|1869".equals(ra.argsOf(Msg.HANDOVER_NO_LEFTOVERS))
                    && ea.trialOnlyMsg() == Msg.TRIAL_ONLY_LEFTOVERS && ea.trialOnlyArgs().length == 2 && "1869".equals(ea.trialOnlyArgs()[1]),
                    "leftovers: " + ra + " closed=" + ea.closed());
            FakeProjector b = projector("whynone", "G0082");
            Rec rb = new Rec();
            Engine eb = engine(b, rb);
            check(eb.prepareAll() && !eb.trialOnly() && eb.closed() == null && rb.has(Msg.HANDOVER_YES) && !rb.has(Msg.HANDOVER_NO_LEFTOVERS),
                    "no leftovers, open: " + rb);
            FakeProjector c = projector("why19", "G0082");
            c.props.put("ro.vendor.build.version.incremental", "v6.15.19");
            Rec rc = new Rec();
            Engine ec = engine(c, rc);
            boolean prepared = ec.prepareAll();
            String[] sa = rc.argsOf(Msg.HANDOVER_NO_STOCK).split("\\|");
            check(prepared && ec.trialOnly() && ec.closed() == Engine.Closed.STOCK && ec.trialOnlyMsg() == Msg.TRIAL_ONLY_STOCK
                    && sa.length == 3 && "1.0.10".equals(sa[0]) && "v6.15.19".equals(sa[1]) && sa[2].contains("v6.15.58") && !sa[2].contains("v6.15.19")
                    && "v6.15.19".equals(ec.trialOnlyArgs()[1]) && ec.trialOnlyArgs()[2].equals(sa[2]), "stock not open: " + rc + " args=" + rc.argsOf(Msg.HANDOVER_NO_STOCK) + " only=" + String.join("|", ec.trialOnlyArgs()) + " closed=" + ec.closed());
            resetServer();
            Pub plain = ver("1.0.10");
            plain.install = false;
            publish(Z9X(), IMG_PLAIN, plain);
            FakeProjector d = projector("whyplain", "G0082");
            d.mapped("system_a-cow", 7, 1730048);
            Rec rd = new Rec();
            Engine ed = engine(d, rd);
            check(ed.prepareAll() && ed.trialOnly() && ed.closed() == Engine.Closed.BUILD && rd.has(Msg.HANDOVER_NO)
                    && ed.trialOnlyMsg() == Msg.TRIAL_ONLY && ed.trialOnlyArgs().length == 1, "build without installer: " + rd);
            // no stock version of the model opens the install: the model cause (said as closed on the model, never as a
            // firmware with an empty list of open ones)
            resetServer();
            publish(Z9X(), IMG_HANDOVER, open);
            for (Object st : (List<Object>) ixEntry(CAT, "G0082").get("stock")) ((Map<String, Object>) st).put("install", Boolean.FALSE);
            publishCatalog();
            FakeProjector f = projector("whymodel", "G0082");
            Rec rf = new Rec();
            Engine ef = engine(f, rf);
            check(ef.prepareAll() && ef.trialOnly() && ef.closed() == Engine.Closed.MODEL && rf.has(Msg.HANDOVER_NO) && !rf.has(Msg.HANDOVER_NO_STOCK)
                    && ef.trialOnlyMsg() == Msg.TRIAL_ONLY && ef.trialOnlyArgs().length == 1, "model not open: " + rf + " closed=" + ef.closed());
        });
        // ---- RS30: its release ships the trial image itself (system_dsu.img, with its own AVB footer)
        test("flow RS30 (G0155): system_dsu.img with its own footer: check, download, verify, prepare, start; avbtool accepts the stream; install closed", () -> {
            resetServer();
            publish(RS30(), IMG_FOOTER, ver("1.0.10-beta1"));
            FakeProjector fp = projector("rs30", "G0155");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll(), "prepareAll: " + r);
            check("system_dsu.img".equals(e.imageName) && e.imageUrl.endsWith("/rs30-1.0.10-beta1/system_dsu.img") && r.has(Msg.HANDOVER_NO) && e.trialOnly(), "rs30 " + e.imageUrl + " " + r.msgs);
            long tail = e.tailFile().length(), total = IMG_FOOTER.length() + tail;
            check(e.start(), "start: " + r);
            check(fp.calls().contains("gsi_tool install --gsi-size " + total + " --userdata-size 8589934592 --no-reboot"), "install " + fp.calls());
            check(fp.gsiImage().length() == total && new File(fp.root, "metadata/gsi/dsu/one_shot_boot").exists(), "stream " + fp.gsiImage().length());
            avbVerify(fp.gsiImage());
        });
        test("probe: a stock product of another model (cross-flash) and a missing model config folder: refused at the probe", () -> {
            resetServer();
            publish(HB().asBeta(), IMG_PLAIN, beta8());
            FakeProjector a = projector("cross", "G0148");
            a.props.put("ro.vendor.xgimi.product.name", "Product_dapengse");
            Rec ra = new Rec();
            check(!engine(a, ra).check() && ra.last() == Msg.PRODUCT_MISMATCH && ra.argsOf(Msg.PRODUCT_MISMATCH).equals("G0148|Product_dapengse|Product_dapengfhm"), "cross: " + ra.msgs);
            FakeProjector b = projector("nocfg", "G0148");
            rm(new File(b.root, "mnt/vendor/xgimiconfig/G0148"));
            Rec rb = new Rec();
            check(!engine(b, rb).check() && rb.last() == Msg.MODEL_CONFIG_MISSING, "config: " + rb.msgs);
            FakeProjector c = projector("g148", "G0148");
            Rec rc = new Rec();
            Engine ec = engine(c, rc);
            check(ec.prepareAll() && !ec.trialOnly() && ec.start(), "G0148 on 6.17.12: " + rc);
            for (FakeProjector f : new FakeProjector[] { a, b }) check(!f.calls().contains("gsi_tool install"), "installed");
        });
        test("flow: truncated download resumes with Range and verifies", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            String name = "lumen-os-hb-1.0.9-nogms-system.img";
            faults("{\"truncate\": {\"" + name + "\": {\"after\": 1500000, \"times\": 2}}}");
            FakeProjector fp = projector("trunc", "G0130");
            Rec r = new Rec();
            check(engine(fp, r).prepareAll(), "prepareAll: " + r);
            int ranged = 0;
            for (String q : requests()) if (q.contains("/cdn/") && q.contains(name) && q.contains("bytes=") && !q.endsWith("bytes=0-0")) ranged++;
            check(ranged >= 2, "no resumed range requests: " + requests());
        });
        test("flow: the image comes over several connections at once through a per-connection limit, with its speed", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            String name = "lumen-os-hb-1.0.9-nogms-system.img";
            int rate = 600_000;
            String throttle = "{\"throttle\": {\"" + name + "\": " + rate + "}";
            // every answer keeps back its last 64 KB until the engine has shown a speed: the download cannot end before
            // the speed tick, however late a busy host runs it (CI once: "no speed for the time left"); the connection
            // count is the fake server's own, and no wall-clock budget is judged
            faults(throttle + ", \"hold_end\": {\"" + name + "\": 65536}}");
            Engine.Config c = cfg();
            c.download = new ParallelDownload.Tuning(4, 4, 64 << 10, 300, 200, 3000);
            Rec r = new Rec();
            boolean[] released = { false };
            r.onBytes = d -> {
                if (r.speeds == 0 || released[0]) return;
                released[0] = true;
                try {
                    faults(throttle + "}");
                } catch (IOException x) {
                    throw new java.io.UncheckedIOException(x);
                }
            };
            Engine e = new Engine(projector("parallel", "G0130"), c, r);
            check(e.check(), "check: " + r);
            new File(GH, "_max_active").delete();
            check(e.download(), "download: " + r);
            File mx = new File(GH, "_max_active");
            int most = mx.isFile() ? Integer.parseInt(Bytes.utf8(Files.readAllBytes(mx.toPath())).trim()) : 0;
            check(most >= 3, "connections at once: " + most);
            check(r.speeds > 0, "no speed for the time left");
            check(e.verify(), "verify: " + r);
        });
        test("flow: Pause keeps every range, a failed try keeps them, Continue asks only for the missing bytes", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            String name = "lumen-os-hb-1.0.9-nogms-system.img";
            long size = IMG_PLAIN.length();
            // every answer keeps back its last 64 KB until the pause: no range can finish before it, however late the
            // pause comes on a busy host (CI once finished the whole image first: "partial not kept")
            faults("{\"throttle\": {\"" + name + "\": 500000}, \"hold_end\": {\"" + name + "\": 65536}}");
            FakeProjector fp = projector("trunc2", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            r.onBytes = d -> { if (d > size / 3) e.stop(); };
            check(!e.prepareAll() && r.last() == Msg.STOPPED, "not paused: " + r.msgs);
            File img = e.imageFile();
            long kept = ParallelDownload.have(img, size);
            check(!img.exists() && ParallelDownload.part(img).isFile() && kept > 0 && kept < size, "partial not kept: " + kept);
            List<long[]> missing = savedMissing(img);
            check(missing.size() >= 2, "one range only: " + missing.size());
            // every connection gets the head of its range and nothing more: no data, the try fails, the ranges stay
            faults("{\"truncate\": {\"" + name + "\": {\"after\": 0, \"times\": 1000}}}");
            Engine.Config once = cfg();
            once.retries = 0;
            Rec r2 = new Rec();
            Engine e2 = new Engine(fp, once, r2);
            check(e2.check() && e2.needDownload == size - kept, "the space plan ignores the bytes on disk: " + e2.needDownload + " of " + size);
            check(!e2.download() && r2.last() == Msg.DOWNLOAD_INTERRUPTED, "not interrupted: " + r2.msgs);
            check(ParallelDownload.have(img, size) == kept && ParallelDownload.part(img).isFile(), "the failed try lost bytes: " + ParallelDownload.have(img, size));
            faults("{}");
            resetRequests();
            Rec r3 = new Rec();
            check(engine(fp, r3).prepareAll(), "continue: " + r3);
            List<Long> asked = rangeStarts(name);
            for (long a : asked) {
                boolean in = false;
                for (long[] m : missing) in |= a >= m[0] && a < m[1];
                check(in, "asked again for bytes it had, from " + a);
            }
            for (long[] m : missing) check(asked.contains(m[0]), "the range at " + m[0] + " was not continued: " + asked);
        });
        test("flow: a server that ignores Range restarts the file from 0", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            String name = "lumen-os-hb-1.0.9-nogms-system.img";
            faults("{\"truncate\": {\"" + name + "\": {\"after\": 1200000, \"times\": 1}}, \"ignore_range\": [\"" + name + "\"]}");
            Rec r = new Rec();
            check(engine(projector("norange", "G0130"), r).prepareAll(), "prepareAll: " + r);
        });
        test("flow: corrupted image is refused (sha256), deleted, and downloaded again next time", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            File served = new File(GH, "z9x-hb-1.0.9" + "/" + "lumen-os-hb-1.0.9-nogms-system.img");
            try (RandomAccessFile f = new RandomAccessFile(served, "rw")) { f.seek(4096 * 10 + 5); int b = f.read(); f.seek(4096 * 10 + 5); f.write(b ^ 1); }
            FakeProjector fp = projector("corrupt", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(!e.prepareAll() && r.last() == Msg.SHA_MISMATCH, "sha: " + r.msgs);
            check(!e.imageFile().exists() && e.state("image.verified").isEmpty(), "bad file kept");
            check(!e.start() && !fp.calls().contains("gsi_tool install"), "started with a bad image");
            Files.copy(IMG_PLAIN.toPath(), served.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Rec r2 = new Rec();
            check(engine(fp, r2).prepareAll(), "after fix: " + r2);
        });
        test("flow: low space on /data (root view) and for the app: refused before the download", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("lowroot", "G0130");
            fp.dfKib(9L << 20);   // 9 GiB: < 8 GiB userdata + 3.3 GiB super + image
            Rec r = new Rec();
            check(!engine(fp, r).prepareAll() && r.last() == Msg.NO_SPACE, "root space: " + r.msgs);
            check(!imageRequested(), "image requested");
            FakeProjector fq = projector("lowapp", "G0130");
            fq.appFree = 2L << 30;
            Rec r2 = new Rec();
            check(!engine(fq, r2).prepareAll() && r2.last() == Msg.NO_SPACE, "app space: " + r2.msgs);
            String need = r2.argsOf(Msg.NO_SPACE).split("\\|")[0];
            check(Double.parseDouble(need) > 11.0 && Double.parseDouble(need) < 13.0, "need " + need + " GB (8 userdata + 3.2 super + image + margin)");
            check(!imageRequested(), "image requested");
        });
        test("flow: space shrinks between check and start: the root side refuses, nothing armed", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("shrink", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll(), "prepareAll: " + r);
            fp.dfKib(1L << 20);
            check(!e.start() && r.argsOf(Msg.START_FAILED).equals("no_space"), "start: " + r.msgs);
            check(!fp.calls().contains("gsi_tool install"), "installed without space");
        });
        test("flow: service mode does not answer -> refused, no network", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("noroot", "G0130");
            fp.rootAvailable = false;
            Rec r = new Rec();
            check(!engine(fp, r).prepareAll() && r.last() == Msg.ROOT_UNAVAILABLE && onlyCatalogRequested(), "noroot: " + r.msgs);
        });
        test("stock update: StockUpdate judges like the trial (state file, markers, COW names, snapshot devices)", () -> {
            check(StockUpdate.judge("0", "", "", "", "", "_b").verdict == StockVerdict.NONE, "nothing");
            check(StockUpdate.judge("1", "", "", "", "", "_b").verdict == StockVerdict.PENDING, "snapshot-boot");
            for (int st : new int[] {2, 3, 4, 6})
                check(StockUpdate.judge("0", "080" + st, "", "", "", "_b").verdict == StockVerdict.PENDING, "state " + st);
            // merge-completed: finished (libsnapshot's next update acknowledges it), its leftovers cleared like none
            check(StockUpdate.judge("0", "0805", "", "", "", "_b").verdict == StockVerdict.NONE, "merge-completed alone");
            check(StockUpdate.judge("0", "0805", "", "system_b-cow:8,", "", "_b").verdict == StockVerdict.LEFTOVERS, "merge-completed with leftovers");
            check(StockUpdate.judge("1", "0805", "", "system_b-cow:8,", "", "_b").verdict == StockVerdict.PENDING, "merge-completed with snapshot-boot");
            check(StockUpdate.judge("0", "", "", "system_b-cow:1024,", "system_b-base,", "_b").verdict == StockVerdict.PENDING, "snapshot device");
            StockUpdate.Result ok = StockUpdate.judge("0", "", "", "system_b-cow:865024,vendor_b-cow:1048576,", "", "_b");
            check(ok.verdict == StockVerdict.LEFTOVERS && ok.cowKib == 1913600 && ok.names.equals("system_b-cow, vendor_b-cow"), "leftovers " + ok.names);
            for (String none : new String[] {"", "6e6f6e65", "4201610801"})   // empty, the word none, a fingerprint + None
                check(StockUpdate.judge("0", none.equals("4201610801") ? "42016108" + "00" : none, "", "system_b-cow:8,", "", "_b").verdict
                        == StockVerdict.LEFTOVERS, "state none as " + none);
            String[][] unsure = {{"0801", ""}, {"0807", ""}, {"ff", ""}, {"", "rollback-indicator,"}, {"", "allow-forward-merge,"},
                    {"", "old-partition-metadata,"}, {"", "snapshot-boot-without-slot-switch,"}};
            for (String[] u : unsure)
                check(StockUpdate.judge("0", u[0], u[1], "system_b-cow:8,", "", "_b").verdict == StockVerdict.LEFTOVERS_UNSURE, "unsure " + Arrays.toString(u));
            check(StockUpdate.judge("0", "", "", "system_a-cow:8,", "", "_b").verdict == StockVerdict.LEFTOVERS_UNSURE, "other slot");
            check(StockUpdate.judge("0", "", "", "system_b-cow:8,", "", "").verdict == StockVerdict.LEFTOVERS_UNSURE, "no slot");
            check(StockUpdate.judge("0", "", "", "system_b-cow:x,", "", "_b").verdict == StockVerdict.LEFTOVERS_UNSURE, "bad size");
        });
        test("script: probe reports the state file, markers, mapped COW and snapshot devices; read only", () -> {
            FakeProjector fp = projector("probecow", "G0082");
            fp.mapped("system_a-cow", 7, 1730048);
            fp.mapped("vendor_a-cow", 8, 2097152);
            fp.mapped("system_a", 3, 1850200);
            Bytes.writeFile(new File(fp.root, "metadata/ota/state"), new byte[] {0x08, 0x00});
            Bytes.writeFile(new File(fp.root, "metadata/ota/allow-forward-merge"), new byte[0]);
            Root.Result r = script(fp, new Root.Job("probe", Root.newNonce()));
            check(r.done, "probe " + r.kv);
            check("0800".equals(r.kv("ota_state")) && "allow-forward-merge,".equals(r.kv("ota_markers")), "state/markers " + r.kv);
            check("system_a-cow:865024,vendor_a-cow:1048576,".equals(r.kv("cow_parts")) && "".equals(r.kv("snap_devs")), "cow " + r.kv);
            fp.mapped("vendor_a-base", 9, 8);
            r = script(fp, new Root.Job("probe", Root.newNonce()));
            check("vendor_a-base,".equals(r.kv("snap_devs")), "snap " + r.kv);
            check(!fp.calls().contains("gsi_tool install"), "wrote");
        });
        test("flow: no gsi_tool / pending XGIMI update / another DSU installed", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector a = projector("nogsi", "G0130");
            new File(a.bin, "gsi_tool").delete();
            Rec ra = new Rec();
            check(!engine(a, ra).check() && ra.last() == Msg.NO_TRIAL_TOOL, "no gsi_tool: " + ra.msgs);
            FakeProjector b = projector("ota", "G0130");
            Bytes.writeFile(new File(b.root, "metadata/ota/snapshot-boot"), new byte[0]);
            Rec rb = new Rec();
            check(!engine(b, rb).check() && rb.last() == Msg.OTA_PENDING, "ota: " + rb.msgs);
            FakeProjector c = projector("other", "G0130");
            Bytes.writeFile(new File(c.root, "metadata/gsi/dsu/install_status"), Bytes.utf8("ok"));
            Rec rc = new Rec();
            Engine ec = engine(c, rc);
            check(!ec.check() && rc.last() == Msg.TRIAL_INSTALLED_OTHER && ec.trial == TrialState.OTHER, "other trial: " + rc.msgs);
            check(!ec.enableAgain(), "armed another trial system");
            check(ec.removeTrial() && !new File(c.root, "metadata/gsi/dsu/install_status").exists(), "remove other");
            check(onlyCatalogRequested(), "release read: " + requests());
        });
        test("flow: gsi_tool install fails -> wiped, nothing armed, download kept for a retry", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("gsifail", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll(), "prepareAll: " + r);
            fp.flag("fail_install", true);
            check(!e.start() && "gsi_install: rc 1, injected install failure".equals(r.argsOf(Msg.START_FAILED)), "start: " + r.msgs);
            check(fp.calls().contains("gsi_tool wipe") && !new File(fp.root, "metadata/gsi/dsu/one_shot_boot").exists(), "not wiped: " + fp.calls());
            check(e.imageFile().exists() && e.tailFile().exists(), "download lost");
            fp.flag("fail_install", false);
            check(e.start(), "retry: " + r.msgs);
        });
        test("flow: enable leaves no one-shot flag -> wiped, refused", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("noflag", "G0130");
            fp.flag("enable_no_flag", true);
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll(), "prepareAll");
            check(!e.start() && "one_shot_missing".equals(r.argsOf(Msg.START_FAILED)), "start: " + r.msgs);
            check(fp.calls().contains("gsi_tool wipe") && !fp.gsiImage().exists(), "not wiped");
        });
        test("flow: image changed after verification -> the root side refuses (sha256)", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("tamper", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll(), "prepareAll");
            long mt = e.imageFile().lastModified();   // same size and time (FAT keeps 2 s): only the root side can see it
            try (RandomAccessFile f = new RandomAccessFile(e.imageFile(), "rw")) { f.seek(8192); f.write(0x55); }
            check(e.imageFile().setLastModified(mt), "setLastModified");
            check(!e.start() && "sha".equals(r.argsOf(Msg.START_FAILED)), "start: " + r.msgs);
            check(!fp.calls().contains("gsi_tool install"), "installed a changed image");
        });
        networkOnlyTests();
        test("flow: plain http is refused outside the tests", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("https", "G0130");
            Engine.Config c = cfg();
            c.allowLocalHttp = false;
            Rec r = new Rec();
            check(!new Engine(fp, c, r).check() && r.last() == Msg.NET_FAILED && r.argsOf(Msg.NET_FAILED).contains("not https"), "http: " + r.msgs);
            check(requests().isEmpty(), "network used");
        });
        test("flow: a new release replaces an old partial download", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            String name = "lumen-os-hb-1.0.9-nogms-system.img";
            faults("{\"throttle\": {\"" + name + "\": 500000}, \"hold_end\": {\"" + name + "\": 65536}}");   // paused before the end
            FakeProjector fp = projector("newrel", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            r.onBytes = d -> { if (d > 0) e.stop(); };
            check(!e.prepareAll(), "should be paused");
            File part = ParallelDownload.part(e.imageFile());
            check(part.isFile(), "no partial download");
            resetServer();
            Pub p = new Pub();
            p.version = "1.0.10";
            p.install = true;
            publish(HB(), IMG_HANDOVER, p);
            Rec r2 = new Rec();
            Engine e2 = engine(fp, r2);
            check(e2.check() && !part.exists() && !ParallelDownload.state(e2.imageFile()).exists(), "old partial kept: " + r2);
            check(e2.download() && e2.verify() && e2.prepare() && "1.0.10".equals(e2.version) && r2.has(Msg.HANDOVER_YES), "new release: " + r2);
        });
    }

    // =========================================================================================== network only (1.0.9)
    static void networkOnlyTests() throws Exception {
        test("network only: no source choice, no stick, folder or computer texts, no storage permission, no stick paths in the root script", () -> {
            String en = Bytes.utf8(Files.readAllBytes(new File(APP, "res/values/strings.xml").toPath()));
            String ru = Bytes.utf8(Files.readAllBytes(new File(APP, "res/values-ru/strings.xml").toPath()));
            for (String n : new String[] { "opt_source_net", "opt_source_stick", "confirm_stick", "msg_stick_not_found", "msg_stick_found",
                    "msg_from_stick", "msg_computer_only" }) {
                check(!en.contains("name=\"" + n + "\"") && !ru.contains("name=\"" + n + "\""), "string " + n);
            }
            check(!en.toLowerCase().contains("computer") && !en.contains("LumenOS folder") && !en.contains("adb"), "en: a computer, folder or adb text");
            check(!ru.contains("компьютер") && !Pattern.compile("пап\\w* LumenOS").matcher(ru).find(), "ru: a computer or folder text");
            String man = Bytes.utf8(Files.readAllBytes(new File(APP, "AndroidManifest.xml").toPath()));
            check(!man.contains("READ_EXTERNAL_STORAGE") && !man.contains("requestLegacyExternalStorage"), "storage permission");
            check(!new File(APP, "src/org/lumen/installer/core/ImageSource.java").exists(), "the image source class");
            String a = Bytes.utf8(Files.readAllBytes(new File(APP, "src/org/lumen/installer/MainActivity.java").toPath()));
            check(!a.contains("opt_source") && !a.contains("READ_EXTERNAL_STORAGE"), "the source choice on the screen");
            String sh = Bytes.utf8(Files.readAllBytes(new File(APP, "assets/lumen_installer.sh").toPath()));
            check(!sh.contains("dev_path") && !sh.contains("img_readable") && !sh.contains("media_rw"), "stick paths in the root script");
        });
        test("network only: the image always downloads into the app's folder on /data", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("netdl", "G0130");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.prepareAll() && r.has(Msg.RELEASE_FOUND), "chain: " + r.msgs);
            check(e.imageFile().equals(new File(fp.files, "image.img")) && e.imageFile().length() == IMG_PLAIN.length(), "image at " + e.imageFile());
        });
        test("network only: a stick record of 1.0.8 is forgotten on load, its file stays, the next check downloads", () -> {
            resetServer();
            publish(HB(), IMG_PLAIN, new Pub());
            FakeProjector fp = projector("oldstick", "G0130");
            File old = new File(fp.root.getParentFile(), "stick_old_" + fp.root.getName() + "/LumenOS/lumen-os-hb-1.0.10-beta8-nogms-system.img");
            writeTree(old, "a stick file");
            long oldLen = old.length();
            String sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
            writeTree(new File(fp.files, "state.properties"), "source=stick\nimage.from=stick\nimage.path=" + old.getAbsolutePath()
                    + "\nimage.sha=" + sha + "\nimage.verified=" + sha + "\nimage.size=" + oldLen + "\nversion=1.0.10-beta8\nmodel=G0130\nchannel=stable\n");
            Rec r = new Rec();
            Engine e = engine(fp, r);
            check(e.state("image.from").isEmpty() && e.state("image.path").isEmpty() && e.state("image.verified").isEmpty()
                    && e.state("source").isEmpty(), "the stick record is still there");
            check("stable".equals(e.state("channel")), "other choices are kept: " + e.state("channel"));
            check(e.imageFile().equals(new File(fp.files, "image.img")), "image at " + e.imageFile());
            check(e.prepareAll() && r.has(Msg.RELEASE_FOUND), "chain: " + r.msgs);
            check(old.isFile() && old.length() == oldLen, "the stick file was touched");
        });
    }

    // =========================================================================================== real image
    /** LI_REAL_IMAGE=<the release's image> [LI_REAL_MODEL=G0155] [LI_REAL_CHANNEL=beta|stable]: the real image of that
     *  build through the whole chain with the catalog's certificates and the SHA256SUMS and SHA256SUMS.sig of its release
     *  (in the folder of the image, or LI_REAL_SUMS=<folder>), served by the fake GitHub; prepare, start on a fake projector, avbtool verifies the stream. */
    static void realImageTest(File img, String model, ReleaseChannel ch) throws Exception {
        test("real image " + img.getName() + " for " + model + " " + ch + ": the catalog's signed SHA256SUMS and certificates, verify, prepare, start, footer accepted", () -> {
            resetServer();
            Map<String, Object> real = ixMap(CAT_REAL.replace("https://github.com/", "http://127.0.0.1:" + PORT + "/"));
            Map<String, Object> b = ixBuild(real, model, ch);
            String[] tn = tagName((String) b.get("image"));
            File rel = new File(GH, tn[0]);
            rel.mkdirs();
            File fx = System.getenv("LI_REAL_SUMS") == null ? img.getAbsoluteFile().getParentFile() : new File(System.getenv("LI_REAL_SUMS"));
            Files.copy(new File(fx, "SHA256SUMS").toPath(), new File(rel, "SHA256SUMS").toPath());
            Files.copy(new File(fx, "SHA256SUMS.sig").toPath(), new File(rel, "SHA256SUMS.sig").toPath());
            Files.createSymbolicLink(new File(rel, tn[1]).toPath(), img.toPath());
            publishCatalog(toJson(real), IDX);
            FakeProjector fp = projector("real", model);
            seed(fp, toJson(real));
            Engine.Config c = cfg();
            c.avbKey = null;
            c.avbSalt = null;
            Rec r = new Rec();
            Engine e = new Engine(fp, c, r);
            e.setChannel(ch);
            check(e.check() && e.download() && e.verify() && e.prepare(), "chain: " + r);
            long tail = e.tailFile().length();
            check(e.start(), "start: " + r);
            System.out.println("     " + model + ": Lumen OS " + e.version + ", " + e.imageName + " " + e.imageSize + " B, tail " + tail + " B, trial only " + e.trialOnly());
            avbVerify(fp.gsiImage());
            rm(fp.files);
            fp.gsiImage().delete();
        });
    }

    /** a text file, its folders made first */
    static void writeTree(File f, String text) throws IOException {
        f.getParentFile().mkdirs();
        Bytes.writeFile(f, Bytes.utf8(text));
    }

    /** A local part server that answers as the report server of lumen-os (tools/stats/server/lumen_reports.py) does (parts in any order, the state query, 201
     *  with the code at the end and again for a later part). limited: every part but the first answers 429 (the
     *  first is kept whatever order the lanes send in); refuse: every part answers 415. */
    static final class PartSrv {
        final com.sun.net.httpserver.HttpServer srv;
        final Map<String, String> heads = new java.util.concurrent.ConcurrentHashMap<>();
        final List<long[]> offs = java.util.Collections.synchronizedList(new ArrayList<>());   // {call, offset}
        byte[] data;
        java.util.TreeMap<Long, Long> ranges;
        String upload, done;
        volatile int parts;
        /** every request that reached the server (the state queries too), and a hook run at each one before it is answered */
        final java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        volatile Runnable onRequest;
        volatile boolean limited;
        volatile boolean refuse;
        final java.util.Set<String> ids = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

        PartSrv() throws IOException {
            srv = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            srv.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(8));
            srv.createContext("/lumen/v1/report/part", ex -> {
                com.sun.net.httpserver.Headers h = ex.getRequestHeaders();
                byte[] body = ex.getRequestBody().readAllBytes();
                asked.incrementAndGet();
                Runnable hook = onRequest;
                if (hook != null) hook.run();
                boolean query = "1".equals(h.getFirst("X-Lumen-Query"));
                int code;
                String ans;
                synchronized (this) {
                    for (String k : new String[] { "X-Lumen-Kind", "X-Lumen-Model", "X-Lumen-Serial", "X-Lumen-Unit", "X-Lumen-Version" }) if (h.getFirst(k) != null) heads.put(k, h.getFirst(k));
                    String up = h.getFirst("X-Lumen-Upload");
                    long off = Long.parseLong(h.getFirst("X-Lumen-Offset")), total = Long.parseLong(h.getFirst("X-Lumen-Total"));
                    if (!query) { parts++; offs.add(new long[] { parts, off }); }
                    if (refuse && !query) { code = 415; ans = "{\"error\":\"not a zip\"}"; }
                    else if (!query && limited && off != 0) { code = 429; ans = "{\"error\":\"too many reports\"}"; }
                    else if (up.equals(done)) { code = 200; ans = "{\"code\":\"LR-DUMP01\"}"; }
                    else if (query && !up.equals(upload)) { code = 404; ans = "{\"error\":\"no upload\"}"; }
                    else {
                        if (!up.equals(upload)) { upload = up; ids.add(up); data = new byte[(int) total]; ranges = new java.util.TreeMap<>(); }
                        if (!query) {
                            System.arraycopy(body, 0, data, (int) off, body.length);
                            long a = off, b = off + body.length;
                            Map.Entry<Long, Long> lo = ranges.floorEntry(a);
                            if (lo != null && lo.getValue() >= a) { a = lo.getKey(); b = Math.max(b, lo.getValue()); ranges.remove(lo.getKey()); }
                            for (Map.Entry<Long, Long> en; (en = ranges.ceilingEntry(a)) != null && en.getKey() <= b; ) { b = Math.max(b, en.getValue()); ranges.remove(en.getKey()); }
                            ranges.put(a, b);
                        }
                        long have = ranges.containsKey(0L) ? ranges.get(0L) : 0;
                        if (have == total) { done = up; code = 201; ans = "{\"code\":\"LR-DUMP01\"}"; }
                        else { code = 202; ans = "{\"have\":" + have + "}"; }
                    }
                }
                byte[] b = Bytes.utf8(ans);
                ex.sendResponseHeaders(code, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
            srv.start();
        }

        String url() { return "http://127.0.0.1:" + srv.getAddress().getPort() + "/lumen/v1/report"; }

        synchronized long have() { return ranges == null || !ranges.containsKey(0L) ? 0 : ranges.get(0L); }

        int uploads() { return ids.size(); }

        long minOffsetAfter(int call) {
            long m = Long.MAX_VALUE;
            synchronized (offs) { for (long[] o : offs) if (o[0] > call) m = Math.min(m, o[1]); }
            return m;
        }

        /** the entries of the last zip */
        synchronized Map<String, byte[]> entries() throws IOException {
            Map<String, byte[]> z = new java.util.TreeMap<>();
            try (java.util.zip.ZipInputStream in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(data))) {
                for (java.util.zip.ZipEntry en; (en = in.getNextEntry()) != null; ) z.put(en.getName(), Bytes.read(in, 256 << 20));
            }
            return z;
        }

        void stop() { srv.stop(0); }
    }
}
