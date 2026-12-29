// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer.core;

import org.lumen.about.XgimiFacts;
import org.lumen.download.HttpError;
import org.lumen.download.ParallelDownload;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * The installer's steps, pure Java (no android.*), so the host tests run exactly this code against a fake projector
 * and a fake GitHub. The app calls it from a worker thread.
 *
 *   detect   props only: model, board, stock version, Lumen/trial already running, orange, looked up in the signed
 *            catalog of builds (Catalog: the last verified one the app keeps).
 *            The app knows no model: the catalog lists the models that have a published build, and each build.
 *   check    a fresh signed catalog, root probe (debugserver), the build's signed SHA256SUMS (it must give the
 *            catalog's sha256) and the image size on the server (the catalog's), free space
 *   download the image over the network, resumable (Range + If-Range), into the app's files dir on /data. The network
 *            is the only source (1.0.9): no USB stick, no LumenOS folder, no computer.
 *   verify   sha256 against the catalog and the signed SHA256SUMS; whether the build installs itself from the trial
 *   prepare  the AVB hashtree footer as a separate tail file (AvbTail), checked again after writing
 *   start    ONLY after the user confirmed: root `cat image tail | gsi_tool install ... --no-reboot`, then
 *            `gsi_tool enable --single-boot`; the user restarts. One-shot: the restart after that is stock again.
 *   app      on an installed Lumen OS only (1.0.6), when the catalog updates one of its apps for this Lumen OS version
 *            (its own update app refuses every install): the app's file, checked, then the system installer asks the
 *            user. No root. After it Lumen OS updates itself over the internet again.
 *   force    a known model on a stock version the catalog does not list: the user may tick "start the trial anyway"
 *            (never remembered), then the newest trial build of the model runs the same steps. The install from the
 *            trial stays closed (the in-trial installer refuses that version itself), the catalog's own refusals, the
 *            board, orange and the root probe's model checks stay. An unknown model code never gets the choice.
 *   dump     the stock system info (StockDump, a few MB, up to about 25 MB for a new firmware): the stock settings app, the read-only root commands of
 *            the script's dump table and what the app reads itself, personal data removed, sent in parts to our report
 *            server (PartUpload), going on after a break where it stopped. No writes outside the app's own dirs. The
 *            full firmware copy to a USB stick is LumenDump's, not this app's.
 * Nothing is written outside the app's own dirs before start, and start writes only /data/gsi and /metadata/gsi
 * (the trial's own files, on /data). Models that are not supported never reach the release or the root side.
 */
public final class Engine {

    public interface Listener {
        void step(InstallStep s, StepStatus st);
        void message(Msg m, String... args);
        void progress(InstallStep s, long done, long total);
        /** a download: also its speed over the last seconds (bytes/s, 0 = not known yet), for the time left */
        default void progress(InstallStep s, long done, long total, long speed) { progress(s, done, total); }
        void log(String line);
    }

    /**
     * the signed catalog of builds: its address, and the certificates of its key (the only ones in the app). 1.0.3 reads
     * catalog.json and refuses that whole file for a model code that is not a G and four digits, so the codes of other
     * letters are only in catalog-v2.json; 1.0.4 to 1.0.14 refuse catalog-v2.json for a code that is not a capital and
     * four digits or a stock version without its v, so a model of another maker (a longer code, a stock version like 1.1.52.6) and the
     * keys of its stock system (Catalog: maker, model_prop, root, note) are only in catalog-v3.json. Each file has its
     * own serial: the kept copy and the download use this one name, so a serial is only ever compared with one of the
     * same file.
     */
    public static final String CATALOG_NAME = "catalog-v3.json";
    public static final String CATALOG_URL = "https://github.com/Project-Lumen-OS/lumen-installer/releases/download/index/" + CATALOG_NAME;

    public static final class Config {
        public String catalogUrl = CATALOG_URL;
        public List<X509Certificate> catalogCerts;
        /** the user's language for texts the catalog carries (en when it has none in this language) */
        public String lang = "en";
        public boolean allowLocalHttp = false;
        /** where the statistics ping goes, in order (lumen-stats Ping.URLS; the host tests' fake server) */
        public String[] statsUrls = org.lumen.stats.Ping.URLS;
        public long userdataBytes = 8L << 30;      // the trial's own userdata (8 GiB)
        public long marginBytes = 512L << 20;
        public int retries = 5;
        public long retryDelayMs = 2000;
        /** the image and app update downloads: several range connections (apps/core/lumen-download) */
        public ParallelDownload.Tuning download = ParallelDownload.Tuning.DEFAULT;
        public long rootTimeoutMs = 45 * 60 * 1000L;
        public long probeTimeoutMs = 3 * 60 * 1000L;
        /** how long the restart request may take, and then the projector's going down: still running = no restart */
        public long rebootWaitMs = 60 * 1000L;
        /** how long the system installer may take for an app update, the user's confirmation included */
        public long appInstallTimeoutMs = 15 * 60 * 1000L;
        /** the stock system info: our report server's addresses (tried in order) when the signed catalog names none,
         *  how long the root part may run, the free space it needs on /data (the root texts and the zip), how long a
         *  zip that did not go out is kept to go on with (the server keeps an unfinished upload a day) */
        public List<String> dumpUrls = org.lumen.report.ReportUrl.DEFAULTS;
        public long dumpTimeoutMs = 4 * 60 * 1000L;
        public long dumpSpaceBytes = 600L << 20;
        public long dumpKeepMs = 20 * 3600 * 1000L;
        /** this app's version, written into the system info */
        public String appVersion = "";
        /** a debug or test build of this app (ApplicationInfo.FLAG_DEBUGGABLE): only then may persist.lumen.report.url
         *  name a report address that is no Lumen name (dumpUrls) */
        public boolean debugBuild = false;
        public KeyPair avbKey;                     // tests only; the app makes a new key per run
        public byte[] avbSalt;                     // tests only
    }

    public static final class Detection {
        /** the catalog entry of this model; null = no build for it (or no catalog yet) */
        public Catalog.Entry model;
        /** the build a download reads: the stable one, or the beta one when the user chose Beta (or when only a beta
         *  exists) */
        public Catalog.Build build;
        /** the entry's line for this stock version, null when the version is not in it */
        public Catalog.Stock stockRow;
        /** a stable AND a beta build: the Version choice is offered */
        public boolean betaOffered;
        /** a beta build only and the download source is on: no Version choice, the beta is read directly and the
         *  screen says that only a beta version exists */
        public boolean betaOnly;
        /** the versions the choice shows ("" = none) */
        public String stableVersion = "", betaVersion = "";
        public String code = "", board = "", stock = "", name = "";
        /** the serial of the catalog the verdict came from, 0 = no catalog */
        public long catalogSerial;
        /** an installed Lumen OS (verdict APP_UPDATE_OFFERED): the catalog's update of one of its apps, null = none */
        public Catalog.AppUpdate appUpdate;
        public Msg verdict;
        public String[] args = new String[0];
        /** "No contact with Lumen servers" was on when this detection was made (Engine.noContact): no Sparks card, no
         *  Send button, the screen says why */
        public boolean noContact;
        /** the stock version is not in the catalog for this known model: "start the trial anyway" is offered */
        public boolean forceOffered;
        /** ... and ticked: the verdict is FORCED, the build the newest trial build of the model */
        public boolean forced;
        /** the projector's firmware versions: the rows of lumen-about, the same as on the About page of Lumen OS */
        public XgimiFacts facts;
        /** the maker of the stock system the texts name (the projector's catalog row, else the maker whose model
         *  property it sets, "" unknown), and the row's note in the user's language ("" none) */
        public String maker = "", note = "";
        /** the root route the catalog gives this projector (its row, else its maker's; null: none) and the property its
         *  model code is in (the root script checks it again) */
        public Catalog.Route route;
        public String codeProp;
        public boolean ok() { return verdict == Msg.SUPPORTED || verdict == Msg.FORCED; }
    }

    private final Host host;
    private final Config cfg;
    private final Listener l;
    private final Http http;
    private final ParallelDownload downloader;
    private volatile boolean stop;

    public Detection det;
    /** the signed catalog in use (null: none verified yet) */
    public Catalog catalog;
    /** the last catalog download failed for the network and a verified copy is kept (the newest build cannot be read now) */
    public boolean catalogOffline;
    /** the build the last check found (the chosen one), null before */
    public Catalog.Build build;
    public TrialState trial = TrialState.NONE;
    public String version = "", imageName = "", imageSha = "", imageUrl = "";
    public long imageSize, superBytes, dataFreeBytes;
    /** KiB of super a finished XGIMI update's leftovers hold, which the trial's install clears (0: none) */
    public long leftoverKib;
    public boolean virtualAb;
    /** the space plan of the last check, bytes: what /data must hold and its parts */
    public long needData, needSystem, needUserdata, needReserve, needDownload, needMargin;
    /** what replacing the installed Lumen OS Live of this app would keep (the last check's verdict; null: none
     *  installed or not judged) */
    public volatile Keep keep;
    /** the last check planned a replacement in place (Keep.YES): start() runs the root job replace */
    private boolean keeping;
    private final File dir;
    private final Properties st = new Properties();

    public Engine(Host host, Config cfg, Listener l) {
        this.host = host;
        this.cfg = cfg;
        this.l = l;
        this.http = new Http(cfg.allowLocalHttp, this::noContact);
        this.downloader = new ParallelDownload(http, r -> {
            Thread t = new Thread(r, "lumen-download");
            t.setDaemon(true);
            return t;
        }, cfg.download, l::log);
        this.dir = host.workDir();
        loadState();
    }

    /**
     * The switch "No contact with Lumen servers" of the system this app runs on (Host.noContact: lumen-privacy
     * NoContact, the setting Lumen Core reads; set on an installed Lumen OS or in Lumen OS Live), read again at every
     * call so a change takes effect at once. While it is on this app opens no connection at all: every server it talks
     * to is Lumen's (the catalog, images and app updates on GitHub, the statistics and report server, the Sparks board).
     * The catalog is not asked (refreshCatalog), nothing is downloaded (Http), no statistics ping (livePing), no stock
     * system info (dump), no Sparks card (ContribCard), and the screen says why (Msg.NO_CONTACT). A host that fails to
     * answer counts as on (fail closed).
     */
    public boolean noContact() {
        try {
            return host.noContact();
        } catch (RuntimeException e) {
            return true;
        }
    }

    public void stop() { stop = true; }

    public void resetStop() { stop = false; }

    private final Bytes.Stop stopper = new Bytes.Stop() {
        @Override public boolean stopped() { return stop; }
    };

    // ------------------------------------------------------------------------------------------------- state
    File stateFile() { return new File(dir, "state.properties"); }
    /** the image: always the download, in the app's dir on /data */
    public File imageFile() { return new File(dir, "image.img"); }
    public File tailFile() { return new File(dir, "image.tail"); }

    /** the last verified signed catalog (the newest serial the app has seen), kept for the next start */
    File catalogFile() { return new File(dir, CATALOG_NAME); }
    File catalogSigFile() { return new File(dir, CATALOG_NAME + ".sig"); }

    /** Stable unless the user chose Beta (any other stored value is Stable). */
    public ReleaseChannel channel() { return "beta".equals(state("channel")) ? ReleaseChannel.BETA : ReleaseChannel.STABLE; }

    public void setChannel(ReleaseChannel c) { set("channel", c == ReleaseChannel.BETA ? "beta" : "stable"); saveState(); }

    private volatile boolean force;

    /** "start the trial anyway": only for this run of the app, never saved */
    public void setForce(boolean on) { force = on; }

    public boolean force() { return force; }

    private void loadState() {
        st.clear();
        File f = stateFile();
        if (!f.exists()) return;
        try (FileInputStream in = new FileInputStream(f)) {
            st.load(in);
        } catch (IOException e) {
            st.clear();
        }
        // 1.0.8 and older could read the image from a USB stick or a LumenOS folder: that file is not ours, so its
        // record is dropped (the file stays untouched) and the next check downloads the image
        if ("stick".equals(st.getProperty("image.from"))) for (String k : IMAGE_KEYS) st.remove(k);
        st.remove("source");
    }

    private void saveState() {
        File t = new File(dir, "state.properties.tmp");
        try (FileOutputStream out = new FileOutputStream(t)) {
            st.store(out, "LumenInstaller");
        } catch (IOException e) {
            l.log("state not saved: " + e.getMessage());
            return;
        }
        if (!t.renameTo(stateFile())) l.log("state not saved: rename");
    }

    public String state(String k) { return st.getProperty(k, ""); }

    /**
     * What the job tells the first start of Lumen OS Live about statistics (job key STATS, /metadata/lumen_choice: lumen-privacy Choice): "0" for a
     * user who has refused them, with "No contact with Lumen servers" or with the switch that this app had up to 1.0.17, "" for everybody else. Then
     * the installed system asks in its own setup. The one message of this app ({@link #livePing}) is no part of that.
     */
    public String statsJob() { return noContact() || "0".equals(state("stats")) ? "0" : ""; }

    /** a job has no key without a value */
    private Root.Job withChoice(Root.Job j) { return statsJob().isEmpty() ? j : j.put("STATS", statsJob()); }

    private void set(String k, String v) { st.setProperty(k, v == null ? "" : v); }

    /** what the state says about the image (image.path and image.from: 1.0.8 and older, a stick file) */
    private static final String[] IMAGE_KEYS = { "image.name", "image.sha", "image.size", "image.url", "image.verified",
            "image.mtime", "image.install", "image.clears", "image.path", "image.from", "tail.sha", "tail.size", "total", "version",
            "model" };

    private void forgetImage() {
        ParallelDownload.discard(imageFile());   // with a partial download (image.img.part and its ranges)
        tailFile().delete();
        for (String k : IMAGE_KEYS) st.remove(k);
        saveState();
    }

    private void forgetTail() {
        tailFile().delete();
        for (String k : new String[] { "tail.sha", "tail.size", "total" }) st.remove(k);
        saveState();
    }

    // ------------------------------------------------------------------------------------------------- the catalog
    /** Read and verify a catalog (json + sig); null when missing or refused (the reason goes to the log). */
    Catalog readCatalog(File json, File sig, String what) {
        if (!json.isFile() || !sig.isFile()) return null;
        try {
            return Catalog.parse(Bytes.readFile(json, 1 << 20), Bytes.readFile(sig, 4096), cfg.catalogCerts, cfg.allowLocalHttp);
        } catch (Catalog.Bad b) {
            l.log(what + ": catalog refused: " + b.getMessage());
        } catch (IOException e) {
            l.log(what + ": catalog not read: " + e.getMessage());
        }
        return null;
    }

    /** Keep a verified catalog as the app's own copy (only a newer or equal serial ever replaces it). */
    private void keepCatalog(byte[] json, byte[] sig) {
        try {
            File t = new File(dir, CATALOG_NAME + ".tmp"), ts = new File(dir, CATALOG_NAME + ".sig.tmp");
            Bytes.writeFile(t, json);
            Bytes.writeFile(ts, sig);
            if (!ts.renameTo(catalogSigFile()) || !t.renameTo(catalogFile())) l.log("catalog not kept: rename");
        } catch (IOException e) {
            l.log("catalog not kept: " + e.getMessage());
        }
    }

    /**
     * The catalog in use: the newest verified one of this run and the app's own kept copy. null = none.
     */
    public Catalog currentCatalog() {
        Catalog best = catalog;
        Catalog own = readCatalog(catalogFile(), catalogSigFile(), "kept");
        if (own != null && (best == null || own.serial > best.serial)) best = own;
        catalog = best;
        return best;
    }

    /**
     * Download the signed catalog, verify it with the app's list certificates and keep it. A catalog older than the
     * one already verified (a smaller serial) is refused. Offline with a kept catalog: says so (with its date) and the
     * kept one stays in use. false = not refreshed (said why, as a message).
     */
    public boolean refreshCatalog() {
        catalogOffline = false;
        // "No contact with Lumen servers" first, before any request: the kept catalog stays, nothing is asked
        if (noContact()) {
            l.log("catalog not asked: no contact with Lumen servers");
            l.message(Msg.NO_CONTACT);
            // the kept catalog (a file, no request) stays in use: an image this app already downloaded and verified may
            // start with no network at all, as when the network is down (startNewest, check(true))
            catalogOffline = currentCatalog() != null;
            return false;
        }
        Catalog old = currentCatalog();
        byte[] json, sig;
        try {
            json = http.fetch(cfg.catalogUrl, 1 << 20);
            sig = http.fetch(cfg.catalogUrl + ".sig", 4096);
        } catch (IOException e) {
            String why = e.getMessage() == null ? e.toString() : e.getMessage();
            l.log("catalog not downloaded: " + why);
            catalogOffline = old != null;
            if (old != null) l.message(Msg.CATALOG_OFFLINE, day(old.serial));
            else l.message(Msg.NET_FAILED, why);
            return false;
        }
        Catalog got;
        try {
            got = Catalog.parse(json, sig, cfg.catalogCerts, cfg.allowLocalHttp);
        } catch (Catalog.Bad b) {
            l.message(b.msg, b.msg.args == 0 ? new String[0] : new String[] { b.arg == null ? "" : b.arg });
            return false;
        }
        if (old != null && got.serial < old.serial) {
            l.message(Msg.CATALOG_OLD, String.valueOf(got.serial), String.valueOf(old.serial));
            return false;
        }
        keepCatalog(json, sig);
        catalog = got;
        l.log("catalog " + got.serial + " (" + got.models.size() + " models)");
        return true;
    }

    /** the day of a catalog serial (its UTC seconds), as the offline message shows it */
    static String day(long serial) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return f.format(new java.util.Date(serial * 1000L));
    }

    // ------------------------------------------------------------------------------------------------- detect
    public Detection detect() {
        Map<String, String> p = host.props();
        Detection d = new Detection();
        d.noContact = noContact();
        d.board = Props.get(p, "ro.boot.hardware");
        Catalog cat = currentCatalog();
        // the app knows no model and no maker: the catalog's match rules name the projector (catalog-v3.json); one no
        // row matches is named by its maker's model property when the catalog knows the maker (not supported yet)
        Catalog.Entry hit = cat == null ? null : cat.match(p);
        Catalog.Maker mk = hit != null || cat == null ? null : cat.maker(p);
        if (hit != null) {
            Catalog.RuleSet rs = hit.matching(p);
            d.code = hit.code;
            d.codeProp = rs.codeProp;
            d.stock = Props.get(p, hit.stockProp);
            d.maker = hit.maker;
            d.route = hit.root;
        } else if (mk != null) {
            d.code = mk.code(p);
            for (String mp : mk.modelProps) if (d.codeProp == null && !Props.get(p, mp).isEmpty()) d.codeProp = mp;
            d.stock = Props.get(p, mk.stockProp);
            d.maker = mk.maker;
            d.route = mk.root;
        } else {
            d.stock = Props.get(p, Catalog.STOCK_PROP);
        }
        // the published DLP controller is model data: the row of the unit's model code in the signed catalog
        d.facts = XgimiFacts.read(k -> Props.get(p, k), host::file, host.kernel(), host::dlpImageVersion, code -> {
            Catalog.Entry e = cat == null ? null : cat.find(code);
            return e == null ? "" : e.dlpController;
        });
        d.catalogSerial = cat == null ? 0 : cat.serial;
        d.model = hit;
        // the builds this stock version can take: a stable one and the newest beta, each only when it lists the version
        Catalog.Build stable = fits(d.model, ReleaseChannel.STABLE, d.stock), beta = fits(d.model, ReleaseChannel.BETA, d.stock);
        d.betaOffered = stable != null && beta != null;
        d.betaOnly = stable == null && beta != null;
        d.stableVersion = stable == null ? "" : stable.version;
        d.betaVersion = beta == null ? "" : beta.version;
        d.build = row(stable, beta);
        d.stockRow = d.model == null ? null : d.model.stock(d.stock);
        d.name = d.model != null ? d.model.name : (d.code.isEmpty() ? "?" : d.code);
        if (d.model != null) d.note = d.model.note.isEmpty() ? "" : Catalog.text(d.model.note, cfg.lang);
        String lumen = Props.get(p, "ro.lumen.version");
        if (lumen.isEmpty()) lumen = Props.get(p, "ro.z9x.version");   // lumen-compat(3.0): images before the round 2 rename
        String code = d.code.isEmpty() ? "?" : d.code;
        if ("1".equals(Props.get(p, "ro.gsid.image_running"))) {
            d.verdict = Msg.IN_TRIAL;
        } else if (!lumen.isEmpty()) {
            d.appUpdate = appUpdate(d.model, lumen);
            d.verdict = d.appUpdate != null ? Msg.APP_UPDATE_OFFERED : Msg.ALREADY_LUMEN; d.args = new String[] { lumen };
        } else if (cat == null) {
            d.verdict = Msg.CATALOG_MISSING;
        } else if (d.model == null || !d.model.hasTrial()) {
            // no build, or only builds a computer installs (way "computer"): the app installs over the network only
            d.verdict = Msg.NO_BUILD; d.args = new String[] { code, cat.releases };
        } else if (!d.model.board.equals(d.board)) {
            d.verdict = Msg.BOARD_MISMATCH; d.args = new String[] { code, d.board.isEmpty() ? "?" : d.board };
        } else if (d.model.refused.containsKey(d.stock)) {
            d.verdict = Msg.CATALOG_NOTE; d.args = new String[] { Catalog.text(d.model.refused.get(d.stock), cfg.lang) };
        } else if ((d.stockRow == null || d.build == null) && !forceTaken(d)) {
            if (d.stockRow == null) {
                // the catalog's stock versions of this model code (another one may be a firmware of another model)
                d.verdict = Msg.MODEL_STOCK_UNSUPPORTED;
                d.args = new String[] { code, d.stock.isEmpty() ? "?" : d.stock, join(d.model.stockVersions()) };
            } else {
                d.verdict = Msg.STOCK_UNSUPPORTED; d.args = new String[] { d.stock, join(buildStock(d.model)) };
            }
        } else if (!"orange".equals(Props.get(p, "ro.boot.verifiedbootstate"))) {
            String v = Props.get(p, "ro.boot.verifiedbootstate");
            d.verdict = Msg.NOT_ORANGE; d.args = new String[] { v.isEmpty() ? "?" : v };
        } else if (d.forced) {
            d.verdict = Msg.FORCED;
            d.args = new String[] { d.stock.isEmpty() ? "?" : d.stock, d.build != null ? d.build.version : "?" };
        } else {
            d.verdict = Msg.SUPPORTED;
        }
        det = d;
        return d;
    }

    /** A stock version the catalog does not list for this known model (it has a trial build): the choice is offered,
     *  and when the user ticked it the build becomes the newest trial build. */
    private boolean forceTaken(Detection d) {
        Catalog.Build b = forceBuild(d.model);
        if (b == null) return false;
        d.forceOffered = true;
        if (!force) return false;
        d.forced = true;
        d.betaOffered = d.betaOnly = false;
        d.stableVersion = d.betaVersion = "";
        d.build = b;
        return true;
    }

    /** the trial build a forced trial starts: the newest beta (a trial starts from the newest beta), else the stable */
    static Catalog.Build forceBuild(Catalog.Entry m) {
        for (ReleaseChannel c : new ReleaseChannel[] { ReleaseChannel.BETA, ReleaseChannel.STABLE }) {
            Catalog.Build b = m == null ? null : m.build(c);
            if (b != null && b.trial) return b;
        }
        return null;
    }

    /** The build a download reads: the stable one, or the beta one when the user chose Beta and there is one. With a
     *  beta only, the beta is read without a choice. */
    Catalog.Build row(Catalog.Build s, Catalog.Build b) {
        if (s == null) return b;
        return channel() == ReleaseChannel.BETA && b != null ? b : s;
    }

    /** the trial build of this channel when it takes this stock version, else null */
    static Catalog.Build fits(Catalog.Entry m, ReleaseChannel c, String stock) {
        Catalog.Build b = m == null ? null : m.build(c);
        return b != null && b.stock.contains(stock) ? b : null;
    }

    /** The catalog's update of an app of this running Lumen OS version, when that app is installed with an older
     *  version code; null = none (no row for this version, the app is not there, or it is that version already). */
    Catalog.AppUpdate appUpdate(Catalog.Entry m, String lumen) {
        Catalog.AppUpdate u = m == null ? null : m.appUpdate(lumen);
        if (u == null) return null;
        Host.App have = host.app(u.pkg);
        return have != null && have.versionCode < u.versionCode ? u : null;
    }

    /** every stock version some trial build of the model takes */
    static List<String> buildStock(Catalog.Entry m) {
        List<String> out = new java.util.ArrayList<>();
        for (Catalog.Build b : m.builds) if (b.trial) for (String v : b.stock) if (!out.contains(v)) out.add(v);
        return out;
    }

    // ------------------------------------------------------------------------------------------------- check
    private boolean fail(InstallStep s, Msg m, String... args) {
        l.message(m, args);
        l.step(s, StepStatus.FAILED);
        return false;
    }

    /**
     * Detection, root probe, the build's signed files, free space. Writes nothing except the app's own state file.
     */
    public boolean check() { return check(false); }

    /** offlineOk: the Start of an image this app already downloaded, verified and prepared may go on with the kept
     *  catalog when the network is down (the newest build cannot be downloaded then); every other path needs a fresh
     *  catalog. */
    boolean check(boolean offlineOk) { return check(offlineOk, false); }

    /** replacing: the installed Lumen OS Live of this app is no refusal when the new build can take its place with its
     *  apps and settings kept (Keep.YES, judged here every time: {@link #keep}); the check then plans the space for the
     *  new system alone and start() replaces it in place. Any other verdict ends the check without a message (the
     *  caller asks or removes). */
    boolean check(boolean offlineOk, boolean replacing) {
        l.step(InstallStep.CHECK, StepStatus.RUNNING);
        keep = null;
        keeping = false;
        // the catalog first, every time: what this model may get is the catalog's
        boolean fresh = refreshCatalog();
        if (!fresh && !(offlineOk && catalogOffline && heldVerified())) {
            l.step(InstallStep.CHECK, StepStatus.FAILED);
            det = detect();
            return false;
        }
        Detection d = detect();
        if (!d.ok()) return fail(InstallStep.CHECK, d.verdict, d.args);
        Catalog.Entry m = d.model;
        List<X509Certificate> certs = m.certs;

        // root probe: proves the route, reads what an app cannot see
        Root.Job probe = new Root.Job("probe", Root.newNonce());
        Root.Result pr = runRoot(probe, cfg.probeTimeoutMs);
        if (pr == null) return fail(InstallStep.CHECK, Msg.ROOT_UNAVAILABLE);
        if (!pr.done) return fail(InstallStep.CHECK, rootMsg(pr, probe.route), rootArgs(pr));
        if (!m.code.equals(pr.kv("model"))) return fail(InstallStep.CHECK, Msg.ROOT_FAILED, "model " + pr.kv("model"));
        String sn = pr.kv("serial");
        if (sn != null && sn.matches(SERIAL) && !sn.equals("unknown")) unitSerial = sn;
        // the stock really is this model's (the catalog says): its product name and its own config folder
        String prod = pr.kv("product");
        if (m.product != null && prod != null && !prod.isEmpty() && !prod.equals(m.product)) {
            return fail(InstallStep.CHECK, Msg.PRODUCT_MISMATCH, m.code, prod, m.product);
        }
        if (m.product != null && (prod == null || prod.isEmpty())) l.log("stock product name empty: not cross-checked with " + m.product);
        if (m.configCheck && !"1".equals(pr.kv("model_config"))) return fail(InstallStep.CHECK, Msg.MODEL_CONFIG_MISSING, m.code);
        if (!"1".equals(pr.kv("gsi_tool")) || !"1".equals(pr.kv("metadata_gsi"))) return fail(InstallStep.CHECK, Msg.NO_TRIAL_TOOL);
        if ("1".equals(pr.kv("trial_running"))) return fail(InstallStep.CHECK, Msg.IN_TRIAL);
        // a stock update: still being finished (wait in XGIMI), or the leftovers of a finished one (the trial's install
        // clears them, said here before the ten-minute trial; the trial checks again and alone decides)
        StockUpdate.Result su = StockUpdate.judge(pr.kv("ota_pending"), pr.kv("ota_state"), pr.kv("ota_markers"), pr.kv("cow_parts"),
                pr.kv("snap_devs"), pr.kv("slot"));
        if (su.verdict == StockVerdict.PENDING) { l.log("XGIMI update pending: " + su.why); return fail(InstallStep.CHECK, Msg.OTA_PENDING); }
        if (su.verdict == StockVerdict.LEFTOVERS_UNSURE) {
            l.log("leftovers of an XGIMI update (" + su.names + "), not cleared by the install: " + su.why);
            return fail(InstallStep.CHECK, Msg.LEFTOVERS_STICK, mb(su.cowKib * 1024));
        }
        leftoverKib = su.verdict == StockVerdict.LEFTOVERS ? su.cowKib : 0;
        if (leftoverKib > 0) l.log("leftovers of a finished XGIMI update, cleared by the install: " + su.names);
        superBytes = pr.kvLong("super_kib", 0) * 1024;
        if (superBytes <= 0) {   // unknown: assume a large super, so the check errs on the safe side
            superBytes = 10L << 30;
            l.log("super size unknown, assuming 10 GiB for the space check");
        }
        dataFreeBytes = pr.kvLong("data_free_kib", 0) * 1024;
        // what a failed start has left: the root job of the next one removes it before it looks at the free space
        long left = Math.max(0, pr.kvLong("trial_left_kib", 0)) * 1024;
        if (left > 0) l.log("files of a failed start, " + mb(left) + " MB, removed by the next one");
        virtualAb = "1".equals(pr.kv("virtual_ab"));
        set("super.kib", String.valueOf(superBytes / 1024));
        set("virtual_ab", virtualAb ? "1" : "0");
        if ("1".equals(pr.kv("trial_installed"))) {
            boolean ours = m.code.equals(state("trial.model")) && !state("trial.version").isEmpty();
            trial = ours ? TrialState.OURS : TrialState.OTHER;
            if (ours) {
                // what a replacement by the catalog's build would keep: said on the screen before the user decides
                Catalog.Build nb = d.build;
                long size = nb == null ? 0 : nb.size;
                long held = nb != null && nb.sha256.equals(state("image.sha")) ? ParallelDownload.have(imageFile(), size) : 0;
                long needKeep = plan(size, held, true);
                keep = keep("1".equals(pr.kv("gsi_keep")), pr.kvLong("trial_userdata", 0), cfg.userdataBytes,
                        state("trial.model"), m.code, state("trial.version"), nb == null ? "" : nb.version,
                        Math.min(dataFreeBytes, host.freeBytes(dir)), needKeep);
                set("replace.keep", keep.name());
                l.log("a replacement of Lumen OS Live " + state("trial.version") + " keeps its data: " + keep);
            }
            saveState();
            if (!ours) return fail(InstallStep.CHECK, Msg.TRIAL_INSTALLED_OTHER);
            if (!replacing) {
                fail(InstallStep.CHECK, Msg.TRIAL_INSTALLED, state("trial.version"));
                staleNote();   // a newer build than the installed Lumen OS Live: said, Prepare the new one leads
                return false;
            }
            if (keep != Keep.YES) {
                l.step(InstallStep.CHECK, StepStatus.FAILED);
                return false;
            }
            keeping = true;
            l.message(Msg.REPLACE_KEEPS);
        } else {
            trial = TrialState.NONE;
            if (!state("trial.version").isEmpty()) { st.remove("trial.version"); st.remove("trial.model"); }
        }

        // the build of the catalog, checked against its own signed SHA256SUMS and the file on the server
        Catalog.Build b = d.build;
        if (!fresh) {
            // offline Start: only the image this app downloaded and verified for this model; the kept catalog names the
            // same build, or a newer one that cannot be downloaded now (never a build the catalog went back from)
            if (!m.code.equals(state("model")) || !b.sha256.equals(state("image.sha")) && cmpVersion(b.version, state("version")) <= 0) {
                return fail(InstallStep.CHECK, Msg.NOT_READY);
            }
            imageUrl = state("image.url");
            imageSize = parseLong(state("image.size"));
            version = state("version");
            imageName = state("image.name");
            imageSha = state("image.sha");
            l.log("offline: the downloaded build " + version + " (catalog " + b.version + ")");
            l.message(Msg.RELEASE_FOUND, version, mb(imageSize));
        } else {
        l.log("build " + b.channel + " " + b.version + " (" + b.image + ")");
        try {
            byte[] sums = http.fetch(b.sums, 64 * 1024);
            byte[] ssig = http.fetch(b.sums + ".sig", 4096);
            String sha = Release.imageSha(sums, ssig, certs, b.imageName);
            if (!sha.equals(b.sha256)) return fail(InstallStep.CHECK, Msg.CATALOG_MISMATCH, b.imageName + " sha256");
            imageUrl = b.image;
            imageSize = http.size(imageUrl);
        } catch (Release.Bad x) {
            return fail(InstallStep.CHECK, x.msg, x.msg.args == 0 ? new String[0] : new String[] { x.arg == null ? "" : x.arg });
        } catch (IOException e) {
            return fail(InstallStep.CHECK, Msg.NET_FAILED, e.getMessage() == null ? e.toString() : e.getMessage());
        }
        if (imageSize != b.size) return fail(InstallStep.CHECK, Msg.CATALOG_MISMATCH, b.imageName + " " + imageSize + " bytes");
        build = b;
        version = b.version;
        imageName = b.imageName;
        imageSha = b.sha256;
        if (imageSize <= 0 || imageSize % AvbTail.BS != 0 || imageSize > Catalog.MAX_IMAGE) {
            return fail(InstallStep.CHECK, Msg.IMAGE_SIZE_BAD, String.valueOf(imageSize));
        }
        // another build or another model: the old download (and its prepared tail) is dropped
        if (!imageSha.equals(state("image.sha")) || !m.code.equals(state("model"))) forgetImage();
        set("model", m.code);
        set("version", version);
        set("image.name", imageName);
        set("image.sha", imageSha);
        set("image.size", String.valueOf(imageSize));
        set("image.url", imageUrl);
        set("image.install", b.install ? "1" : "0");
        set("image.clears", b.clearsLeftovers ? "1" : "0");
        }
        set("leftovers.kib", String.valueOf(leftoverKib));
        saveState();
        if (fresh) l.message(Msg.RELEASE_FOUND, version, mb(imageSize));

        // space on /data: the trial's files must be there (they are only ever made on /data; pinned, allocated in
        // full): the trial system (image + tail), the trial's userdata (none when the installed one's stays), and on
        // Virtual A/B the size of super that is kept free on top of each partition it creates (partition_installer.cpp
        // GetMinimumFreeSpaceThreshold, so the peak is userdata + system + super), the tail file, what is still to be
        // downloaded, and a margin.
        long have = ParallelDownload.have(imageFile(), imageSize);
        plan(imageSize, have, keeping);
        long free = Math.min(dataFreeBytes, host.freeBytes(dir)) + left;
        set("need.bytes", String.valueOf(needData));
        set("free.bytes", String.valueOf(free));
        saveState();
        l.message(Msg.SPACE_PLAN, gb(needData), gb(free), gb(needSystem), gb(needUserdata), gb(needReserve), gb(needDownload),
                gb(needMargin));
        if (free < needData) return fail(InstallStep.CHECK, Msg.NO_SPACE, gb(needData), gb(free));
        // what the check says about the leftovers is what this build's install really does (the catalog says)
        if (leftoverKib == 0) l.message(Msg.CHECK_OK, gb(needData));
        else if (handover() == 1) l.message(Msg.CHECK_OK_LEFTOVERS, gb(needData), mb(leftoverKib * 1024));
        else l.message(Msg.CHECK_OK_LEFTOVERS_KEPT, gb(needData), mb(leftoverKib * 1024));
        l.step(InstallStep.CHECK, StepStatus.DONE);
        return true;
    }

    static long tailEstimate(long imageSize) {
        long t = 0;
        for (long s : AvbTail.levelSizes(imageSize)) t += s;
        return t + 3 * AvbTail.BS;
    }

    /** the space plan of an image of this size (held: bytes of it already downloaded), its parts in the need* fields;
     *  keepData: the installed trial's userdata stays (a replacement in place), so none is made */
    long plan(long size, long held, boolean keepData) {
        long tail = tailEstimate(size);
        needSystem = size + tail;
        needUserdata = keepData ? 0 : cfg.userdataBytes;
        needReserve = virtualAb ? superBytes : 0;
        needDownload = size - held;
        needMargin = tail + cfg.marginBytes;
        needData = needSystem + needUserdata + needReserve + needDownload + needMargin;
        return needData;
    }

    /**
     * What replacing the installed Lumen OS Live keeps. The stock trial service of every Live system (AOSP gsi_tool,
     * Android 13 and 14) has two ways: `install` makes the trial's userdata anew (PartitionInstaller::Preallocate deletes the old
     * userdata_gsi, Format zeroes its first 4 KiB: Lumen OS Live starts empty), `create-partition --partition-name
     * system` writes only the system beside the existing userdata_gsi, which keeps the user's apps and settings.
     */
    public enum Keep {
        /** the new system in place of the old one, the apps and settings of Lumen OS Live stay */
        YES,
        /** the stock trial tool cannot write a system alone (no create-partition) */
        NO_TOOL,
        /** the installed trial's userdata is not of the size this app gives a trial (it is never resized) */
        NO_SIZE,
        /** the installed trial is another model's */
        OTHER_MODEL,
        /** the new build is older than the installed one, or a version is not one of ours: the data of a newer
         *  system never goes under an older one */
        OLDER,
        /** /data cannot hold the new system while the old trial is still there (the service checks first) */
        NO_SPACE
    }

    /** tool: the probe's gsi_keep; trialUserdata: the bytes of the installed trial's userdata (0 unknown); userdata: what
     *  this app gives a trial; installedModel / model: the model the trial was installed for and this projector's;
     *  installed / next: their versions; free / need: bytes of /data and the space plan without userdata */
    public static Keep keep(boolean tool, long trialUserdata, long userdata, String installedModel, String model, String installed,
                            String next, long free, long need) {
        if (!tool) return Keep.NO_TOOL;
        if (trialUserdata <= 0 || trialUserdata != userdata) return Keep.NO_SIZE;
        if (installedModel == null || !installedModel.equals(model)) return Keep.OTHER_MODEL;
        if (!notOlder(next, installed)) return Keep.OLDER;
        if (free < need) return Keep.NO_SPACE;
        return Keep.YES;
    }

    /** a is a Lumen OS version of ours and not older than b (also one of ours) */
    static boolean notOlder(String a, String b) {
        return a != null && b != null && VERSION.matcher(a).matches() && VERSION.matcher(b).matches() && cmpVersion(a, b) >= 0;
    }

    // ------------------------------------------------------------------------------------------------- download
    public boolean download() {
        l.step(InstallStep.DOWNLOAD, StepStatus.RUNNING);
        if (imageUrl.isEmpty() || imageSize <= 0) return fail(InstallStep.DOWNLOAD, Msg.NOT_READY);
        File f = imageFile();
        if (state("image.verified").equals(imageSha) && f.length() == imageSize) {
            l.progress(InstallStep.DOWNLOAD, imageSize, imageSize);
            l.message(Msg.DOWNLOADED, mb(imageSize));
            l.step(InstallStep.DOWNLOAD, StepStatus.DONE);
            return true;
        }
        long have = ParallelDownload.have(f, imageSize);
        // the download and the tail need room in the app's dir on /data
        long rest = imageSize - Math.min(have, imageSize);
        if (host.freeBytes(dir) - rest - tailEstimate(imageSize) < 0) {
            return fail(InstallStep.DOWNLOAD, Msg.NO_SPACE, gb(imageSize + tailEstimate(imageSize)), gb(host.freeBytes(dir)));
        }
        String last;
        try {
            last = fetch(InstallStep.DOWNLOAD, imageUrl, f, imageSize, imageSha);
        } catch (Bytes.Stopped e) {
            return stopped(InstallStep.DOWNLOAD);
        }
        if (last != null) return fail(InstallStep.DOWNLOAD, Msg.DOWNLOAD_INTERRUPTED, last);
        l.message(Msg.DOWNLOADED, mb(imageSize));
        l.step(InstallStep.DOWNLOAD, StepStatus.DONE);
        return true;
    }

    /** Download url into f (size bytes) over several range connections at once (apps/core/lumen-download: providers
     *  shape GitHub per connection), every range resumable after a pause, a failure or a restart of the app (f.part
     *  and its ranges, bound to sha256), with the config's retries. Checking the file stays with the verify step.
     *  null = done, else the last error. Bytes.Stopped = paused (what came is kept). */
    private String fetch(InstallStep s, String url, File f, long size, String sha256) throws Bytes.Stopped {
        String last = "";
        for (int attempt = 0; attempt <= cfg.retries; attempt++) {
            if (stop) throw new Bytes.Stopped();
            try {
                downloader.run(url, f, size, sha256, (done, total, speed) -> {
                    l.progress(s, done, total, speed);
                    return !stop;
                });
                if (f.length() != size) throw new IOException("size " + f.length());
                return null;
            } catch (ParallelDownload.Stopped e) {
                throw new Bytes.Stopped();
            } catch (IOException e) {
                last = e.getMessage() == null ? e.toString() : e.getMessage();
                l.log("download: " + last + " (" + ParallelDownload.have(f, size) + " of " + size + " bytes kept)");
                if (e instanceof HttpError) {
                    int c = ((HttpError) e).code;
                    if (c >= 400 && c < 500 && c != 408 && c != 429) break;
                }
                sleep(cfg.retryDelayMs * (1L << Math.min(attempt, 4)));
            }
        }
        return last;
    }

    private boolean stopped(InstallStep s) {
        l.message(Msg.STOPPED);
        l.step(s, StepStatus.WAITING);
        return false;
    }

    // ------------------------------------------------------------------------------------------------- verify
    public boolean verify() {
        l.step(InstallStep.VERIFY, StepStatus.RUNNING);
        File f = imageFile();
        if (imageSha.isEmpty() || f.length() != imageSize) return fail(InstallStep.VERIFY, Msg.NOT_READY);
        if (verified()) {   // verified earlier in this download (the file is in the app's private dir)
            l.message(Msg.VERIFIED);
            handoverMessage();
            l.step(InstallStep.VERIFY, StepStatus.DONE);
            return true;
        }
        String got;
        try {
            got = Bytes.sha256File(f, new Bytes.Progress() {
                @Override public void at(long done, long total) { l.progress(InstallStep.VERIFY, done, total); }
            }, stopper);
        } catch (Bytes.Stopped e) {
            return stopped(InstallStep.VERIFY);
        } catch (IOException e) {
            return fail(InstallStep.VERIFY, Msg.ERROR, e.getMessage());
        }
        if (!got.equals(imageSha)) {
            l.log("sha256 " + got + " != " + imageSha);
            forgetImage();   // the download is deleted, the next run fetches it again
            return fail(InstallStep.VERIFY, Msg.SHA_MISMATCH);
        }
        set("image.verified", imageSha);
        set("image.mtime", String.valueOf(f.lastModified()));
        saveState();
        l.message(Msg.VERIFIED);
        handoverMessage();
        l.step(InstallStep.VERIFY, StepStatus.DONE);
        return true;
    }

    private void handoverMessage() {
        Closed c = closed();
        if (c == null) l.message(Msg.HANDOVER_YES);
        else if (c == Closed.STOCK) l.message(Msg.HANDOVER_NO_STOCK, version, stockName(), join(installStock()));
        else if (c == Closed.LEFTOVERS) l.message(Msg.HANDOVER_NO_LEFTOVERS, version, leftoverMb());
        else l.message(Msg.HANDOVER_NO, version);
    }

    /** Why the install from the trial is closed for this build on this projector; the app names it, never one catch-all. */
    public enum Closed {
        /** the build carries no installer (its image has none) */
        BUILD,
        /** no stock version of this model installs (the catalog opens none) */
        MODEL,
        /** the model installs, but not on the stock version this projector runs */
        STOCK,
        /** open here, but a finished XGIMI update left working files in super and this build does not clear them */
        LEFTOVERS
    }

    /** the first cause that holds, null when the build installs itself from the trial here */
    public Closed closed() {
        if (!"1".equals(state("image.install"))) return Closed.BUILD;
        if (installStock().isEmpty()) return Closed.MODEL;
        if (det.stockRow == null || !det.stockRow.install) return Closed.STOCK;
        if (parseLong(state("leftovers.kib")) > 0 && !"1".equals(state("image.clears"))) return Closed.LEFTOVERS;
        return null;
    }

    /** 1: the build installs itself from the trial on this stock version (the catalog says both), and what a finished
     *  XGIMI update left is either not there or cleared by this build's install; 0: it does not ({@link #closed}). */
    public int handover() { return closed() == null ? 1 : 0; }

    /** the stock versions of this model the catalog opens the install on, in catalog order */
    List<String> installStock() {
        List<String> out = new ArrayList<>();
        if (det == null || det.model == null) return out;
        for (String v : det.model.stockVersions()) {
            Catalog.Stock st = det.model.stock(v);
            if (st != null && st.install) out.add(v);
        }
        return out;
    }

    private String stockName() { return det == null || det.stock.isEmpty() ? "?" : det.stock; }

    private String leftoverMb() { return mb(parseLong(state("leftovers.kib")) * 1024); }

    /** the line a prepared trial that cannot install itself shows: its cause ({@link #closed}) */
    public Msg trialOnlyMsg() {
        Closed c = closed();
        return c == Closed.STOCK ? Msg.TRIAL_ONLY_STOCK : c == Closed.LEFTOVERS ? Msg.TRIAL_ONLY_LEFTOVERS : Msg.TRIAL_ONLY;
    }

    /** the args of {@link #trialOnlyMsg} */
    public String[] trialOnlyArgs() {
        Closed c = closed();
        String name = det == null ? "?" : det.name;
        if (c == Closed.STOCK) return new String[] { name, stockName(), join(installStock()) };
        if (c == Closed.LEFTOVERS) return new String[] { name, leftoverMb() };
        return new String[] { name };
    }

    private boolean verified() {
        File f = imageFile();
        return !imageSha.isEmpty() && imageSha.equals(state("image.verified")) && f.length() == imageSize
                && String.valueOf(f.lastModified()).equals(state("image.mtime"));
    }

    // ------------------------------------------------------------------------------------------------- prepare
    public boolean prepare() {
        l.step(InstallStep.PREPARE, StepStatus.RUNNING);
        if (!verified()) return fail(InstallStep.PREPARE, Msg.NOT_READY);
        if (prepared()) {
            l.message(Msg.PREPARED);
            l.step(InstallStep.PREPARE, StepStatus.DONE);
            return true;
        }
        File tail = tailFile();
        try {
            KeyPair key = cfg.avbKey != null ? cfg.avbKey : AvbTail.newKey();
            byte[] salt = cfg.avbSalt != null ? cfg.avbSalt : AvbTail.newSalt();
            AvbTail.Result r = AvbTail.build(imageFile(), tail, salt, key, new Bytes.Progress() {
                @Override public void at(long done, long total) { l.progress(InstallStep.PREPARE, done, total); }
            }, stopper);
            AvbTail.selfCheck(tail, imageSize);
            set("tail.sha", r.tailSha256);
            set("tail.size", String.valueOf(r.tailSize));
            set("total", String.valueOf(r.total));
            saveState();
            l.log("AVB footer: tree " + r.treeSize + " B, vbmeta " + r.vbmetaSize + " B, trial image " + r.total + " B");
        } catch (Bytes.Stopped e) {
            tail.delete();
            return stopped(InstallStep.PREPARE);
        } catch (Exception e) {
            tail.delete();
            return fail(InstallStep.PREPARE, Msg.PREPARE_FAILED, e.getMessage() == null ? e.toString() : e.getMessage());
        }
        l.message(Msg.PREPARED);
        l.step(InstallStep.PREPARE, StepStatus.DONE);
        return true;
    }

    /** check + download + verify + prepare. Stops before start: that one needs the user's confirmation. */
    public boolean prepareAll() {
        return check() && download() && verify() && prepare();
    }

    public boolean prepared() {
        if (!verified()) return false;
        File t = tailFile();
        String sz = state("tail.size");
        if (sz.isEmpty() || t.length() != Long.parseLong(sz)) return false;
        try {
            return Bytes.sha256File(t, null, null).equals(state("tail.sha"));
        } catch (IOException e) {
            return false;
        }
    }

    /** the image this app downloaded is complete and verified, by the state alone (also before a check of this run set
     *  the fields) */
    boolean heldVerified() {
        String sha = state("image.sha");
        File f = imageFile();
        return !sha.isEmpty() && sha.equals(state("image.verified")) && f.length() == parseLong(state("image.size"))
                && String.valueOf(f.lastModified()).equals(state("image.mtime"));
    }

    private static final java.util.regex.Pattern VERSION = java.util.regex.Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)(?:-beta(\\d+))?(?:-.*)?");

    /** Lumen OS versions x.y.z[-betaN][-anything]: a beta is older than its x.y.z. &gt;0: a is newer than b, 0: the same or
     *  not comparable, &lt;0: older. */
    public static int cmpVersion(String a, String b) {
        java.util.regex.Matcher x = VERSION.matcher(a == null ? "" : a), y = VERSION.matcher(b == null ? "" : b);
        if (!x.matches() || !y.matches()) return 0;
        for (int i = 1; i <= 3; i++) {
            int c = Long.compare(Long.parseLong(x.group(i)), Long.parseLong(y.group(i)));
            if (c != 0) return c;
        }
        return Long.compare(x.group(4) == null ? Long.MAX_VALUE : Long.parseLong(x.group(4)),
                y.group(4) == null ? Long.MAX_VALUE : Long.parseLong(y.group(4)));
    }

    /** The catalog's build for this model and stock version (the chosen Version) is not the image this app downloaded
     *  or prepared for it: that image is never started while the catalog can be read. */
    public boolean imageStale() {
        Detection d = det;
        if (d == null || d.build == null || d.model == null || state("image.sha").isEmpty()) return false;
        return d.model.code.equals(state("model")) && !d.build.sha256.equals(state("image.sha"));
    }

    /** the catalog's build when it is newer than what this app holds for the model: the downloaded or prepared image,
     *  else the Lumen OS Live it installed; null = nothing newer */
    public String newerBuild() {
        Detection d = det;
        if (d == null || d.build == null || d.model == null) return null;
        String have = imageStale() ? state("version") : d.model.code.equals(state("trial.model")) ? state("trial.version") : "";
        return !have.isEmpty() && cmpVersion(d.build.version, have) > 0 ? d.build.version : null;
    }

    /** says why what this app holds is not started: a newer build is out, or the catalog names another one now */
    public void staleNote() {
        String n = newerBuild();
        if (n != null) l.message(Msg.NEWER_BUILD, n);
        else if (imageStale()) l.message(Msg.BUILD_CHANGED, det.build.version);
    }

    /**
     * The Start button: the catalog again first. When it names a newer build (or another one) than the prepared image,
     * nothing starts and the screen offers the newest. Offline with a kept catalog the prepared image may start: the
     * newest cannot be downloaded then (check(true) refuses a build the catalog went back from).
     */
    public boolean startNewest() {
        boolean fresh = refreshCatalog();
        det = detect();
        if (fresh && imageStale() || !fresh && !catalogOffline) {
            if (fresh) staleNote();
            l.step(InstallStep.START, StepStatus.FAILED);
            return false;
        }
        return check(!fresh) && download() && verify() && prepare() && start();
    }

    /** the catalog has a trial build for this model and lists this stock version */
    public boolean canStart() { return det != null && det.ok() && (det.stockRow != null || det.forced); }

    /** the trial may start, installing for good from it is not open for this build and stock version */
    public boolean trialOnly() { return canStart() && handover() != 1; }

    // ------------------------------------------------------------------------------------------------- dump
    /** the stock system info may be made here: on the XGIMI system, not in a trial or on Lumen OS, and only while
     *  "No contact with Lumen servers" is off (it could not be sent) */
    public static boolean dumpAllowed(Detection d) {
        return d != null && !d.noContact && d.verdict != Msg.IN_TRIAL && d.verdict != Msg.ALREADY_LUMEN
                && d.verdict != Msg.APP_UPDATE_OFFERED;
    }

    /** the serial a root probe read (memory only: the Sparks card keeps it for its own hash, it is never sent) */
    public volatile String unitSerial = "";
    static final String SERIAL = "[A-Za-z0-9._-]{4,40}";

    /** The random id of this app's reports (not the serial), made once; also the projector's key on the Sparks board
     *  (lumen-contrib ContribBody.idHash). */
    public String reportInstallId() {
        String id = state("dump.install");
        if (!id.matches("[0-9a-f]{24}")) {
            id = Root.newNonce() + Root.newNonce().substring(0, 8);
            set("dump.install", id);
            saveState();
        }
        return id;
    }

    /** where the stock system info goes, see reportAddresses: the unit's persist.lumen.report.url, the signed catalog's
     *  "reports", the app's default */
    public List<String> dumpUrls(Map<String, String> p) {
        return reportAddresses(currentCatalog(), Props.get(p, "persist.lumen.report.url"), cfg.debugBuild, cfg.dumpUrls);
    }

    /**
     * The addresses of the stock system info, in order. 1. The send ban, first, in every build type and before any
     * address filter: a persist.lumen.report.url that ReportUrl.choose reads as "off" ("off", or any entry that is no
     * https address) means nothing is sent, whatever the signed catalog lists; this is the one rule of every reporter
     * (ro.lumen.report.url), so the filters below can never turn a ban into an address. 2. Else the unit's own addresses
     * (a debug build: any address; a release build: only the ones under a Lumen domain, so a property set on the
     * stock system never sends the info elsewhere). 3. Else the signed catalog's "reports" (the place of
     * ro.lumen.report.url on the XGIMI system; only its addresses under a Lumen domain, ReportUrl.ours: a catalog signed
     * before a server name changed may list one that is no Lumen name). 4. Else the app's default.
     */
    public static List<String> reportAddresses(Catalog cat, String unit, boolean debugBuild, List<String> dflt) {
        String own = unit == null ? "" : unit.trim();
        if (!own.isEmpty() && org.lumen.report.ReportUrl.choose(own, "").isEmpty()) return java.util.Collections.emptyList();
        String image = cat == null ? "" : String.join(" ", org.lumen.report.ReportUrl.ours(cat.reports));
        if (!debugBuild && !own.isEmpty()) {
            own = String.join(" ", org.lumen.report.ReportUrl.ours(Arrays.asList(own.split("[\\s,]+"))));
        }
        return own.isEmpty() && image.isEmpty() ? dflt : org.lumen.report.ReportUrl.choose(own, image);
    }

    /** the stock settings app of this firmware: a known name, else the system app that opens the Settings screen */
    String settingsPackage() {
        for (String k : StockDump.SETTINGS_APPS) if (host.app(k) != null) return k;
        String s = host.settingsActivityPackage();
        return s == null || !s.matches("[a-z][a-z0-9_]*(\\.[a-z0-9_]+){1,7}") || s.startsWith("org.lumen.") ? "" : s;
    }

    File dumpZip() { return new File(new File(dir, "dump"), "lumen-dump.zip"); }

    /** a zip made before that did not go out yet and may go on: the same file (size and sha256), not too old */
    boolean dumpPending(File zip) {
        String up = state("dump.upload");
        if (!up.matches("[0-9a-f]{32}") || !zip.isFile() || zip.length() != parseLong(state("dump.size"))) return false;
        if (System.currentTimeMillis() - parseLong(state("dump.made")) > cfg.dumpKeepMs) return false;
        try {
            return org.lumen.report.PartUpload.sha256(zip).equals(state("dump.sha"));
        } catch (IOException e) {
            return false;
        }
    }

    void dumpForget(File zip) {
        for (String k : new String[] { "dump.upload", "dump.size", "dump.made", "dump.sha", "dump.unit", "dump.serial", "dump.choked" }) set(k, "");
        saveState();
        zip.delete();
    }

    /**
     * The stock system info (a few MB, up to about 25 MB for a firmware the catalog does not know): the stock settings app's APK files, what the app reads itself
     * (Host.facts), the read-only root commands of the script's dump table (when the root route answers), personal
     * data removed (StockDump), sent in parts to our report server (PartUpload). A zip that did not go out stays in the
     * app's dir with its upload id, and the next press goes on where the upload stopped (also after a restart of the
     * app or the projector). Writes nothing outside the app's own dirs. The report code is kept as state dump.code.
     */
    public boolean dump() {
        // "No contact with Lumen servers": nothing is collected or sent (a zip kept from before stays for a later press)
        if (noContact()) {
            l.log("stock system info not sent: no contact with Lumen servers");
            l.message(Msg.NO_CONTACT);
            return false;
        }
        // the model code and stock version as the catalog says to read them (the projector's row, else its maker's)
        Map<String, String> p = host.props();
        Detection dd = det != null ? det : detect();
        String code = dd.code, stock = dd.stock;
        File zip = dumpZip();
        if (dumpPending(zip)) {
            l.message(Msg.DUMP_RESUMING, mb(zip.length()));
        } else {
            dumpForget(zip);
            long free = host.freeBytes(dir);
            if (free < cfg.dumpSpaceBytes) {
                l.message(Msg.DUMP_NO_SPACE, mb(free), mb(cfg.dumpSpaceBytes));
                return false;
            }
            if (!dumpCollect(zip, p, code, stock)) return false;
        }
        long total = zip.length();
        if (noContact()) {   // turned on while the info was collected: kept for a later press, nothing sent
            l.message(Msg.NO_CONTACT);
            return false;
        }
        l.message(Msg.DUMP_SENDING, "0", mb(total));
        org.lumen.report.PartUpload u = new org.lumen.report.PartUpload(reportInstallId(), stock, code.toLowerCase(Locale.ROOT),
                "dump", state("dump.unit"), cfg.allowLocalHttp, this::noContact);
        boolean choked = "1".equals(state("dump.choked"));
        long[] shown = { -1 };
        Rate rate = new Rate();
        try {
            String got = u.send(dumpUrls(p), zip, state("dump.upload"), choked, (sent, t) -> {
                long sp = rate.at(System.currentTimeMillis(), sent);
                if (sent >> 20 != shown[0]) {
                    shown[0] = sent >> 20;
                    l.message(Msg.DUMP_SENDING, String.valueOf(sent >> 20), mb(t));
                }
                l.progress(null, sent, t, sp);
                return !stop;
            });
            set("dump.code", got);
            dumpForget(zip);
            l.log("dump sent: " + got + " (" + total + " B)");
            l.message(Msg.DUMP_SENT, got);
            return true;
        } catch (org.lumen.report.PartUpload.Failed e) {
            if (e.noContact) {   // turned on during the upload: nothing more was sent, the zip and its upload id stay for a later press
                set("dump.choked", u.choked() ? "1" : "");
                saveState();
                l.log("dump stopped: no contact with Lumen servers (kept to go on)");
                l.message(Msg.NO_CONTACT);
                return false;
            }
            String why = e.getMessage() == null ? e.toString() : e.getMessage();
            l.log("dump not sent: " + why + (e.retry ? " (kept to go on)" : ""));
            if (e.retry) {
                set("dump.choked", u.choked() ? "1" : "");
                saveState();
                l.message(Msg.DUMP_PAUSED, why);
            } else {
                dumpForget(zip);
                l.message(Msg.DUMP_FAILED, why);
            }
            return false;
        } catch (IOException e) {
            // stopped (Pause, the app closed) or the zip could not be read: kept, the next press goes on
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            set("dump.choked", u.choked() ? "1" : "");
            saveState();
            l.log("dump stopped: " + why);
            l.message(Msg.DUMP_PAUSED, why);
            return false;
        }
    }

    /** The speed of an upload for the minutes left: bytes per second over the last WINDOW_MS (0 until MIN_MS passed,
     *  a resumed upload counts from its first answer, not from zero). */
    public static final class Rate {
        public static final long WINDOW_MS = 20_000, MIN_MS = 3_000;
        private final java.util.ArrayDeque<long[]> seen = new java.util.ArrayDeque<>();

        public long at(long now, long sent) {
            seen.addLast(new long[] { now, sent });
            while (seen.size() > 2 && now - seen.peekFirst()[0] > WINDOW_MS) seen.pollFirst();
            long[] first = seen.peekFirst();
            long ms = now - first[0];
            return ms < MIN_MS ? 0 : (sent - first[1]) * 1000 / ms;
        }
    }

    /** the signed catalog lists this model's stock version (as a build's base or refused): the base has this firmware's
     *  files already, so the stock settings app is not sent again (the same file on every unit of a firmware) */
    boolean stockKnown() {
        if (det == null || det.model == null || det.stock.isEmpty()) return false;
        if (det.model.refused.containsKey(det.stock)) return true;
        for (String v : det.model.stockVersions()) if (v.equalsIgnoreCase(det.stock)) return true;
        for (String v : det.model.refused.keySet()) if (v.equalsIgnoreCase(det.stock)) return true;
        return false;
    }

    /** makes the zip and keeps its upload state; false (said why) when it could not be made */
    private boolean dumpCollect(File zip, Map<String, String> p, String code, String stock) {
        l.message(Msg.DUMP_COLLECTING);
        List<StockDump.Item> items = new ArrayList<>();
        for (String[] f : host.facts()) items.add(StockDump.Item.text("app/" + f[0], f[1]));
        String spkg = settingsPackage();
        long apks = 0;
        boolean known = stockKnown();
        for (File f : spkg.isEmpty() ? java.util.Collections.<File>emptyList() : host.apkFiles(spkg)) {
            // a firmware the base does not have: its code and texts without pictures, videos and large libraries
            if (!known) items.add(StockDump.Item.slim("apk/" + spkg + "/" + StockDump.slimName(f.getName()), f));
            apks += f.length();
        }
        Root.Job job = new Root.Job("dump", Root.newNonce());
        if (!spkg.isEmpty()) job.put("SETTINGS_PKG", spkg);
        Root.Result r = det == null || dumpAllowed(det) ? runRoot(job, cfg.dumpTimeoutMs) : null;
        boolean rooted = r != null && r.done;
        // the script names its folder first: a job that did not end in time still gives what it wrote so far
        boolean partial = !rooted && r != null && r.started && !r.failed && !r.kv("dump_dir").isEmpty();
        File rd = rooted || partial ? new File(r.kv("dump_dir")) : null;
        Map<String, String> all = new java.util.HashMap<>(p);
        String settingsText = "";
        int[] ran = { -1, 0 };
        if (rd != null && rd.isDirectory() && under(rd, dir)) {
            File[] list = rd.listFiles();
            if (list != null) {
                Arrays.sort(list);
                for (File f : list) {
                    String n = f.getName();
                    if (!f.isFile() || !n.matches("[a-z0-9_]+\\.txt")) continue;
                    items.add(StockDump.Item.textFile("root/" + n, f));
                    try {   // root's getprop sees what an app may not (the serial): its values feed the Scrubber too
                        if (n.equals("getprop.txt")) all.putAll(Props.parse(StockDump.read(f, 8 << 20)));
                        if (n.equals("settings.txt")) settingsText = StockDump.read(f, 8 << 20);
                        if (n.equals("commands.txt")) ran[0] = rootLines(StockDump.read(f, 1 << 20), "^[a-z0-9_]+ rc=-?[0-9]+ .*");
                        if (n.equals("errors.txt")) ran[1] = rootLines(StockDump.read(f, 1 << 20), "^[a-z0-9_]+ rc=-?[0-9]+: .*");
                    } catch (IOException e) {
                        l.log("dump: " + n + ": " + e.getMessage());
                    }
                }
            }
        } else {
            l.message(Msg.DUMP_NO_ROOT);
            if (r != null) l.log("dump: root part not made (" + (r.failed ? r.failCode + " " + r.failDetail : "no answer") + ")");
        }
        if (partial) l.log("dump: the root job did not end in " + cfg.dumpTimeoutMs / 1000 + " s, " + Math.max(ran[0], 0) + " commands kept");
        // what the app saw of the root job, always: an empty or missing root part carries its reason
        items.add(StockDump.Item.text("app/root_job.txt", rootJobText(r, rooted, partial)));
        String serial = Props.get(all, "ro.serialno");
        if (serial.isEmpty()) serial = Props.get(all, "ro.boot.serialno");
        StringBuilder sum = new StringBuilder("Lumen Installer stock system info (format 2)\n");
        sum.append("model: ").append(code).append('\n').append("board: ").append(Props.get(p, "ro.boot.hardware")).append('\n')
                .append("stock: ").append(stock).append('\n').append("product: ").append(det == null || det.model == null || det.model.productProp == null ? ""
                        : Props.get(p, det.model.productProp)).append('\n')
                .append("installer: ").append(cfg.appVersion).append('\n')
                .append("verdict: ").append(det == null ? "-" : det.verdict).append('\n')
                .append("catalog: ").append(det == null ? 0 : det.catalogSerial).append('\n')
                .append("root: ").append(rooted ? "yes" : partial ? "partial (the job did not end in time)" : "no").append('\n')
                .append("root commands: ").append(ran[0] < 0 ? "-" : ran[0] + " run, " + ran[1] + " failed or empty (root/errors.txt)").append('\n')
                .append("settings app: ").append(spkg.isEmpty() ? "-" : spkg).append(" (").append(apks).append(" bytes, ")
                .append(spkg.isEmpty() ? "-" : known ? "not sent: the catalog knows this firmware" : "sent without media").append(")\n")
                .append("made: ").append(day(System.currentTimeMillis() / 1000)).append('\n')
                .append("files: ").append(items.size()).append('\n');
        try {
            org.lumen.report.Scrubber sc = StockDump.scrubber(all, serial);
            StockDump.settingLiterals(sc, settingsText);
            StockDump.Result res = StockDump.write(zip, sum.toString(), items, sc);
            for (String left : res.left) l.log("dump: left out " + left);
            set("dump.upload", org.lumen.report.PartUpload.newUploadId());
            set("dump.size", String.valueOf(zip.length()));
            set("dump.made", String.valueOf(System.currentTimeMillis()));
            set("dump.sha", org.lumen.report.PartUpload.sha256(zip));
            // the projector of the dump for the counter: its unit (lumen-privacy UnitId), never the serial
            set("dump.unit", org.lumen.privacy.UnitId.of(serial));
            set("dump.serial", "");
            set("dump.choked", "");
            saveState();
            l.log("dump made: " + res.files + " files, " + zip.length() + " B");
            return true;
        } catch (IOException e) {
            String why = e.getMessage() == null ? e.toString() : e.getMessage();
            l.log("dump not made: " + why);
            l.message(Msg.DUMP_FAILED, why);
            zip.delete();
            return false;
        } finally {
            if (rd != null && under(rd, dir)) deleteTree(rd);
        }
    }

    /** lines of a root list file that match the pattern (commands.txt: one per table line, errors.txt: one per failure) */
    static int rootLines(String text, String pattern) {
        int n = 0;
        for (String line : text.split("\n")) if (line.matches(pattern)) n++;
        return n;
    }

    /** the root job as the app saw it: started, how it ended, its KV and LOG lines (app/root_job.txt of the dump) */
    static String rootJobText(Root.Result r, boolean rooted, boolean partial) {
        StringBuilder b = new StringBuilder("root job: dump\n");
        if (r == null) return b.append("not run: no root route on this system\n").toString();
        b.append("started: ").append(r.started ? "yes" : "no (no answer from the root route)").append('\n');
        b.append("ended: ").append(rooted ? "done" : r.failed ? "failed " + r.failCode + " " + r.failDetail
                : partial ? "no end in time, the files so far are kept" : "no end").append('\n');
        for (Map.Entry<String, String> e : r.kv.entrySet()) b.append("KV ").append(e.getKey()).append('=').append(e.getValue()).append('\n');
        for (String line : r.log) b.append("LOG ").append(line).append('\n');
        return b.toString();
    }

    static boolean under(File f, File root) {
        try {
            return f.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private static void deleteTree(File f) {
        File[] in = f.listFiles();
        if (in != null) for (File c : in) deleteTree(c);
        f.delete();
    }

    // ------------------------------------------------------------------------------------------------- start
    /** The only step that writes outside the app: the trial goes into /data/gsi and one boot is armed. */
    public boolean start() {
        l.step(InstallStep.START, StepStatus.RUNNING);
        if (det == null || !det.ok()) return fail(InstallStep.START, Msg.NOT_READY);
        if (!canStart()) return fail(InstallStep.START, Msg.NOT_READY);
        if (!prepared()) return fail(InstallStep.START, Msg.NOT_READY);
        // in place of the installed trial (the check planned it): its userdata stays, so none is made or needed
        boolean inPlace = keeping;
        long total = imageSize + Long.parseLong(state("tail.size"));
        long superB = parseLong(state("super.kib")) * 1024;
        long need = total + (inPlace ? 0 : cfg.userdataBytes) + ("1".equals(state("virtual_ab")) ? superB : 0) + cfg.marginBytes;
        Root.Job j = withChoice(new Root.Job(inPlace ? "replace" : "install", Root.newNonce()))
                .put("IMG", imageFile().getAbsolutePath())
                .put("TAIL", tailFile().getAbsolutePath())
                .put("IMG_SIZE", String.valueOf(imageSize))
                .put("TAIL_SIZE", state("tail.size"))
                .put("TOTAL", String.valueOf(total))
                .put("USERDATA", String.valueOf(cfg.userdataBytes))
                .put("IMG_SHA", imageSha)
                .put("TAIL_SHA", state("tail.sha"))
                .put("NEED_KIB", String.valueOf(need / 1024))
                .put("MODEL", det.model.code);
        Root.Result r = runRoot(j, cfg.rootTimeoutMs);
        if (r == null) return fail(InstallStep.START, Msg.ROOT_UNAVAILABLE);
        if (!r.done) return fail(InstallStep.START, "1".equals(r.kv("trial_left")) ? Msg.START_FAILED_LEFT : Msg.START_FAILED, startWhy(r));
        keeping = false;
        set("trial.version", version);
        set("trial.model", det.model.code);
        saveState();
        trial = TrialState.OURS;
        // the trial has its own copy now: free the /data the download took
        forgetImage();
        l.message(Msg.STARTED);
        l.step(InstallStep.START, StepStatus.DONE);
        return true;
    }

    /** Arm the installed trial for one more boot (gsi_tool enable --single-boot). */
    public boolean enableAgain() {
        l.step(InstallStep.START, StepStatus.RUNNING);
        // the installed Lumen OS Live starts again only while the catalog names nothing newer (offline: it may)
        if (refreshCatalog()) {
            det = detect();
            if (newerBuild() != null) {
                staleNote();
                l.step(InstallStep.START, StepStatus.FAILED);
                return false;
            }
        }
        if (det == null || det.model == null || !canStart()) return fail(InstallStep.START, Msg.NOT_READY);
        // only a trial this app installed for this model (never another one)
        if (state("trial.version").isEmpty() || !det.model.code.equals(state("trial.model"))) return fail(InstallStep.START, Msg.NOT_READY);
        Root.Result r = runRoot(withChoice(new Root.Job("enable", Root.newNonce())).put("MODEL", det.model.code), cfg.probeTimeoutMs);
        if (r == null) return fail(InstallStep.START, Msg.ROOT_UNAVAILABLE);
        if (!r.done) return fail(InstallStep.START, Msg.START_FAILED, startWhy(r));
        l.message(Msg.STARTED);
        l.step(InstallStep.START, StepStatus.DONE);
        return true;
    }

    public boolean removeTrial() {
        Root.Result r = runRoot(new Root.Job("remove", Root.newNonce()), cfg.probeTimeoutMs);
        if (r == null) { l.message(Msg.ROOT_UNAVAILABLE); return false; }
        if (!r.done) { l.message(Msg.REMOVE_FAILED, r.failCode); return false; }
        st.remove("trial.version");
        st.remove("trial.model");
        saveState();
        trial = TrialState.NONE;
        l.message(Msg.REMOVED);
        return true;
    }

    /**
     * Prepare the new Lumen OS Live in place of the installed one. Its userdata (the apps and settings made in Lumen OS
     * Live) stays when the stock trial tool can write the new system alone (Keep.YES: check, download, verify, prepare,
     * then the root job replace). Otherwise the old one is removed and the new one installed fresh, but only when the
     * user read that the data goes (eraseOk: the confirmation said so); without that nothing is removed and the screen
     * asks with the reason ({@link #keep}).
     */
    public boolean replaceTrial(boolean eraseOk) {
        if (check(false, true)) return download() && verify() && prepare() && start();
        Keep k = keep;
        // the check failed for another reason (network, catalog, root, a trial of another app): said, nothing removed
        if (k == null || k == Keep.YES || trial != TrialState.OURS) return false;
        if (!eraseOk) return fail(InstallStep.CHECK, Msg.REPLACE_ERASES);
        l.log("the apps and settings of Lumen OS Live go (" + k + "), the user agreed");
        return removeTrial() && prepareAll() && start();
    }

    /** What the request of Lumen OS Live means here (judgeNext). */
    public enum Next {
        /** no request (or none readable) */
        NONE,
        /** a request without a version of ours */
        BAD,
        /** written by a Lumen OS Live of other models than this projector */
        OTHER_MODEL,
        /** this app installed no Lumen OS Live for this model (another way did, or it was removed) */
        NOT_OURS,
        /** not newer than the installed Lumen OS Live */
        STALE,
        /** the signed catalog does not name that build for this model (any more) */
        NOT_IN_CATALOG,
        /** that build replaces the installed Lumen OS Live, its apps and settings kept */
        OK
    }

    /** version, models: the request's lines; code: this projector's model; trialModel / trialVersion: what this app
     *  installed; m: this model's catalog entry (null: none) */
    public static Next judgeNext(String version, String models, String code, String trialModel, String trialVersion, Catalog.Entry m) {
        if (version == null || version.isEmpty()) return Next.NONE;
        if (!VERSION.matcher(version).matches()) return Next.BAD;
        if (code == null || code.isEmpty() || models == null || !Arrays.asList(models.split(",")).contains(code)) return Next.OTHER_MODEL;
        if (trialVersion == null || trialVersion.isEmpty() || !code.equals(trialModel)) return Next.NOT_OURS;
        if (!VERSION.matcher(trialVersion).matches() || cmpVersion(version, trialVersion) <= 0) return Next.STALE;
        return nextBuild(m, version) == null ? Next.NOT_IN_CATALOG : Next.OK;
    }

    /** the trial build of this version in the entry, null when there is none */
    static Catalog.Build nextBuild(Catalog.Entry m, String version) {
        if (m == null) return null;
        for (Catalog.Build b : m.builds) if (b.trial && b.version.equals(version)) return b;
        return null;
    }

    /**
     * The request Lumen OS Live left for this system (its update screen's "Restart and reinstall": release/ota/image/
     * lumen_ota.sh next wrote /metadata/lumen_live_next): read and removed by the root job next, which also brings
     * this app's screen up (show: package/activity, so the user sees what follows), then judged. OK: the channel of
     * that build is chosen (the request names a beta or a stable build) and the caller replaces the installed Lumen
     * OS Live keeping its data (replaceTrial(false): nothing is erased without the user's word).
     */
    public Next liveNext(String show) {
        if (det == null) detect();
        Root.Job j = new Root.Job("next", Root.newNonce());
        if (show != null && !show.isEmpty()) j.put("SHOW", show);
        Root.Result r = runRoot(j, cfg.probeTimeoutMs);
        if (r == null || !r.done) return Next.NONE;
        String v = r.kv("next_version");
        if (v == null || v.isEmpty()) return Next.NONE;
        refreshCatalog();
        Detection d = detect();
        Next n = judgeNext(v, r.kv("next_models"), d.model == null ? "" : d.model.code, state("trial.model"),
                state("trial.version"), d.model);
        l.log("Lumen OS Live asked for " + v + ": " + n);
        if (n != Next.OK) return n;
        Catalog.Build b = nextBuild(d.model, v);
        if (b.channel != channel()) setChannel(b.channel);
        d = detect();
        if (d.build == null || !v.equals(d.build.version)) {
            l.log("the catalog's " + channel() + " build is " + (d.build == null ? "none" : d.build.version) + ", not " + v);
            return Next.NOT_IN_CATALOG;
        }
        l.message(Msg.NEXT_ASKED, v);
        return n;
    }

    /** Restart (only from the Restart button). The projector goes down within seconds of the request, so this returns
     *  only when it did not: the reason is on the screen and the button is offered again. */
    public void reboot() {
        l.message(Msg.REBOOTING);
        livePing();
        Root.Result r = runRoot(new Root.Job("reboot", Root.newNonce()), cfg.rebootWaitMs);
        if (r == null || !r.started) { l.message(Msg.ROOT_UNAVAILABLE); return; }
        if (r.done) sleep(cfg.rebootWaitMs);
        l.log("restart: " + (r.done ? "still running after " + cfg.rebootWaitMs + " ms" : r.failCode.isEmpty() ? "no answer" : r.failCode));
        l.message(Msg.REBOOT_FAILED);
    }

    /**
     * The one statistics ping of this app (lumen-stats Ping.EVENT_LIVE_PREPARE): right before the restart into Lumen
     * OS Live that the user asked for, with a trial of ours armed. The screen says that it is sent. The body carries the unit
     * (lumen-privacy UnitId of the serial the root check read), never the serial; a failure never stops the restart.
     */
    void livePing() {
        String version = state("trial.version"), model = state("trial.model");
        if (version.isEmpty() || model.isEmpty()) return;
        // "No contact with Lumen servers": LivePing asks the switch before each address, nothing goes while it is on
        boolean sent = LivePing.send(cfg.statsUrls, org.lumen.stats.Ping.EVENT_LIVE_PREPARE, org.lumen.privacy.UnitId.of(unitSerial),
                model, version, cfg.allowLocalHttp, this::noContact);
        l.log("statistics: " + (sent ? "sent" : "not sent"));
    }

    // ------------------------------------------------------------------------------------------------- app update
    /** the app update's file, in the app's own dir (deleted after the install) */
    File appApk() { return new File(dir, "app-update.apk"); }

    /** the package of the last app update that went in ("" = none yet) */
    public String updatedPkg = "";

    /**
     * An installed Lumen OS whose app the catalog updates (its own update app refuses every install): a fresh catalog,
     * the file (resumable), its sha256, then the file must be that app at that version, signed by the catalog's
     * certificate exactly like the installed app; only then the system installer, which asks the user. Root is never
     * used and nothing outside the app's own dir is written before the user confirms on the system screen.
     */
    public boolean updateApp() {
        l.step(InstallStep.CHECK, StepStatus.RUNNING);
        if (!refreshCatalog()) {
            l.step(InstallStep.CHECK, StepStatus.FAILED);
            det = detect();
            return false;
        }
        Detection d = detect();
        Catalog.AppUpdate u = d.appUpdate;
        if (u == null) return fail(InstallStep.CHECK, d.verdict, d.args);
        l.step(InstallStep.CHECK, StepStatus.DONE);

        l.step(InstallStep.DOWNLOAD, StepStatus.RUNNING);
        File f = appApk();
        if (!u.sha256.equals(state("app.sha"))) {   // another file than the one a pause kept
            ParallelDownload.discard(f);
            set("app.sha", u.sha256);
            saveState();
        }
        String last;
        try {
            last = fetch(InstallStep.DOWNLOAD, u.apk, f, u.size, u.sha256);
        } catch (Bytes.Stopped e) {
            return stopped(InstallStep.DOWNLOAD);
        }
        if (last != null) return fail(InstallStep.DOWNLOAD, Msg.DOWNLOAD_INTERRUPTED, last);
        l.message(Msg.DOWNLOADED, mb(u.size));
        l.step(InstallStep.DOWNLOAD, StepStatus.DONE);

        l.step(InstallStep.VERIFY, StepStatus.RUNNING);
        String got;
        try {
            got = Bytes.sha256File(f, null, stopper);
        } catch (Bytes.Stopped e) {
            return stopped(InstallStep.VERIFY);
        } catch (IOException e) {
            return fail(InstallStep.VERIFY, Msg.ERROR, e.getMessage());
        }
        if (!got.equals(u.sha256)) {
            l.log("sha256 " + got + " != " + u.sha256);
            f.delete();
            return fail(InstallStep.VERIFY, Msg.SHA_MISMATCH);
        }
        l.message(Msg.VERIFIED);
        l.step(InstallStep.VERIFY, StepStatus.DONE);

        l.step(InstallStep.PREPARE, StepStatus.RUNNING);
        String why = appMismatch(u, host.appFile(f), host.app(u.pkg));
        if (why != null) {
            f.delete();
            return fail(InstallStep.PREPARE, Msg.APP_UPDATE_BAD, why);
        }
        l.step(InstallStep.PREPARE, StepStatus.DONE);

        l.step(InstallStep.START, StepStatus.RUNNING);
        l.message(Msg.APP_UPDATE_CONFIRM);
        String r = host.installApp(f, new Host.LineSink() {
            @Override public void line(String s) { l.log(s); }
        }, cfg.appInstallTimeoutMs);
        f.delete();
        Host.App now = host.app(u.pkg);
        if (!"ok".equals(r)) return fail(InstallStep.START, Msg.APP_UPDATE_FAILED, r);
        if (now == null || now.versionCode != u.versionCode) {
            return fail(InstallStep.START, Msg.APP_UPDATE_FAILED, "version " + (now == null ? "none" : String.valueOf(now.versionCode)));
        }
        updatedPkg = u.pkg;
        l.message(Msg.APP_UPDATED);
        l.step(InstallStep.START, StepStatus.DONE);
        det = detect();
        return true;
    }

    /** null when the file is the catalog's app: its package and version, signed by the catalog's certificate and by
     *  exactly the installed app's certificates, over an older installed version; else why not */
    static String appMismatch(Catalog.AppUpdate u, Host.App file, Host.App have) {
        if (file == null) return "not an app";
        if (!u.pkg.equals(file.pkg)) return "package " + file.pkg;
        if (file.versionCode != u.versionCode) return "version " + file.versionCode;
        if (!java.util.Arrays.asList(file.signers.split(",")).contains(u.signer)) return "not signed by the catalog's certificate";
        if (have == null) return "not installed";
        if (have.versionCode >= u.versionCode) return "installed " + have.versionCode;
        if (!file.signers.equals(have.signers)) return "signed by another certificate than the installed app";
        return null;
    }

    // ------------------------------------------------------------------------------------------------- helpers
    private Root.Result runRoot(Root.Job j, long timeout) {
        return runRoot(j, timeout, l::log);
    }

    private Root.Result runRoot(Root.Job j, long timeout, Host.LineSink sink) {
        // the projector's stock system as the catalog describes it: its root route, the property its model code is in,
        // the properties and file of the product and config checks of its row
        Detection d = det != null ? det : detect();
        if (d != null) {
            j.route = d.route;
            if (d.codeProp != null) j.put("MODEL_PROP", d.codeProp);
            Catalog.Entry m = d.model;
            if (m != null && m.productProp != null) j.put("PRODUCT_PROP", m.productProp);
            if (m != null && m.configCheck && m.configFile != null) j.put("CONFIG_FILE", m.configFile);
            if (m != null && m.start != null && !jump(j, m.start)) return null;
        }
        try {
            return host.root(j, sink, timeout);
        } catch (IOException e) {
            l.log("root: " + e.getMessage());
            return null;
        }
    }

    /** What the root script needs to start a trial here ({@link Catalog.Start}); its module comes with the first job. False: it could not be had. */
    private boolean jump(Root.Job j, Catalog.Start s) {
        File f = new File(dir, "jump.ko");
        try {
            if (f.length() != s.size || !s.sha256.equals(Bytes.sha256Hex(Bytes.readFile(f, (int) s.size)))) {
                byte[] b = http.fetch(s.module, (int) s.size);
                if (b.length != s.size || !s.sha256.equals(Bytes.sha256Hex(b))) throw new IOException("another file at " + s.module);
                Bytes.writeFile(f, b);
            }
        } catch (IOException e) {
            l.log("the start module: " + e.getMessage());
            return false;
        }
        j.put("JUMP_MODULE", f.getPath()).put("JUMP_SHA", s.sha256).put("JUMP_ARGS", s.args).put("JUMP_KERNELS", s.kernels).put("JUMP_KEEP", s.keep).put("JUMP_META", s.metadata);
        return true;
    }

    /** route: the job's root route; the stock debugging over the network that did not answer has its own text (what to
     *  turn on) */
    static Msg rootMsg(Root.Result r, Catalog.Route route) {
        if (!r.started) return route != null && Catalog.ROUTE_ADB.equals(route.route) ? Msg.ROOT_DEBUG_UNAVAILABLE : Msg.ROOT_UNAVAILABLE;
        if (!r.failed) return Msg.ROOT_TIMEOUT;
        return Msg.ROOT_FAILED;
    }

    static String[] rootArgs(Root.Result r) {
        if (!r.started || !r.failed) return new String[0];
        return new String[] { r.failCode + (r.failDetail.isEmpty() ? "" : " " + r.failDetail) };
    }

    /** What START_FAILED says in its brackets: the word of the root script and, when the stock trial tool failed, the last thing it said, short: a
     *  photo of the screen then names the reason. */
    static String startWhy(Root.Result r) {
        if (r.failCode.isEmpty()) return "timeout";
        String d = r.failCode.startsWith("gsi") ? r.failDetail.replaceAll("[^ -~]", "").trim() : "";
        return r.failCode + (d.isEmpty() ? "" : ": " + (d.length() > START_WHY ? d.substring(0, START_WHY).trim() + "..." : d));
    }

    static final int START_WHY = 120;

    public static long parseLongSafe(String s) { return parseLong(s); }

    static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return 0; }
    }

    static String join(List<String> l) {
        StringBuilder b = new StringBuilder();
        for (String s : l) { if (b.length() > 0) b.append(", "); b.append(s); }
        return b.toString();
    }

    public static String gb(long bytes) { return String.format(Locale.ROOT, "%.1f", bytes / (double) (1L << 30)); }

    public static String mb(long bytes) { return String.valueOf((bytes + (1 << 20) - 1) >> 20); }

    private void sleep(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (!stop && System.currentTimeMillis() < end) {
            try { Thread.sleep(Math.min(200, Math.max(1, end - System.currentTimeMillis()))); } catch (InterruptedException e) { return; }
        }
    }
}
