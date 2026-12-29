// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer.core;

import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The signed catalog of Lumen OS builds (catalog-v3.json + .sig), the only place that knows models. It is made
 * from the published releases (tools/devices/installer_catalog.py): a model is in it only when a build for it is
 * published. The app reads the projector's model code, finds its entry and follows it: name, board, stock versions,
 * the certificates that sign its releases, and its builds (newest stable, newest beta). No entry: no build yet.
 *
 * Signed (RSA PKCS#1 v1.5 SHA-256) with the list key, whose certificate is the only one in the app (assets/index/).
 * Its serial only grows: the app never takes a catalog older than one it has already verified.
 *
 *   {"schema": 1, "kind": "lumen-installer-catalog", "serial": N, "releases": URL, "guide": URL, "models": [ENTRY],
 *    "reports": [URL] (optional: the report addresses of the stock system info; the app takes only those under a
 *    Lumen domain, Engine.dumpUrls)}
 *   ENTRY {"model": "A0000", "name": "...", "board": "mt0000", "product": "Product_x" | null, "config_check": bool,
 *          "stock": [{"version": "v1.2.3", "install": bool}], "refused": [{"version": "v1.2.3", "message": TEXT}],
 *          "certs": [PEM], "builds": [BUILD]}                       TEXT = {"en": "...", "ru": "...", ...}
 *   BUILD {"version": "1.0.10-beta1", "channel": "stable|beta", "edition": "nogms|gms", "way": "trial|computer",
 *          "image": URL, "size": N, "sha256": HEX, "sums": URL of SHA256SUMS (+ .sig), "stock": ["v1.2.3"],
 *          "install": bool, "clears_leftovers": bool}               install = installs for good from the trial,
 *          clears_leftovers = its in-trial install clears what a finished XGIMI update left in the projector's memory
 *   ENTRY may carry "dlp_controller": NAME (1.0.14): the DLP controller a published fact of the model names (the card
 *   Firmware versions shows it, the unit cannot name its part); absent = only the maker the unit's config proves
 *   ENTRY may carry "app_updates": [APP] (1.0.6): an app of an installed Lumen OS that this app updates, for the Lumen OS
 *   versions it lists (their own update app refuses every install, so a newer Lumen OS cannot come over the internet)
 *   APP   {"package": "a.b", "version_code": N, "apk": URL, "size": N, "sha256": HEX, "signer": HEX of the signing
 *          certificate, "lumen": ["1.0.10-beta5"]}
 * catalog-v3.json (1.0.15): the app knows no model and no maker; each ENTRY says how to recognise its projector and how
 * to work with its stock system:
 *   "match": [{"all": [RULE...]}...]   the projector is this model when ALL rules of ANY set hold on its properties;
 *          RULE {"prop": P, "equals": V} or {"prop": P, "matches": REGEX}; every set names the model code in one
 *          equals rule (that property is checked again by the root script before it writes)
 *   "maker": NAME          the maker of the stock system, which the app's texts name
 *   "stock_prop": P        the property of the stock firmware version (absent: ro.vendor.build.version.incremental)
 *   "root": ROUTE          how the app runs its root script there: {"route": "service", "cmd_prop": P, "service": S,
 *          "trigger_prop": P}: a stock init service that runs the command in cmd_prop as root (started with ctl.start,
 *          else trigger_prop=1); {"route": "adb"}: the stock system's own debugging over the network, where it needs
 *          no key and may run as root (AdbShell). Absent: no root route, nothing is written.
 *   "start": {"route": "jump", "module": URL, "size": N, "sha256": HEX, "args": [WORD...], "kernels": [HEX...],
 *          "keep": [SERVICE...], "metadata": PARTITION}: the stock system cannot start a trial itself, so its kernel is started once more with
 *          a ramdisk that can (assets/lumen_jump.sh). Absent: the usual restart. An app that does not know the key finds
 *          no place for a trial on such a projector and writes nothing
 *   "product_prop": P      the property the row's "product" is checked against; "config_file": PATH the file a
 *          row with config_check must find (absent: neither check)
 *   "note": TEXT           shown with the model on the main screen (a first test build: what it cannot do yet)
 * and the catalog may carry "makers": [{"maker": NAME, "model_props": [P...], "stock_prop": P, "root": ROUTE}]: a
 * projector no row matches is named by its maker's model property ("not supported yet", and the stock system info gets
 * its root route). catalog-v3.json also takes model codes of a capital letter and 3 to 11 capitals or digits
 * and stock versions without the leading v (1.1.52.6): older apps never read that file.
 * Unknown keys are ignored; anything odd in a known key refuses the whole catalog.
 */
public final class Catalog {
    public static final String KIND = "lumen-installer-catalog";

    public static final class Bad extends Exception {
        public final Msg msg;
        public final String arg;
        Bad(Msg msg, String arg) { super(msg + (arg == null ? "" : ": " + arg)); this.msg = msg; this.arg = arg; }
    }

    /** One published build of a model. */
    public static final class Build {
        public final String version, edition, image, imageName, sha256, sums;
        public final ReleaseChannel channel;
        /** the app starts it as a trial; otherwise (way "computer") the app does not offer it at all */
        public final boolean trial;
        /** its image carries the installer that installs Lumen OS for good from the trial */
        public final boolean install;
        /** that installer clears what a finished XGIMI update left (older ones refuse to install over it) */
        public final boolean clearsLeftovers;
        public final long size;
        public final List<String> stock;

        Build(String version, ReleaseChannel channel, String edition, boolean trial, String image, long size, String sha256,
              String sums, List<String> stock, boolean install, boolean clearsLeftovers) {
            this.version = version; this.channel = channel; this.edition = edition; this.trial = trial; this.image = image;
            this.imageName = image.substring(image.lastIndexOf('/') + 1); this.size = size; this.sha256 = sha256;
            this.sums = sums; this.stock = stock; this.install = install; this.clearsLeftovers = clearsLeftovers;
        }
    }

    /** One stock firmware version of a model: the trial starts on it; install = the install from the trial is open. */
    public static final class Stock {
        public final String version;
        public final boolean install;
        Stock(String version, boolean install) { this.version = version; this.install = install; }
    }

    /** An app of an installed Lumen OS that this app updates on the Lumen OS versions it lists (the system installer
     *  takes it only over the installed app of the same signature). */
    public static final class AppUpdate {
        public final String pkg, apk, sha256, signer;
        public final long versionCode, size;
        public final List<String> lumen;

        AppUpdate(String pkg, long versionCode, String apk, long size, String sha256, String signer, List<String> lumen) {
            this.pkg = pkg; this.versionCode = versionCode; this.apk = apk; this.size = size; this.sha256 = sha256;
            this.signer = signer; this.lumen = lumen;
        }
    }

    public static final class Entry {
        public final String code, name, board;
        /** the stock ro.vendor.xgimi.product.name of this model (another one = a cross-flash), null = not checked */
        public final String product;
        /** the stock vendor must have /mnt/vendor/xgimiconfig/&lt;code&gt;/system.ini (root probe model_config) */
        public final boolean configCheck;
        public final List<Stock> stock;
        /** stock versions refused with their own text, by language */
        public final Map<String, Map<String, String>> refused;
        public final List<X509Certificate> certs;
        public final List<Build> builds;
        public final List<AppUpdate> apps;
        /** the DLP controller a published fact of this model names (TI DLPC8455), "" when the row names none */
        public final String dlpController;
        /** catalog-v3.json: the rule sets that recognise this model, the maker of its stock system ("" none), the
         *  property of its stock version, its root route (null: none), the properties and file of the product and
         *  config checks (null: no check), the row's note by language (empty: none) */
        public final List<RuleSet> match;
        public final String maker, stockProp, productProp, configFile;
        public final Route root;
        public final Map<String, String> note;
        /** null: a restart starts the trial */
        public final Start start;

        /** the rule set that holds on these properties, null: this model is not the projector */
        public RuleSet matching(Map<String, String> props) {
            for (RuleSet r : match) if (r.holds(props)) return r;
            return null;
        }

        Entry(String code, String name, String board, String product, boolean configCheck, List<Stock> stock,
              Map<String, Map<String, String>> refused, List<X509Certificate> certs, List<Build> builds, List<AppUpdate> apps) {
            this(code, name, board, product, configCheck, stock, refused, certs, builds, apps, "");
        }

        Entry(String code, String name, String board, String product, boolean configCheck, List<Stock> stock,
              Map<String, Map<String, String>> refused, List<X509Certificate> certs, List<Build> builds, List<AppUpdate> apps,
              String dlpController) {
            this(code, name, board, product, configCheck, stock, refused, certs, builds, apps, dlpController, Collections.emptyList(),
                    "", STOCK_PROP, null, null, null, Collections.emptyMap(), null);
        }

        Entry(String code, String name, String board, String product, boolean configCheck, List<Stock> stock,
              Map<String, Map<String, String>> refused, List<X509Certificate> certs, List<Build> builds, List<AppUpdate> apps,
              String dlpController, List<RuleSet> match, String maker, String stockProp, Route root, String productProp,
              String configFile, Map<String, String> note, Start start) {
            this.code = code; this.name = name; this.board = board; this.product = product; this.configCheck = configCheck;
            this.stock = stock; this.refused = refused; this.certs = certs; this.builds = builds; this.apps = apps;
            this.dlpController = dlpController; this.match = match; this.maker = maker; this.stockProp = stockProp;
            this.root = root; this.productProp = productProp; this.configFile = configFile; this.note = note; this.start = start;
        }

        /** the app update for this running Lumen OS version, null = none */
        public AppUpdate appUpdate(String lumen) {
            for (AppUpdate a : apps) if (a.lumen.contains(lumen)) return a;
            return null;
        }

        /** the trial build of this channel, null = none */
        public Build build(ReleaseChannel c) {
            for (Build b : builds) if (b.trial && b.channel == c) return b;
            return null;
        }

        /** at least one build the app can start as a trial */
        public boolean hasTrial() { return build(ReleaseChannel.STABLE) != null || build(ReleaseChannel.BETA) != null; }

        public Stock stock(String version) {
            for (Stock s : stock) if (s.version.equals(version)) return s;
            return null;
        }

        public List<String> stockVersions() {
            List<String> l = new ArrayList<>();
            for (Stock s : stock) l.add(s.version);
            return l;
        }
    }

    public final long serial;
    public final String releases, guide;
    public final List<Entry> models;
    public final List<Maker> makers;
    /** our report server's addresses for the stock system info, tried in order, the place of ro.lumen.report.url on
     *  the XGIMI system; empty: the app's default */
    public final List<String> reports;

    private Catalog(long serial, String releases, String guide, List<Entry> models, List<String> reports, List<Maker> makers) {
        this.serial = serial; this.releases = releases; this.guide = guide; this.models = models; this.reports = reports;
        this.makers = makers;
    }

    /** The entry of this model code, or null (no build for it yet). */
    public Entry find(String code) {
        if (code == null || code.isEmpty()) return null;
        for (Entry e : models) if (e.code.equals(code)) return e;
        return null;
    }

    /** The entry whose match rules hold on these properties (getprop of the projector), or null: not supported yet. */
    public Entry match(Map<String, String> props) {
        for (Entry e : models) if (e.matching(props) != null) return e;
        return null;
    }

    /** The maker whose model property the projector sets (a projector no entry matches), or null. */
    public Maker maker(Map<String, String> props) {
        for (Maker m : makers) if (!m.code(props).isEmpty()) return m;
        return null;
    }

    /** the property of the stock version when a row names none (Android's own) and the root routes this app knows */
    public static final String STOCK_PROP = "ro.vendor.build.version.incremental", ROUTE_SERVICE = "service", ROUTE_ADB = "adb";

    /** One match rule: a property equal to a value, or matching a regular expression. */
    public static final class Rule {
        public final String prop, equals;
        public final Pattern matches;
        Rule(String prop, String equals, Pattern matches) { this.prop = prop; this.equals = equals; this.matches = matches; }
        boolean holds(Map<String, String> props) {
            String v = Props.get(props, prop);
            return equals != null ? equals.equals(v) : !v.isEmpty() && matches.matcher(v).matches();
        }
    }

    /** Rules that all must hold; codeProp is the property of its rule that equals the model code. */
    public static final class RuleSet {
        public final List<Rule> all;
        public final String codeProp;
        RuleSet(List<Rule> all, String codeProp) { this.all = all; this.codeProp = codeProp; }
        boolean holds(Map<String, String> props) {
            for (Rule r : all) if (!r.holds(props)) return false;
            return true;
        }
    }

    /** How the app runs its root script on a stock system (see the class comment). */
    public static final class Route {
        public final String route, cmdProp, service, triggerProp;
        Route(String route, String cmdProp, String service, String triggerProp) {
            this.route = route; this.cmdProp = cmdProp; this.service = service; this.triggerProp = triggerProp;
        }
    }

    /** How a trial starts on a stock system that cannot start one by a restart (see the class comment). */
    public static final class Start {
        public final String module, sha256, args, kernels, keep, metadata;
        public final long size;
        Start(String module, long size, String sha256, String args, String kernels, String keep, String metadata) {
            this.module = module; this.size = size; this.sha256 = sha256; this.args = args; this.kernels = kernels; this.keep = keep; this.metadata = metadata;
        }
    }

    /** A maker of the "makers" list: its model properties, stock version property and root route. */
    public static final class Maker {
        public final String maker, stockProp;
        public final List<String> modelProps;
        public final Route root;
        Maker(String maker, List<String> modelProps, String stockProp, Route root) {
            this.maker = maker; this.modelProps = modelProps; this.stockProp = stockProp; this.root = root;
        }
        /** the model code the first of its model properties names, "" none */
        public String code(Map<String, String> props) {
            for (String p : modelProps) { String v = Props.get(props, p); if (!v.isEmpty()) return v; }
            return "";
        }
    }

    /** the text in this language, else English */
    public static String text(Map<String, String> t, String lang) {
        String v = lang == null ? null : t.get(lang);
        return v != null ? v : t.get("en");
    }

    /** a model code: a capital letter and 3 to 11 capitals or digits (1.0.3 took a G and four digits
     *  only, 1.0.4 to 1.0.14 any capital and four digits: catalog.json, catalog-v2.json, see Engine.CATALOG_NAME) */
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9]{3,11}");
    private static final Pattern BOARD = Pattern.compile("[a-z0-9_]{1,32}");
    /** a stock firmware version, with or without the v of XGIMI's (v1.2.64, 1.1.52.6) */
    private static final Pattern STOCK = Pattern.compile("[vV]?[0-9]{1,4}(\\.[0-9]{1,4}){1,4}");
    /** a system property name, a property value a rule compares, an init service name, a file path for the root script */
    private static final Pattern PROP = Pattern.compile("[a-z][a-z0-9_]*(\\.[a-z0-9_]+){1,8}");
    private static final Pattern VALUE = Pattern.compile("[A-Za-z0-9._:/+-]{1,91}");
    private static final Pattern SERVICE = Pattern.compile("[a-z0-9_.-]{1,40}");
    private static final Pattern FILE = Pattern.compile("/[A-Za-z0-9._/-]{1,200}");
    private static final Pattern NAME = Pattern.compile("[^\\p{Cntrl}<>]{1,80}");
    private static final Pattern WORD = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    /** a parameter of the kernel module and a name in by-name */
    private static final Pattern ARG = Pattern.compile("[a-z][a-z0-9_]{0,23}=[A-Za-z0-9]{1,24}"), PARTITION = Pattern.compile("[a-z][a-z0-9_]{1,31}");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern LANG = Pattern.compile("[a-z]{2}(-r[A-Z]{2})?");
    private static final Pattern PKG = Pattern.compile("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*){1,7}");
    static final long MAX_IMAGE = 4L << 30, MAX_APK = 64L << 20, MAX_MODULE = 4L << 20;

    /** Verify the signature with the app's list certificates, then read the catalog strictly. */
    public static Catalog parse(byte[] json, byte[] sig, List<X509Certificate> listCerts) throws Bad {
        return parse(json, sig, listCerts, false);
    }

    /** allowLocalHttp: the host tests' fake GitHub on http://127.0.0.1 (never in the app, as Http) */
    public static Catalog parse(byte[] json, byte[] sig, List<X509Certificate> listCerts, boolean allowLocalHttp) throws Bad {
        if (listCerts == null || listCerts.isEmpty() || !Release.verify(json, sig, listCerts)) throw new Bad(Msg.CATALOG_BAD_SIG, null);
        try {
            Map<String, Object> o = Json.obj(Json.parse(Bytes.utf8(json)), "catalog");
            if (!"1".equals(Json.num(o, "schema"))) throw new IllegalArgumentException("schema");
            if (!KIND.equals(Json.str(o, "kind"))) throw new IllegalArgumentException("kind");
            long serial = Long.parseLong(Json.num(o, "serial"));
            if (serial <= 0) throw new IllegalArgumentException("serial");
            String releases = https(o, "releases", allowLocalHttp), guide = https(o, "guide", allowLocalHttp);
            List<Entry> out = new ArrayList<>();
            for (Object e : Json.arr(o.get("models"), "models")) {
                Entry en = entry(Json.obj(e, "model entry"), allowLocalHttp);
                for (Entry x : out) if (x.code.equals(en.code)) throw new IllegalArgumentException("model " + en.code + " twice");
                out.add(en);
            }
            List<String> reports = new ArrayList<>();
            if (o.containsKey("reports")) {
                List<Object> rl = Json.arr(o.get("reports"), "reports");
                if (rl.size() > 4) throw new IllegalArgumentException("reports");
                for (int i = 0; i < rl.size(); i++) {
                    Map<String, Object> one = new java.util.HashMap<>();
                    one.put("report", rl.get(i));
                    String u = https(one, "report", allowLocalHttp);
                    if (!u.endsWith("/lumen/v1/report") || reports.contains(u)) throw new IllegalArgumentException("report " + u);
                    reports.add(u);
                }
            }
            List<Maker> makers = new ArrayList<>();
            if (o.get("makers") != null) {
                for (Object x : Json.arr(o.get("makers"), "makers")) {
                    Map<String, Object> mk = Json.obj(x, "maker");
                    String name = match(mk, "maker", NAME);
                    List<String> props = new ArrayList<>();
                    for (Object pr : Json.arr(mk.get("model_props"), name + " model_props")) {
                        if (!(pr instanceof String) || !PROP.matcher((String) pr).matches()) throw new IllegalArgumentException(name + " model_props");
                        props.add((String) pr);
                    }
                    if (props.isEmpty() || props.size() > 4) throw new IllegalArgumentException(name + " model_props");
                    String sp = mk.get("stock_prop") == null ? STOCK_PROP : match(mk, "stock_prop", PROP);
                    makers.add(new Maker(name, Collections.unmodifiableList(props), sp, route(mk.get("root"), name)));
                }
            }
            return new Catalog(serial, releases, guide, Collections.unmodifiableList(out), Collections.unmodifiableList(reports),
                    Collections.unmodifiableList(makers));
        } catch (IllegalArgumentException e) {
            throw new Bad(Msg.CATALOG_BAD, e.getMessage());
        }
    }

    private static String match(Map<String, Object> m, String k, Pattern p) {
        String v = Json.str(m, k);
        if (!p.matcher(v).matches()) throw new IllegalArgumentException(k + " " + v);
        return v;
    }

    private static boolean bool(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (!(v instanceof Boolean)) throw new IllegalArgumentException(k + " is not true or false");
        return (Boolean) v;
    }

    private static Map<String, String> text(Object o, String what) {
        Map<String, String> t = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : Json.obj(o, what).entrySet()) {
            if (!LANG.matcher(e.getKey()).matches() || !(e.getValue() instanceof String)) throw new IllegalArgumentException(what);
            String v = (String) e.getValue();
            if (v.isEmpty() || v.length() > 400) throw new IllegalArgumentException(what);
            t.put(e.getKey(), v);
        }
        if (!t.containsKey("en")) throw new IllegalArgumentException(what + " has no English text");
        return Collections.unmodifiableMap(t);
    }

    static String https(Map<String, Object> m, String k, boolean local) {
        String v = Json.str(m, k);
        if (!(v.startsWith("https://") || local && v.startsWith("http://127.0.0.1:")) || v.length() > 300 || v.contains("..") || v.matches(".*[\\s\"'<>\\\\].*")) {
            throw new IllegalArgumentException(k + " " + v);
        }
        return v;
    }

    private static Build build(Map<String, Object> m, List<String> modelStock, String code, boolean local) {
        String version = Json.str(m, "version");
        if (!Release.versionOk(version)) throw new IllegalArgumentException(code + " version " + version);
        String ch = Json.str(m, "channel"), way = Json.str(m, "way"), edition = Json.str(m, "edition");
        if (!"stable".equals(ch) && !"beta".equals(ch)) throw new IllegalArgumentException(code + " channel " + ch);
        if (!"trial".equals(way) && !"computer".equals(way)) throw new IllegalArgumentException(code + " way " + way);
        if (!"nogms".equals(edition) && !"gms".equals(edition)) throw new IllegalArgumentException(code + " edition " + edition);
        String image = https(m, "image", local), sums = https(m, "sums", local);
        if (!image.substring(image.lastIndexOf('/') + 1).matches("[A-Za-z0-9._-]{1,120}") || !sums.endsWith("/SHA256SUMS")) {
            throw new IllegalArgumentException(code + " " + version + " files");
        }
        String sha = match(m, "sha256", SHA);
        long size = Long.parseLong(Json.num(m, "size"));
        if (size <= 0 || size % AvbTail.BS != 0 || size > MAX_IMAGE) throw new IllegalArgumentException(code + " " + version + " size " + size);
        List<String> stock = new ArrayList<>();
        for (Object s : Json.arr(m.get("stock"), code + " " + version + " stock")) {
            if (!(s instanceof String) || !modelStock.contains(s) || stock.contains(s)) throw new IllegalArgumentException(code + " " + version + " stock " + s);
            stock.add((String) s);
        }
        if (stock.isEmpty()) throw new IllegalArgumentException(code + " " + version + " no stock versions");
        boolean trial = "trial".equals(way), install = bool(m, "install"), clears = bool(m, "clears_leftovers");
        if (install && !trial) throw new IllegalArgumentException(code + " " + version + " install without trial");
        if (clears && !install) throw new IllegalArgumentException(code + " " + version + " clears leftovers without install");
        return new Build(version, "beta".equals(ch) ? ReleaseChannel.BETA : ReleaseChannel.STABLE, edition, trial, image, size, sha,
                sums, Collections.unmodifiableList(stock), install, clears);
    }

    private static Entry entry(Map<String, Object> m, boolean local) {
        String code = match(m, "model", CODE);
        String name = match(m, "name", NAME);
        String board = match(m, "board", BOARD);
        String product = m.get("product") == null ? null : match(m, "product", WORD);
        String dlp = m.get("dlp_controller") == null ? "" : match(m, "dlp_controller", NAME);
        boolean configCheck = bool(m, "config_check");
        List<Stock> stock = new ArrayList<>();
        List<String> versions = new ArrayList<>();
        for (Object s : Json.arr(m.get("stock"), code + " stock")) {
            Map<String, Object> sm = Json.obj(s, code + " stock");
            String v = match(sm, "version", STOCK);
            if (versions.contains(v)) throw new IllegalArgumentException(code + " " + v + " twice");
            versions.add(v);
            stock.add(new Stock(v, bool(sm, "install")));
        }
        if (stock.isEmpty()) throw new IllegalArgumentException(code + " no stock versions");
        Map<String, Map<String, String>> refused = new LinkedHashMap<>();
        if (m.get("refused") != null) {
            for (Object r : Json.arr(m.get("refused"), code + " refused")) {
                Map<String, Object> rm = Json.obj(r, code + " refused");
                String v = match(rm, "version", STOCK);
                if (versions.contains(v)) throw new IllegalArgumentException(code + " " + v + " both allowed and refused");
                refused.put(v, text(rm.get("message"), code + " refused " + v));
            }
        }
        List<byte[]> pems = new ArrayList<>();
        for (Object c : Json.arr(m.get("certs"), code + " certs")) {
            if (!(c instanceof String) || !((String) c).startsWith("-----BEGIN CERTIFICATE-----")) throw new IllegalArgumentException(code + " certs");
            pems.add(Bytes.utf8((String) c));
        }
        if (pems.isEmpty() || pems.size() > 4) throw new IllegalArgumentException(code + " certs");
        List<X509Certificate> certs;
        try {
            certs = Collections.unmodifiableList(Release.certs(pems));
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException(code + " certs: " + e.getMessage());
        }
        List<Build> builds = new ArrayList<>();
        for (Object b : Json.arr(m.get("builds"), code + " builds")) {
            Build bu = build(Json.obj(b, code + " build"), versions, code, local);
            for (Build x : builds) if (x.channel == bu.channel) throw new IllegalArgumentException(code + " two builds of one channel");
            builds.add(bu);
        }
        if (builds.isEmpty()) throw new IllegalArgumentException(code + " no build");
        List<AppUpdate> apps = new ArrayList<>();
        if (m.get("app_updates") != null) {
            for (Object a : Json.arr(m.get("app_updates"), code + " app_updates")) apps.add(app(Json.obj(a, code + " app update"), code, local));
        }
        List<RuleSet> sets = new ArrayList<>();
        if (m.get("match") != null) {
            for (Object x : Json.arr(m.get("match"), code + " match")) {
                List<Rule> rules = new ArrayList<>();
                String codeProp = null;
                for (Object y : Json.arr(Json.obj(x, code + " match").get("all"), code + " match all")) {
                    Map<String, Object> r = Json.obj(y, code + " rule");
                    String prop = match(r, "prop", PROP);
                    if ((r.get("equals") == null) == (r.get("matches") == null)) throw new IllegalArgumentException(code + " rule " + prop);
                    if (r.get("equals") != null) {
                        String v = match(r, "equals", VALUE);
                        if (v.equals(code) && codeProp == null) codeProp = prop;
                        rules.add(new Rule(prop, v, null));
                    } else {
                        String re = Json.str(r, "matches");
                        try {
                            if (re.isEmpty() || re.length() > 200) throw new IllegalArgumentException(code + " rule " + prop);
                            rules.add(new Rule(prop, null, Pattern.compile(re)));
                        } catch (java.util.regex.PatternSyntaxException e) {
                            throw new IllegalArgumentException(code + " rule " + prop);
                        }
                    }
                }
                // the root script checks the model code again in that property before it writes
                if (rules.isEmpty() || rules.size() > 8 || codeProp == null) throw new IllegalArgumentException(code + " match: no rule names the code");
                sets.add(new RuleSet(Collections.unmodifiableList(rules), codeProp));
            }
        }
        String maker = m.get("maker") == null ? "" : match(m, "maker", NAME);
        String stockProp = m.get("stock_prop") == null ? STOCK_PROP : match(m, "stock_prop", PROP);
        String productProp = m.get("product_prop") == null ? null : match(m, "product_prop", PROP);
        String configFile = m.get("config_file") == null ? null : match(m, "config_file", FILE);
        if (configFile != null && configFile.contains("..")) throw new IllegalArgumentException(code + " config_file");
        Map<String, String> note = m.get("note") == null ? Collections.emptyMap() : text(m.get("note"), code + " note");
        return new Entry(code, name, board, product, configCheck, Collections.unmodifiableList(stock),
                Collections.unmodifiableMap(refused), certs, Collections.unmodifiableList(builds), Collections.unmodifiableList(apps), dlp,
                Collections.unmodifiableList(sets), maker, stockProp, route(m.get("root"), code), productProp, configFile, note,
                start(m.get("start"), code, local));
    }

    /** a root route (null when absent); a route this app does not know refuses the catalog */
    private static Route route(Object o, String what) {
        if (o == null) return null;
        Map<String, Object> r = Json.obj(o, what + " root");
        String kind = Json.str(r, "route");
        if (ROUTE_ADB.equals(kind)) return new Route(kind, null, null, null);
        if (!ROUTE_SERVICE.equals(kind)) throw new IllegalArgumentException(what + " root " + kind);
        String trig = r.get("trigger_prop") == null ? null : match(r, "trigger_prop", PROP);
        return new Route(kind, match(r, "cmd_prop", PROP), match(r, "service", SERVICE), trig);
    }

    /** the start of a trial (null when absent); a kind this app does not know refuses the catalog */
    private static Start start(Object o, String what, boolean local) {
        if (o == null) return null;
        Map<String, Object> r = Json.obj(o, what + " start");
        if (!"jump".equals(Json.str(r, "route"))) throw new IllegalArgumentException(what + " start " + Json.str(r, "route"));
        long size = Long.parseLong(Json.num(r, "size"));
        if (size <= 0 || size > MAX_MODULE) throw new IllegalArgumentException(what + " start size " + size);
        return new Start(https(r, "module", local), size, match(r, "sha256", SHA), words(r, "args", ARG, what), words(r, "kernels", SHA, what),
                words(r, "keep", SERVICE, what), match(r, "metadata", PARTITION));
    }

    /** a list of words of one kind, joined by commas as the root script reads them */
    private static String words(Map<String, Object> r, String key, Pattern kind, String what) {
        List<Object> all = Json.arr(r.get(key), what + " start " + key);
        if (all.isEmpty() || all.size() > 16) throw new IllegalArgumentException(what + " start " + key);
        StringBuilder b = new StringBuilder();
        for (Object v : all) {
            if (!(v instanceof String) || !kind.matcher((String) v).matches()) throw new IllegalArgumentException(what + " start " + key + " " + v);
            b.append(b.length() == 0 ? "" : ",").append(v);
        }
        return b.toString();
    }

    private static AppUpdate app(Map<String, Object> m, String code, boolean local) {
        String pkg = match(m, "package", PKG);
        long vc = Long.parseLong(Json.num(m, "version_code"));
        if (vc <= 0) throw new IllegalArgumentException(code + " " + pkg + " version_code " + vc);
        String apk = https(m, "apk", local);
        if (!apk.substring(apk.lastIndexOf('/') + 1).matches("[A-Za-z0-9._-]{1,120}\\.apk")) throw new IllegalArgumentException(code + " " + pkg + " file");
        long size = Long.parseLong(Json.num(m, "size"));
        if (size <= 0 || size > MAX_APK) throw new IllegalArgumentException(code + " " + pkg + " size " + size);
        String sha = match(m, "sha256", SHA), signer = match(m, "signer", SHA);
        List<String> lumen = new ArrayList<>();
        for (Object v : Json.arr(m.get("lumen"), code + " " + pkg + " lumen")) {
            if (!(v instanceof String) || !Release.versionOk((String) v) || lumen.contains(v)) throw new IllegalArgumentException(code + " " + pkg + " lumen " + v);
            lumen.add((String) v);
        }
        if (lumen.isEmpty()) throw new IllegalArgumentException(code + " " + pkg + " no Lumen OS versions");
        return new AppUpdate(pkg, vc, apk, size, sha, signer, Collections.unmodifiableList(lumen));
    }
}
