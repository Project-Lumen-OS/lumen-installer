// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer;

import android.content.Context;

import org.lumen.installer.core.Host;
import org.lumen.installer.core.Root;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * DEMO ONLY (test/emu/build_demo.sh puts this file in place of the real AndroidHost in a throw-away copy of the app,
 * for the Android emulator): a stock Z9X HB as far as the app can tell, with a simulated root side. The network,
 * the download, the verification and the AVB footer are the real code against the real GitHub. Never in the app.
 */
final class AndroidHost implements Host {
    private final Context c;

    AndroidHost(Context c) { this.c = c.getApplicationContext(); }

    @Override public Map<String, String> props() {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("ro.boot.xgimi.modelname", "G0130");
        p.put("ro.boot.hardware", "mt9660");
        p.put("ro.vendor.build.version.incremental", "v6.16.24");
        p.put("ro.boot.verifiedbootstate", "orange");
        p.put("ro.virtual_ab.enabled", "true");
        // demo only: key=value lines in the app's own folder (adb push to /sdcard/Android/data/org.lumen.installer/
        // files/demo.props) stand in for another projector, e.g. ro.boot.xgimi.modelname=G0155
        try {
            File f = new File(c.getExternalFilesDir(null), "demo.props");
            if (f.isFile()) {
                for (String l : new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8").split("\n")) {
                    int i = l.indexOf('=');
                    if (i > 0) p.put(l.substring(0, i).trim(), l.substring(i + 1).trim());
                }
            }
        } catch (Exception ignored) {
            // the HB defaults
        }
        return p;
    }

    @Override public File workDir() { return c.getFilesDir(); }

    /** a stock system: no "No contact with Lumen servers" setting there */
    @Override public boolean noContact() { return false; }

    @Override public long freeBytes(File dir) { return 40L << 30; }

    @Override public Root.Result root(Root.Job job, LineSink sink, long timeoutMs) throws IOException {
        StringBuilder s = new StringBuilder("LUMENINST_START " + job.nonce + "\n");
        if ("probe".equals(job.action)) {
            String model = props().get("ro.boot.xgimi.modelname");
            s.append("KV model=" + model + "\nKV product=" + ("G0082".equals(model) ? "Product_dapeng" : "Product_dapengse") + "\nKV model_config=1\nKV gsi_tool=1\nKV metadata_gsi=1\nKV dsu_running=0\nKV dsu_installed=0\nKV ota_pending=0\n")
             .append("KV virtual_ab=1\nKV data_free_kib=41943040\nKV super_kib=3383296\nLOG gsi_tool: normal (demo)\n");
            for (String l : job.conf().split("\n")) {
                if (!l.startsWith("IMG=")) continue;
                File f = new File(l.substring(4));
                s.append("KV img_path=").append(f.getPath()).append("\nKV img_readable=").append(f.canRead() ? "1" : "0").append('\n');
            }
        } else {
            s.append("LOG demo: ").append(job.action).append(" simulated\n");
            try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
        }
        s.append("LUMENINST_DONE ").append(job.nonce).append('\n');
        Root.Result r = Root.parse(s.toString(), job.nonce);
        for (String l : r.log) sink.line(l);
        return r;
    }
}
