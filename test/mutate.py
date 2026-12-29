#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
"""mutate.py: mutants of Lumen Installer (the model-free design, the signature chain, the early word on what a stock
update left); every one must turn the host tests red.

    python3 test/mutate.py [-j N] [NAME ...]        MUT_TIMEOUT=seconds per run (default 900)

Each mutant changes one line of the app (Java, the root script or a shared part) in a copy of the repository in a
scratch folder, runs test/run.sh there and counts it KILLED when LiTests reports a failure.
First the same copy runs once without a change: when that baseline is not green, no mutant is judged (exit 2).
A mutant whose text is not found, or whose copy does not compile, is an ERROR (the mutant or the harness is wrong, a
compile failure is never a kill). Exit 0 only when every mutant is killed. The scratch folders are deleted after each run.
"""
import os
import re
import shutil
import subprocess
import sys
import tempfile
from concurrent.futures import ThreadPoolExecutor

APP = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CORE = "src/org/lumen/installer/core/"
SH, JM = "assets/lumen_installer.sh", "assets/lumen_jump.sh"
SU, E, R = CORE + "StockUpdate.java", CORE + "Engine.java", CORE + "Release.java"
G, TK = CORE + "ActionGate.java", CORE + "Task.java"
MA, WS = "src/org/lumen/installer/MainActivity.java", "src/org/lumen/installer/WorkService.java"
# the state of a stock update, shared with the installer inside the trial (COPIES.tsv)
USM = "src/org/lumen/snapshot/UpdateState.java"

# name, file, old text, new text: what the mutant breaks
MUTANTS = [
    # the Sparks report and card (2026-11-23): python3 test/mutate.py $(grep -o '"ux_[a-z_]*"' test/mutate.py | tr -d '"')
    ("ux_slim_keeps_pictures", CORE + "StockDump.java", '"(?i).*\\\\.(png|webp|', '"(?i).*\\\\.(webp|'),
    ("ux_slim_keeps_signature", CORE + "StockDump.java", 'return name.startsWith("META-INF/") || ', "return "),
    ("ux_slim_keeps_big_libs", CORE + "StockDump.java", '|| (name.startsWith("lib/") && size > LIB_MAX);', ";"),
    ("ux_slim_unlisted", CORE + "StockDump.java", "left.append(e.getName()).append(' ').append(e.getSize())", "left.append(' ').append(e.getSize())"),
    ("ux_slim_temp_kept", CORE + "StockDump.java", "                        tmp.delete();\n", ""),
    ("ux_apk_for_known_firmware", E, "if (!known) items.add(StockDump.Item.slim(", "if (true) items.add(StockDump.Item.slim("),
    ("ux_apk_never", E, "if (!known) items.add(StockDump.Item.slim(", "if (false) items.add(StockDump.Item.slim("),
    ("ux_known_by_stock_list", E, "for (String v : det.model.stockVersions()) if (v.equalsIgnoreCase(det.stock)) return true;", ""),
    ("ux_probe_no_serial", SH, '  kv serial "$(prop ro.serialno)"\n', ""),
    ("ux_engine_no_serial", E, '&& !sn.equals("unknown")) unitSerial = sn;', '&& !sn.equals("unknown")) unitSerial = "";'),
    # privacy: the statistics choice to Lumen OS Live, the one Live ping, the unit only
    ("priv_choice_saved", SH, "  log_cmd gsi_tool status\n  kv armed 1\n  carry_save\n  choice_save\n", "  log_cmd gsi_tool status\n  kv armed 1\n  carry_save\n"),
    ("priv_choice_value", SH, "printf 'LUMEN-CHOICE-V1\\nstats=%s\\n' \"$J_STATS\"", "printf 'LUMEN-CHOICE-V1\\nstats=1\\n'"),
    ("priv_choice_only_01", SH, '  case "${J_STATS:-}" in 0|1) ;; *) kv choice none; return 0 ;; esac\n', ""),
    ("priv_job_stats", E, 'withChoice(new Root.Job(inPlace ? "replace" : "install", Root.newNonce()))', 'new Root.Job(inPlace ? "replace" : "install", Root.newNonce())'),
    ("priv_ping_sent", E, "        l.message(Msg.REBOOTING);\n        livePing();\n", "        l.message(Msg.REBOOTING);\n"),
    ("priv_ping_unit", E, "org.lumen.privacy.UnitId.of(unitSerial),", "unitSerial,"),
    ("priv_dump_unit", E, 'set("dump.unit", org.lumen.privacy.UnitId.of(serial));', 'set("dump.unit", serial);'),
    ("priv_stats_refused", E, 'return noContact() || "0".equals(state("stats")) ? "0" : "";', 'return noContact() ? "0" : "";'),
    # "No contact with Lumen servers" (lumen-privacy NoContact) on the system the app runs on: not one request, in any
    # task: python3 test/mutate.py $(grep -o '"nc_[a-z_]*"' test/mutate.py | tr -d '"')
    ("nc_catalog_asked", E, '        if (noContact()) {\n            l.log("catalog not asked', '        if (false) {\n            l.log("catalog not asked'),
    ("nc_http_open", CORE + "Http.java", "        if (noContact.getAsBoolean()) throw new IOException(NO_CONTACT + url);\n", ""),
    ("nc_http_allowed", CORE + "Http.java", "        if (noContact.getAsBoolean()) return false;\n", ""),
    ("nc_engine_http", E, "new Http(cfg.allowLocalHttp, this::noContact)", "new Http(cfg.allowLocalHttp, () -> false)"),
    ("nc_unreadable_off", E, "            return host.noContact();\n        } catch (RuntimeException e) {\n            return true;",
     "            return host.noContact();\n        } catch (RuntimeException e) {\n            return false;"),
    ("nc_detect_flag", E, "        d.noContact = noContact();\n", ""),
    ("nc_dump_button", E, "return d != null && !d.noContact && d.verdict", "return d != null && d.verdict"),
    ("nc_dump_sent", E, '        if (noContact()) {\n            l.log("stock system info not sent', '        if (false) {\n            l.log("stock system info not sent'),
    ("nc_dump_after_collect", E, "        if (noContact()) {   // turned on while", "        if (false) {   // turned on while"),
    ("nc_ping_sent", CORE + "LivePing.java", "u -> !noContact.getAsBoolean()", "u -> true"),
    ("nc_ping_engine", E, "model, version, cfg.allowLocalHttp, this::noContact);", "model, version, cfg.allowLocalHttp, () -> false);"),
    ("nc_job_stats", E, 'return noContact() || "0".equals(state("stats")) ? "0" : "";', 'return "0".equals(state("stats")) ? "0" : "";'),
    ("nc_sparks_call", "src/org/lumen/installer/NoContactTransport.java", '        if (noContact.getAsBoolean()) throw new IOException("no contact', '        if (false) throw new IOException("no contact'),
    ("nc_sparks_card", "src/org/lumen/installer/ContribCard.java", "        if (d.noContact || e.noContact()) {\n", "        if (false) {\n"),
    ("nc_sparks_gate", "src/org/lumen/installer/ContribCard.java", "new NoContactTransport(new HttpTransport(), ContribCard::noContact)", "new HttpTransport()"),
    # the automatic redirects are turned off by ParallelDownload.request itself (the mutant dl_force_manual of lumen-download)
    ("nc_hop_limit", "src/org/lumen/download/ParallelDownload.java", "if (hop >= MAX_HOPS)", "if (hop >= MAX_HOPS + 100)"),
    ("nc_dump_parts", E, "\"dump\", state(\"dump.unit\"), cfg.allowLocalHttp, this::noContact);", "\"dump\", state(\"dump.unit\"), cfg.allowLocalHttp);"),
    ("nc_dump_kept", E, "            if (e.noContact) {   // turned on during the upload", "            if (false) {   // turned on during the upload"),
    ("nc_start_offline", E, "            catalogOffline = currentCatalog() != null;\n            return false;\n", "            return false;\n"),
    ("nc_start_screen", MA, "if (key.equals(\"ready:offline\") && !d.noContact)", "if (key.equals(\"ready:offline\"))"),
    ("nc_android_host", "src/org/lumen/installer/AndroidHost.java", "{ return org.lumen.privacy.NoContact.on(c); }", "{ return false; }"),
    ("ux_rate_at_once", E, "return ms < MIN_MS ? 0 :", "return ms < 0 ? 0 :"),
    ("ux_rate_per_ms", E, "(sent - first[1]) * 1000 / ms", "(sent - first[1]) / Math.max(1, ms)"),
    ("ux_rate_no_window", E, "while (seen.size() > 2 && now - seen.peekFirst()[0] > WINDOW_MS) seen.pollFirst();", ""),
    ("ux_spark_plain_label", MA, "addTo(buttons, contrib.dumpLabel(getString(R.string.btn_dump)), v -> askDump())", "add(R.string.btn_dump, v -> askDump())"),
    ("ux_spark_not_first", MA, "            if (dump != null) first = dump;\n            else addDumpButtons(d);\n        } else if (key.equals(\"newer\")) {", "            addDumpButtons(d);\n        } else if (key.equals(\"newer\")) {"),
    # the catalog of builds and the Version choice (1.0.3): python3 test/mutate.py $(grep -o '"\(cat\|beta\|left\|kit\)_[a-z_]*"' test/mutate.py | tr -d '"')
    ("cat_signature_bypass", CORE + "Catalog.java",
     "if (listCerts == null || listCerts.isEmpty() || !Release.verify(json, sig, listCerts)) throw new Bad(Msg.CATALOG_BAD_SIG, null);",
     "if (false) throw new Bad(Msg.CATALOG_BAD_SIG, null);"),
    ("cat_wrong_model_entry", CORE + "Catalog.java",
     "for (Entry e : models) if (e.code.equals(code)) return e;",
     "for (Entry e : models) return e;"),
    ("cat_unknown_model_gets_one", CORE + "Catalog.java",
     "for (Entry e : models) if (e.code.equals(code)) return e;\n        return null;",
     "for (Entry e : models) if (e.code.equals(code)) return e;\n        return models.isEmpty() ? null : models.get(0);"),
    ("cat_plain_http", CORE + "Catalog.java",
     "if (!(v.startsWith(\"https://\") || local && v.startsWith(\"http://127.0.0.1:\"))",
     "if (!(v.startsWith(\"https://\") || v.startsWith(\"http://\") || local && v.startsWith(\"http://127.0.0.1:\"))"),
    ("cat_build_stock_unchecked", CORE + "Catalog.java",
     "if (!(s instanceof String) || !modelStock.contains(s) || stock.contains(s))",
     "if (!(s instanceof String) || stock.contains(s))"),
    ("cat_install_without_trial", CORE + "Catalog.java",
     "if (install && !trial) throw",
     "if (false) throw"),
    ("cat_clears_without_install", CORE + "Catalog.java",
     "if (clears && !install) throw",
     "if (false) throw"),
    ("cat_size_unchecked", CORE + "Catalog.java",
     "if (size <= 0 || size % AvbTail.BS != 0 || size > MAX_IMAGE)",
     "if (size <= 0)"),
    ("cat_computer_build_as_trial", CORE + "Catalog.java",
     "for (Build b : builds) if (b.trial && b.channel == c) return b;",
     "for (Build b : builds) if (b.channel == c) return b;"),
    ("cat_old_serial_accepted", E,
     "if (old != null && got.serial < old.serial) {",
     "if (false) {"),
    ("cat_offline_no_word", E,
     "if (old != null) l.message(Msg.CATALOG_OFFLINE, day(old.serial));",
     "if (old != null) l.message(Msg.NET_FAILED, why);"),
    ("cat_sha_unchecked", E,
     "if (!sha.equals(b.sha256)) return fail(",
     "if (false) return fail("),
    ("cat_size_on_server_unchecked", E,
     "if (imageSize != b.size) return fail(",
     "if (false) return fail("),
    ("cat_stock_fit_ignored", E,
     "return b != null && b.stock.contains(stock) ? b : null;",
     "return b;"),
    ("beta_read_without_choice", E,
     "return channel() == ReleaseChannel.BETA && b != null ? b : s;",
     "return b != null ? b : s;"),
    ("beta_choice_ignored", E,
     "return channel() == ReleaseChannel.BETA && b != null ? b : s;",
     "return s;"),
    ("beta_only_not_read", E,
     "        if (s == null) return b;\n        return channel()",
     "        if (s == null) return null;\n        return channel()"),
    ("beta_offered_without_stable", E,
     "d.betaOffered = stable != null && beta != null;",
     "d.betaOffered = beta != null;"),
    ("left_promise_any_build", E,
     "else if (handover() == 1) l.message(Msg.CHECK_OK_LEFTOVERS,",
     "else if (true) l.message(Msg.CHECK_OK_LEFTOVERS,"),
    ("left_clears_ignored", E,
     "        if (parseLong(state(\"leftovers.kib\")) > 0 && !\"1\".equals(state(\"image.clears\"))) return Closed.LEFTOVERS;\n",
     ""),
    ("fpga_firmware_not_asked", CORE + "Engine.java",
     "host.kernel(), host::dlpImageVersion, code -> {",
     "host.kernel(), () -> null, code -> {"),
    # the published DLP controller is the catalog row's (model data, the app names no model)
    ("dlp_row_ignored", E, 'return e == null ? "" : e.dlpController;', 'return "";'),
    ("dlp_other_row", E, "Catalog.Entry e = cat == null ? null : cat.find(code);", "Catalog.Entry e = cat == null ? null : cat.find(\"G0111\");"),
    ("dlp_row_unchecked", CORE + "Catalog.java", 'match(m, "dlp_controller", NAME)', 'Json.str(m, "dlp_controller")'),
    ("dlp_row_dropped", CORE + "Catalog.java", "this.dlpController = dlpController;", 'this.dlpController = "";'),
    ("board_ignored", CORE + "Engine.java",
     "} else if (!d.model.board.equals(d.board)) {",
     "} else if (false) {"),
    ("beta_only_shows_stable_option_ui", "src/org/lumen/installer/MainActivity.java",
     "s.det != null && s.det.betaOffered;",
     "s.det != null && (s.det.betaOffered || s.det.betaOnly);"),
    ("beta_only_line_missing", "src/org/lumen/installer/MainActivity.java",
     "            version.addView(text(getString(R.string.opt_version_beta_only), 14, TEXT), new LinearLayout.LayoutParams(\n"
     "                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));\n",
     ""),
    ("old_list_accepted", CORE + "Engine.java",
     "if (old != null && got.serial < old.serial) {",
     "if (false) {"),
    ("report_off_after_filter", CORE + "Engine.java",
     'if (!own.isEmpty() && org.lumen.report.ReportUrl.choose(own, "").isEmpty()) return java.util.Collections.emptyList();',
     'if (false) return java.util.Collections.emptyList();'),
    ("catalog_reports_not_ours", CORE + "Engine.java",
     'String.join(" ", org.lumen.report.ReportUrl.ours(cat.reports))',
     'String.join(" ", cat.reports)'),
    ("refused_version_ignored", CORE + "Engine.java",
     "} else if (d.model.refused.containsKey(d.stock)) {",
     "} else if (false) {"),
    ("script_model_not_checked", SH,
     '[ -n "$m" ] && [ "$m" = "$J_MODEL" ]',
     "true"),
    ("job_without_model", CORE + "Engine.java",
     '.put("NEED_KIB", String.valueOf(need / 1024))\n                .put("MODEL", det.model.code);',
     '.put("NEED_KIB", String.valueOf(need / 1024));'),
    # model codes of any capital letter, read from catalog-v2.json only (1.0.4): python3 test/mutate.py $(grep -o '"v2_[a-z_0-9]*"' test/mutate.py | tr -d '"')
    ("v2_code_g_only", CORE + "Catalog.java",
     'private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9]{3,11}");',
     'private static final Pattern CODE = Pattern.compile("G[0-9]{4}");'),
    ("v2_code_any_case", CORE + "Catalog.java",
     'private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9]{3,11}");',
     'private static final Pattern CODE = Pattern.compile("[A-Za-z][A-Za-z0-9]{3,11}");'),
    ("v2_file_of_103", E,
     'public static final String CATALOG_NAME = "catalog-v3.json";',
     'public static final String CATALOG_NAME = "catalog.json";'),
    ("v2_url_of_103", E,
     '"https://github.com/Project-Lumen-OS/lumen-installer/releases/download/index/" + CATALOG_NAME;',
     '"https://github.com/Project-Lumen-OS/lumen-installer/releases/download/index/catalog.json";'),
    ("v2_script_write_g_only", SH,
     'case "$J_MODEL" in \'\'|*[!A-Z0-9]*|[!A-Z]*|?|??|???|?????????????*) return 1 ;; esac',
     'case "$J_MODEL" in G[0-9][0-9][0-9][0-9]) ;; *) return 1 ;; esac'),
    # a projector of another maker (KD11CN), read from catalog-v3.json only (1.0.15): python3 test/mutate.py $(grep -o '"v3_[a-z_0-9]*"' test/mutate.py | tr -d '"')
    ("v3_file_of_1014", E,
     'public static final String CATALOG_NAME = "catalog-v3.json";',
     'public static final String CATALOG_NAME = "catalog-v2.json";'),
    ("v3_script_write_xgimi_only", SH,
     'case "$J_MODEL" in \'\'|*[!A-Z0-9]*|[!A-Z]*|?|??|???|?????????????*) return 1 ;; esac',
     'case "$J_MODEL" in [A-Z][0-9][0-9][0-9][0-9]) ;; *) return 1 ;; esac'),
    ("v3_script_write_any_length", SH,
     'case "$J_MODEL" in \'\'|*[!A-Z0-9]*|[!A-Z]*|?|??|???|?????????????*) return 1 ;; esac',
     'case "$J_MODEL" in \'\'|*[!A-Z0-9]*|[!A-Z]*) return 1 ;; esac'),
    ("v3_script_model_prop_ignored", SH, 'model() { [ -n "$J_MODEL_PROP" ] && prop "$J_MODEL_PROP"; }', 'model() { prop ro.boot.xgimi.modelname; }'),
    ("v3_script_product_prop_ignored", SH, '  [ -n "$J_PRODUCT_PROP" ] && kv product "$(prop "$J_PRODUCT_PROP")"\n', '  kv product "$(prop ro.vendor.xgimi.product.name)"\n'),
    # what the catalog says of a model is asked of the projector: the system version, the product name, the config file
    ("rev_no_stock_row", E, "            if (d.stockRow == null) {\n", "            if (false) {\n"),
    ("rev_no_product_check", E, "if (m.product != null && prod != null && !prod.isEmpty() && !prod.equals(m.product)) {", "if (false) {"),
    ("rev_no_config_check", E, 'if (m.configCheck && !"1".equals(pr.kv("model_config")))', "if (false)"),
    ("v3_script_config_unchecked", SH, '*) [ -f "$FSROOT$J_CONFIG_FILE" ] && kv model_config 1 || kv model_config 0 ;; esac', '*) kv model_config 1 ;; esac'),
    ("v3_no_rules", E, "Catalog.Entry hit = cat == null ? null : cat.match(p);",
     'Catalog.Entry hit = cat == null ? null : cat.find(Props.get(p, "ro.boot.xgimi.modelname"));'),
    ("v3_no_makers", E, "Catalog.Maker mk = hit != null || cat == null ? null : cat.maker(p);", "Catalog.Maker mk = null;"),
    ("v3_stock_prop_ignored", E, "d.stock = Props.get(p, hit.stockProp);", 'd.stock = Props.get(p, "ro.vendor.build.version.incremental");'),
    ("v3_route_ignored", E, "            j.route = d.route;\n", ""),
    ("v3_no_model_prop_job", E, '            if (d.codeProp != null) j.put("MODEL_PROP", d.codeProp);\n', ''),
    ("v3_route_only_after_check", E, "        Detection d = det != null ? det : detect();", "        Detection d = det;"),
    ("v3_no_product_prop_job", E, '            if (m != null && m.productProp != null) j.put("PRODUCT_PROP", m.productProp);\n', ''),
    ("v3_no_config_file_job", E, '            if (m != null && m.configCheck && m.configFile != null) j.put("CONFIG_FILE", m.configFile);\n', ''),
    ("v3_adb_msg_generic", E, "route != null && Catalog.ROUTE_ADB.equals(route.route) ? Msg.ROOT_DEBUG_UNAVAILABLE : Msg.ROOT_UNAVAILABLE", "Msg.ROOT_UNAVAILABLE"),
    ("v3_maker_xgimi", CORE + "Catalog.java", 'String maker = m.get("maker") == null ? "" : match(m, "maker", NAME);', 'String maker = "XGIMI";'),
    ("v3_maker_unchecked", CORE + "Catalog.java", 'String maker = m.get("maker") == null ? "" : match(m, "maker", NAME);',
     'String maker = m.get("maker") == null ? "" : Json.str(m, "maker");'),
    ("v3_prop_unchecked", CORE + "Catalog.java", 'String prop = match(r, "prop", PROP);', 'String prop = Json.str(r, "prop");'),
    ("v3_code_rule_optional", CORE + "Catalog.java", "if (rules.isEmpty() || rules.size() > 8 || codeProp == null) throw", "if (rules.isEmpty() || rules.size() > 8) throw"),
    ("v3_regex_ignored", CORE + "Catalog.java", "return equals != null ? equals.equals(v) : !v.isEmpty() && matches.matcher(v).matches();",
     "return equals != null ? equals.equals(v) : true;"),
    ("v3_any_set_all", CORE + "Catalog.java", "            for (Rule r : all) if (!r.holds(props)) return false;\n            return true;",
     "            for (Rule r : all) if (r.holds(props)) return true;\n            return false;"),
    ("v3_root_any", CORE + "Catalog.java", "if (ROUTE_ADB.equals(kind)) return new Route(kind, null, null, null);", "if (true) return new Route(kind, null, null, null);"),
    ("v3_note_lang_kept", E, 'd.note = d.model.note.isEmpty() ? "" : Catalog.text(d.model.note, cfg.lang);',
     'd.note = d.model.note.isEmpty() ? "" : Catalog.text(d.model.note, "en");'),
    ("v3_stock_v_only", CORE + "Catalog.java", 'Pattern.compile("[vV]?[0-9]{1,4}(\\\\.[0-9]{1,4}){1,4}");',
     'Pattern.compile("[vV][0-9]{1,4}(\\\\.[0-9]{1,4}){1,4}");'),
    ("v3_adb_key_ignored", CORE + "AdbShell.java", "                if (p.cmd == AUTH) throw new KeyNeeded();\n", ""),
    ("v3_adb_always_root", CORE + "AdbShell.java", '        if ("0".equals(uid())) return true;\n        String said', '        String said'),
    ("v3_adb_root_unchecked", CORE + "AdbShell.java", '                if ("0".equals(uid())) return true;\n            } catch (KeyNeeded k) {',
     '                uid();\n                return true;\n            } catch (KeyNeeded k) {'),
    ("v3_adb_path_unchecked", CORE + "AdbShell.java", 'if (!script.matches("[A-Za-z0-9._/-]{1,200}")) throw', 'if (false) throw'),
    # one task at a time from the screen (1.0.5): python3 test/mutate.py $(grep -o '"gate_[a-z_0-9]*"' test/mutate.py | tr -d '"')
    ("gate_second_press_runs", G, "if (held != null) return false;", "if (false) return false;"),
    ("gate_press_not_held", G, "            held = t;\n        }", "        }"),
    ("gate_end_ignored", G, "if (held == t) held = null;", "if (false) held = null;"),
    ("gate_end_any_task", G, "if (held == t) held = null;", "held = null;"),
    ("gate_throw_keeps", G, "            end(t);\n            throw e;", "            throw e;"),
    ("gate_select_passes", G, "case SELECT: return !onOffered;", "case SELECT: return false;"),
    ("gate_select_blocks_offered", G, "case SELECT: return !onOffered;", "case SELECT: return true;"),
    ("gate_move_passes", G, "case MOVE: return !held.pausable;", "case MOVE: return false;"),
    ("gate_back_passes", G, "case BACK: return !held.backLeaves;", "case BACK: return false;"),
    ("gate_open_swallows", G, "        if (held == null) return false;\n        switch", "        if (held == null) return true;\n        switch"),
    ("gate_replace_no_pause", TK, "REPLACE(true, true),", "REPLACE(false, true),"),
    ("gate_restart_back_leaves", TK, "RESTART(false, false),", "RESTART(false, true),"),
    ("gate_reboot_silent", E, "        l.message(Msg.REBOOT_FAILED);\n    }", "    }"),
    ("gate_reboot_no_wait", E, "if (r.done) sleep(cfg.rebootWaitMs);", "if (r.done) return;"),
    ("gate_reboot_short_wait", E, "if (r.done) sleep(cfg.rebootWaitMs);", "if (r.done) sleep(cfg.rebootWaitMs / 10);"),
    ("gate_reboot_no_access_unsaid", E, "if (r == null || !r.started) { l.message(Msg.ROOT_UNAVAILABLE); return; }", "if (r == null) { l.message(Msg.ROOT_UNAVAILABLE); return; }"),
    ("gate_reboot_twice", E, "        if (r.done) sleep(cfg.rebootWaitMs);", "        if (r.done) runRoot(new Root.Job(\"reboot\", Root.newNonce()), cfg.rebootWaitMs);"),
    ("gate_ui_restart_direct", MA, "add(R.string.btn_restart, v -> act(Task.RESTART));",
     "add(R.string.btn_restart, v -> startService(WorkService.task(this, \"restart\")));"),
    ("gate_ui_act_no_gate", MA, "boolean taken = Snap.I.gate.press(t, () -> {", "boolean taken = new ActionGate().press(t, () -> {"),
    ("gate_ui_keys_pass", MA, "if (Snap.I.gate.swallows(key(e.getKeyCode()), f != null && f.getTag() == OFFERED)) return true;",
     "if (false) return true;"),
    ("gate_ui_busy_button_acts", MA, "first = add(busyLabel(held), v -> { });", "first = add(busyLabel(held), v -> act(held));"),
    ("gate_ui_two_questions", MA, "        if (asking != null && asking.isShowing()) return;\n", ""),
    ("gate_svc_never_opens", WS, "            Snap.I.gate.end(t);\n", ""),
    ("gate_svc_refused_keeps", WS, "if (t != null && t != Snap.I.task) Snap.I.gate.end(t);", "if (false) Snap.I.gate.end(t);"),
    # an installed Lumen OS: the list's app update (1.0.6): python3 test/mutate.py $(grep -o '"app_[a-z_]*"' test/mutate.py | tr -d '"')
    ("app_any_version_offered", E, "return have != null && have.versionCode < u.versionCode ? u : null;", "return have != null ? u : null;"),
    ("app_offered_not_installed", E, "return have != null && have.versionCode < u.versionCode ? u : null;", "return u;"),
    ("app_any_lumen_version", CORE + "Catalog.java", "for (AppUpdate a : apps) if (a.lumen.contains(lumen)) return a;", "for (AppUpdate a : apps) return a;"),
    ("app_offer_unsaid", E, "d.verdict = d.appUpdate != null ? Msg.APP_UPDATE_OFFERED : Msg.ALREADY_LUMEN;", "d.verdict = Msg.ALREADY_LUMEN;"),
    ("app_sha_unchecked", E, "if (!got.equals(u.sha256)) {", "if (false) {"),
    ("app_pkg_unchecked", E, "if (!u.pkg.equals(file.pkg)) return", "if (false) return"),
    ("app_version_unchecked", E, "if (file.versionCode != u.versionCode) return", "if (false) return"),
    ("app_list_signer_unchecked", E, "if (!java.util.Arrays.asList(file.signers.split(\",\")).contains(u.signer)) return", "if (false) return"),
    ("app_installed_signer_unchecked", E, "if (!file.signers.equals(have.signers)) return", "if (false) return"),
    ("app_not_an_app_ok", E, "if (file == null) return \"not an app\";", "if (file == null) return null;"),
    ("app_result_ignored", E, "if (!\"ok\".equals(r)) return fail(InstallStep.START, Msg.APP_UPDATE_FAILED, r);", ""),
    ("app_version_after_unchecked", E, "if (now == null || now.versionCode != u.versionCode) {", "if (false) {"),
    ("app_stale_file_resumed", E, "if (!u.sha256.equals(state(\"app.sha\"))) {", "if (false) {"),
    ("app_file_kept", E, "        f.delete();\n        Host.App now = host.app(u.pkg);", "        Host.App now = host.app(u.pkg);"),
    ("app_no_fresh_list", E, "        l.step(InstallStep.CHECK, StepStatus.RUNNING);\n        if (!refreshCatalog()) {\n            l.step(InstallStep.CHECK, StepStatus.FAILED);\n            det = detect();\n            return false;\n        }\n        Detection d = detect();\n        Catalog.AppUpdate u",
     "        l.step(InstallStep.CHECK, StepStatus.RUNNING);\n        Detection d = detect();\n        Catalog.AppUpdate u"),
    ("app_cat_size_unchecked", CORE + "Catalog.java", "if (size <= 0 || size > MAX_APK)", "if (size <= 0)"),
    ("app_cat_no_lumen_ok", CORE + "Catalog.java", "if (lumen.isEmpty()) throw", "if (false) throw"),
    ("app_cat_lumen_unchecked", CORE + "Catalog.java", "if (!(v instanceof String) || !Release.versionOk((String) v) || lumen.contains(v)) throw", "if (!(v instanceof String)) throw"),
    ("app_cat_file_unchecked", CORE + "Catalog.java", "if (!apk.substring(apk.lastIndexOf('/') + 1).matches(\"[A-Za-z0-9._-]{1,120}\\\\.apk\")) throw", "if (false) throw"),
    ("app_cat_vc_unchecked", CORE + "Catalog.java", "if (vc <= 0) throw new IllegalArgumentException(code + \" \" + pkg + \" version_code \" + vc);", ""),
    ("app_cat_pkg_any", CORE + "Catalog.java", "String pkg = match(m, \"package\", PKG);", "String pkg = Json.str(m, \"package\");"),
    ("app_ui_direct", MA, "first = add(R.string.btn_app_update, v -> act(Task.APP_UPDATE));",
     "first = add(R.string.btn_app_update, v -> startService(WorkService.task(this, \"app_update\")));"),
    ("app_ui_no_open", MA, "first = add(R.string.btn_open_updater, v -> openUpdater());", "first = add(R.string.btn_open_updater, v -> finish());"),
    ("app_svc_not_run", WS, "Snap.I.appUpdated = e.updateApp();", "Snap.I.appUpdated = false;"),
    # no Close button, BACK closes the app, the sideways keys stay in their row: python3 test/mutate.py $(grep -o '"noclose_[a-z_]*"' test/mutate.py | tr -d '"')
    ("noclose_back_default", MA, "        if (key(e.getKeyCode()) == ActionGate.Key.BACK) {\n", "        if (false) {\n"),
    ("noclose_back_on_down", MA, "e.getAction() == KeyEvent.ACTION_UP && backDown && !e.isCanceled()) finish();",
     "e.getAction() == KeyEvent.ACTION_DOWN && !e.isCanceled()) finish();"),
    ("noclose_back_any_release", MA, "e.getAction() == KeyEvent.ACTION_UP && backDown && !e.isCanceled()) finish();",
     "e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) finish();"),
    ("noclose_back_kept_over_pause", MA, "        h.removeCallbacks(tick);\n        backDown = false;\n", "        h.removeCallbacks(tick);\n"),
    ("noclose_back_before_gate", MA,
     "        if (Snap.I.gate.swallows(key(e.getKeyCode()), f != null && f.getTag() == OFFERED)) return true;\n"
     "        if (key(e.getKeyCode()) == ActionGate.Key.BACK) {\n"
     "            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) backDown = true;\n"
     "            else if (e.getAction() == KeyEvent.ACTION_UP && backDown && !e.isCanceled()) finish();\n"
     "            return true;\n"
     "        }\n",
     "        if (key(e.getKeyCode()) == ActionGate.Key.BACK) {\n"
     "            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) backDown = true;\n"
     "            else if (e.getAction() == KeyEvent.ACTION_UP && backDown && !e.isCanceled()) finish();\n"
     "            return true;\n"
     "        }\n"
     "        if (Snap.I.gate.swallows(key(e.getKeyCode()), f != null && f.getTag() == OFFERED)) return true;\n"),
    ("noclose_refused_no_focus", MA, "            first = addDumpButtons(d);\n", "            addDumpButtons(d);\n"),
    ("noclose_force_row_no_focus", MA, "first != null ? first : forceBox.getVisibility() == View.VISIBLE ? forceRow : null;", "first;"),
    ("noclose_force_row_unlinked", MA, "{ forceBox, options, version, buttons }", "{ options, version, buttons }"),
    ("noclose_left_escapes", MA, "            first.setNextFocusLeftId(ownId(first));\n", ""),
    ("noclose_right_escapes", MA, "            last.setNextFocusRightId(ownId(last));\n", ""),
    ("noclose_stale_link_kept", MA, "                v.setNextFocusLeftId(View.NO_ID);\n", ""),
    # the signature chain and the choices around it (moved here from tools/devices/test/li_channel_mutate.py)
    ("sig_sums_unchecked", R,
     "String name) throws Bad {\n        if (!verify(sums, sig, certs)) throw new Bad(Msg.SUMS_BAD_SIG, null);",
     "String name) throws Bad {\n"),
    ("verify_any_cert_ok", R, "                if (s.verify(sig)) return true;", "                s.verify(sig); return true;"),
    ("chan_not_saved", E,
     'public void setChannel(ReleaseChannel c) { set("channel", c == ReleaseChannel.BETA ? "beta" : "stable"); saveState(); }',
     'public void setChannel(ReleaseChannel c) { set("channel", c == ReleaseChannel.BETA ? "beta" : "stable"); }'),
    # network only (1.0.9): a computer-only model gets no offer, an older version's stick record is forgotten
    ("net_computer_model_offered", E, "} else if (d.model == null || !d.model.hasTrial()) {", "} else if (d.model == null) {"),
    ("net_stick_state_kept", E, "if (\"stick\".equals(st.getProperty(\"image.from\"))) for (String k : IMAGE_KEYS) st.remove(k);", ""),
    ("net_download_space_ignored", E, "        needDownload = size - held;\n", "        needDownload = 0;\n"),
    # what a stock update left, said before the trial (core/StockUpdate judging the probe, the trial decides again)
    ("stk_pending_no_boot", SU, 'if ("1".equals(otaPending) ||', "if (false ||"),
    ("stk_pending_states", SU, "UpdateState.pending(state)", "(state == UpdateState.UNVERIFIED)"),
    ("stk_pending_no_snapdevs", SU, " || !nz(snapDevs).isEmpty()) {", ") {"),
    ("stk_state_any", SU, "if (!UpdateState.finished(state)) r.why", "if (false) r.why"),
    ("stk_markers_ignored", SU, "else if (!nz(markers).isEmpty()) r.why", "else if (false) r.why"),
    ("stk_slot_ignored", SU, "if (slot == null || slot.isEmpty() || !n.endsWith(slot + UpdateState.COW)) odd = true;",
     "if (slot == null) odd = true;"),
    ("stk_badsize_ok", SU, "} catch (NumberFormatException x) {\n                odd = true;",
     "} catch (NumberFormatException x) {\n                odd = false;"),
    ("stk_decode_no_word", USM, "if (NAMES[i].equals(w)) return i;", "if (false) return i;"),
    ("stk_engine_pending_ok", E, "if (su.verdict == StockVerdict.PENDING) {", "if (false) {"),
    ("stk_engine_unsure_ok", E, "if (su.verdict == StockVerdict.LEFTOVERS_UNSURE) {", "if (false) {"),
    ("stk_sh_no_markers", SH, "[ -e \"$METADATA/ota/$f\" ] && printf '%s,' \"$f\"", "false && printf '%s,' \"$f\""),
    ("stk_sh_no_cow", SH, "printf '%s:%s,' \"${d##*/}\" \"$((s / 2))\"", ":"),
    ("stk_sh_no_base", SH, "*-base|*-src|*-cow-img|*-user-cow|*-user-cow-init) printf", "*-src|*-cow-img|*-user-cow|*-user-cow-init) printf"),
    # the image and app update downloads over the shared parallel download (apps/core/lumen-download)
    ("dl_one_connection", E, "}, cfg.download, l::log);", "}, new ParallelDownload.Tuning(1, 1, 1L << 40, 4000, 2000, 60000), l::log);"),
    ("dl_no_speed", E, "l.progress(s, done, total, speed);", "l.progress(s, done, total);"),
    ("dl_pause_ignored", E, "                    return !stop;\n", "                    return true;\n"),
    # both lines of forgetImage name the same file for a download: the mutant takes the partial download away from both
    ("dl_forget_keeps_part", E,
     "        ParallelDownload.discard(imageFile());   // with a partial download (image.img.part and its ranges)\n",
     "        imageFile().delete();\n"),
    ("dl_plan_ignores_part", E, "long have = ParallelDownload.have(imageFile(), imageSize);",
     "long have = imageFile().exists() ? Math.min(imageFile().length(), imageSize) : 0;"),
    ("dl_rate_not_shown", MA, "        renderRate(s);\n", ""),
    ("dl_speed_dropped", WS, "Snap.I.progress(s, d, t, speed);", "Snap.I.progress(s, d, t, 0);"),
    ("dl_text_gone_ru", "res/values-ru/strings.xml", "<string name=\"dl_rate\">%1$s/с · %2$s</string>", ""),
    # the stock system info's root part (the table runs under the stock mksh, every failure named, partial kept)
    ("dmp_sh_split_unquoted", SH, 'name=${line%%"|"*}; cmd=${line#*"|"}', 'name=${line%%|*}; cmd=${line#*|}'),
    ("dmp_sh_line_by_echo", SH, "    printf '%s rc=%s bytes=%s s=%s | %s\\n' \"$name\" \"$rc\" \"$b\" \"$((${t1:-0} - ${t0:-0}))\" \"$cmd\" >>\"$C\"",
     "    echo \"$name rc=$rc bytes=$b s=$((${t1:-0} - ${t0:-0})) | $cmd\" >>\"$C\""),
    ("dmp_sh_no_errors", SH, '    [ -n "$why" ] && { printf', '    false && { printf'),
    ("dmp_sh_super_whole", SH, 'dd if="$s" bs=512 count=$((end / 512)) 2>/dev/null | base64', 'dd if="$s" bs=512 count=$((end / 512 + 16)) 2>/dev/null | base64'),
    ("dmp_sh_dir_at_end", SH, '  kv dump_dir "$D"\n', ''),
    ("dmp_sh_no_last_boot", SH, "      'logcat_last|logcat -L -d -b all -v threadtime' \\\n", ""),
    ("dmp_partial_dropped", E, "boolean partial = !rooted && r != null", "boolean partial = false && r != null"),
    ("dmp_no_root_job", E, '        items.add(StockDump.Item.text("app/root_job.txt", rootJobText(r, rooted, partial)));\n', ""),
    ("dmp_failed_not_counted", E, 'if (n.equals("errors.txt")) ran[1] = ', 'if (n.equals("errors.txt")) ran[0] += 0 * '),
    # always the newest build (1.0.13): python3 test/mutate.py $(grep -o '"new_[a-z_]*"' test/mutate.py | tr -d '"')
    ("new_start_starts_stale", E, "if (fresh && imageStale() || !fresh && !catalogOffline) {", "if (!fresh && !catalogOffline) {"),
    ("new_start_no_word", E, "            if (fresh) staleNote();\n", ""),
    ("new_offline_refused", E, "if (!fresh && !(offlineOk && catalogOffline && heldVerified())) {", "if (!fresh) {"),
    ("new_offline_went_back", E, ' || !b.sha256.equals(state("image.sha")) && cmpVersion(b.version, state("version")) <= 0) {', ") {"),
    ("new_offline_kept_newer", E, 'cmpVersion(b.version, state("version")) <= 0) {', 'cmpVersion(b.version, state("version")) != 0) {'),
    ("new_offline_flag", E, "catalogOffline = old != null;", "catalogOffline = false;"),
    ("new_newer_any_other", E, "cmpVersion(d.build.version, have) > 0 ? d.build.version : null;", "cmpVersion(d.build.version, have) != 0 ? d.build.version : null;"),
    ("new_stale_never", E, 'return d.model.code.equals(state("model")) && !d.build.sha256.equals(state("image.sha"));', "return false;"),
    ("new_again_ignores_newer", E, "            if (newerBuild() != null) {\n                staleNote();", "            if (false) {\n                staleNote();"),
    ("new_trial_no_word", E, "                staleNote();   // a newer build than the installed Lumen OS Live: said, Prepare the new one leads\n", ""),
    ("new_beta_not_older", E, "return Long.compare(x.group(4) == null ? Long.MAX_VALUE", "return Long.compare(x.group(4) == null ? -1L"),
    ("new_version_two_parts", E, "for (int i = 1; i <= 3; i++) {", "for (int i = 1; i <= 2; i++) {"),
    # the stock system info time limits, the Lumen leftovers, misc and every last_log.N (1.0.13)
    ("new_dmp_no_budget", SH, '[ $((t0 - start_s)) -ge "$BUDGET_S" ]', "[ $((t0 - start_s)) -ge 99999 ]"),
    ("new_dmp_fn_unbounded", SH, '      if [ "$bn" -ge $((bs * 5)) ]; then', "      if false; then"),
    ("new_dmp_row_unbounded", SH, 'T=; have timeout && T="timeout $ROW_S"', "T="),
    ("new_dmp_no_lumen_left", SH, "      'lumen_left|@lumen_left' \\\n", ""),
    ("new_dmp_no_misc", SH, "      'misc|@misc' \\\n", ""),
    ("new_dmp_slow_first", SH, "      'getprop|getprop' \\\n", "      'getprop|getprop' \\\n      'tvconfig|@tvconfig' \\\n"),
    ("new_dmp_newest_log_only", SH, '"$d"/last_log "$d"/last_log.[0-9]* ', '"$d"/last_log '),
    # the named cause of a closed install (1.0.13): python3 test/mutate.py $(grep -o '"tc_[a-z_]*"' test/mutate.py | tr -d '"')
    ("tc_build_cause", E, '        if (!"1".equals(state("image.install"))) return Closed.BUILD;\n', ''),
    ("tc_model_cause", E, '        if (installStock().isEmpty()) return Closed.MODEL;\n', ''),
    ("tc_stock_as_model", E, 'if (det.stockRow == null || !det.stockRow.install) return Closed.STOCK;', 'if (det.stockRow == null || !det.stockRow.install) return Closed.MODEL;'),
    ("tc_leftovers_as_model", E, '!"1".equals(state("image.clears"))) return Closed.LEFTOVERS;', '!"1".equals(state("image.clears"))) return Closed.MODEL;'),
    ("tc_handover_no_stock_word", E, 'else if (c == Closed.STOCK) l.message(Msg.HANDOVER_NO_STOCK', 'else if (false) l.message(Msg.HANDOVER_NO_STOCK'),
    ("tc_only_msg_generic", E, 'return c == Closed.STOCK ? Msg.TRIAL_ONLY_STOCK : c == Closed.LEFTOVERS ? Msg.TRIAL_ONLY_LEFTOVERS : Msg.TRIAL_ONLY;', 'return Msg.TRIAL_ONLY;'),
    ("tc_install_stock_all", E, 'if (st != null && st.install) out.add(v);', 'if (st != null) out.add(v);'),
    ("tc_handover_open_when_closed", E, 'public int handover() { return closed() == null ? 1 : 0; }', 'public int handover() { return closed() != Closed.LEFTOVERS ? 1 : 0; }'),
    # Lumen OS Live replaced in place, its apps and settings kept; the request of Lumen OS Live (live-next-1213):
    # python3 test/mutate.py $(grep -o '"keep_[a-z_]*"' test/mutate.py | tr -d '"')
    ("keep_tool_ignored", E, "        if (!tool) return Keep.NO_TOOL;\n", ""),
    ("keep_size_ignored", E, "if (trialUserdata <= 0 || trialUserdata != userdata) return Keep.NO_SIZE;", "if (trialUserdata <= 0) return Keep.NO_SIZE;"),
    ("keep_model_ignored", E, "        if (installedModel == null || !installedModel.equals(model)) return Keep.OTHER_MODEL;\n", ""),
    ("keep_older_ignored", E, "        if (!notOlder(next, installed)) return Keep.OLDER;\n", ""),
    ("keep_same_refused", E, "&& cmpVersion(a, b) >= 0;", "&& cmpVersion(a, b) > 0;"),
    ("keep_foreign_version", E, "return a != null && b != null && VERSION.matcher(a).matches() && VERSION.matcher(b).matches() && cmpVersion(a, b) >= 0;",
     "return a != null && b != null && cmpVersion(a, b) >= 0;"),
    ("keep_space_ignored", E, "        if (free < need) return Keep.NO_SPACE;\n", ""),
    ("keep_space_with_userdata", E, "                long needKeep = plan(size, held, true);", "                long needKeep = plan(size, held, false);"),
    ("keep_install_anyway", E, 'Root.Job j = new Root.Job(inPlace ? "replace" : "install", Root.newNonce())', 'Root.Job j = new Root.Job("install", Root.newNonce())'),
    ("keep_erase_unasked", E, "        if (!eraseOk) return fail(InstallStep.CHECK, Msg.REPLACE_ERASES);\n", ""),
    ("keep_svc_erase_always", WS, "Snap.I.armed = e.replaceTrial(t == Task.REPLACE);", "Snap.I.armed = e.replaceTrial(true);"),
    ("keep_ui_erase_text_lost", MA, "        if (k == null || k == Engine.Keep.YES) {\n", "        if (true) {\n"),
    ("keep_sh_size_ignored", SH, '  [ -n "$u" ] && [ "$u" = "$J_USERDATA" ] || fail keep_size', '  [ -n "$u" ] || fail keep_size'),
    ("keep_sh_tool_ignored", SH, '  gsi_keep || fail keep_tool "gsi_tool has no create-partition"\n', ""),
    ("keep_sh_userdata_made", SH, '  feed_gsi create-partition --partition-name system --size "$J_TOTAL"',
     '  feed_gsi install --gsi-size "$J_TOTAL" --userdata-size "$J_USERDATA" --no-reboot'),
    ("keep_sh_half_trial_kept", SH, "gsi_fail gsi_replace", "fail gsi_replace"),
    ("keep_next_model_ignored", E, '|| !Arrays.asList(models.split(",")).contains(code)) return Next.OTHER_MODEL;', ") return Next.OTHER_MODEL;"),
    ("keep_next_model_prefix", E, '!Arrays.asList(models.split(",")).contains(code)', "!models.contains(code)"),
    ("keep_next_not_ours", E, '|| !code.equals(trialModel)) return Next.NOT_OURS;', ") return Next.NOT_OURS;"),
    ("keep_next_same_taken", E, "cmpVersion(version, trialVersion) <= 0) return Next.STALE;", "cmpVersion(version, trialVersion) < 0) return Next.STALE;"),
    ("keep_next_any_build", E, "for (Catalog.Build b : m.builds) if (b.trial && b.version.equals(version)) return b;", "for (Catalog.Build b : m.builds) if (b.trial) return b;"),
    ("keep_next_channel_kept", E, "        if (b.channel != channel()) setChannel(b.channel);\n", ""),
    ("keep_next_bad_taken", E, "        if (!VERSION.matcher(version).matches()) return Next.BAD;\n", ""),
    ("keep_sh_request_kept", SH, '  # one request, one answer: it goes whatever the app decides\n  rm -f "$f"\n', ""),
    ("keep_sh_screen_always", SH, '    */*) [ -n "$v" ] && am start -n "$J_SHOW"', '    */*) am start -n "$J_SHOW"'),
    ("keep_sh_remove_leaves_request", SH, '  rm -f "$METADATA/lumen_live_next"\n  log_cmd gsi_tool wipe', "  log_cmd gsi_tool wipe"),
    # the room of a start by jump: a trial service for every call, what a failed install says and leaves (1.0.19):
    # python3 test/mutate.py $(grep -o '"room_[a-z_]*"' test/mutate.py | tr -d '"')
    ("room_call_not_fresh", JM, "    gsid_fresh </dev/null >/dev/null 2>&1 || {", "    : || {"),
    ("room_service_not_waited_for", JM, "  done\n  exit 1\n)", "  done\n  exit 0\n)"),
    ("room_service_any_thread", JM, "grep -q '^Binder:'", "grep -q ."),
    ("room_service_name_still_there", JM, ' || service check gsiservice | grep -q \': found\'; do', "; do"),
    ("room_service_asked", JM, "&& kill -0 $g; do\n", "&& kill -0 $g; do service check gsiservice\n"),
    ("room_service_one_try", JM, "for try in 1 2 3; do", "for try in 1; do"),
    ("room_service_left_running", JM, '= "$R" ] && kill "$p"; done', '= "$R" ] && :; done'),
    ("room_service_outside_ended", JM, '[ "$(readlink "/proc/$p/root")" = "$R" ] && kill "$p"', 'kill "$p"'),
    ("room_tool_always_there", JM, 'if [ -n "${LI_ROOM:-}" ] && have gsi_tool; then', 'if [ -n "${LI_ROOM:-}" ]; then'),
    ("room_word_lost", SH, '[ "$RC" = "${NO_GSID:-}" ] && echo gsid_room || echo "$1"', 'echo "$1"'),
    ("room_dump_asks_outside", SH, '      gsi_tool\\ *) bounded "$FN_S" "$D/$name.tmp" $cmd; rc=$? ;;', "      gsi_none) ;;"),
    ("room_left_unseen", SH, '  trial_left && kv trial_left 1 || kv trial_left ""\n', ""),
    ("room_left_first_unseen", SH, "    trial_left && kv trial_left 1\n", ""),
    ("room_left_first_stays_said", SH, ' || kv trial_left ""\n', "\n"),
    ("room_left_not_counted_free", E, "host.freeBytes(dir)) + left;", "host.freeBytes(dir));"),
    ("room_left_size_unsaid", SH, "    trial_left && kv trial_left_kib", "    false && kv trial_left_kib"),
    ("script_bar_is_reason", SH, '    l=${l##*"$CR"}; l=${l##*"$PLAIN"}\n', ""),
    ("script_bar_end_stays", SH, '; l=${l##*"$PLAIN"}\n', "\n"),
    ("script_bar_alone_is_reason", SH, '    [ -z "$l" ] || SAID=$l\n', "    SAID=$l\n"),
    ("room_left_mark_counts", SH, " ! -name active", ""),
    ("room_left_data_only", SH, 'find "$DATA/gsi/dsu" "$METADATA/gsi/dsu" -type f', 'find "$DATA/gsi/dsu" -type f'),
    ("room_left_metadata_only", SH, 'find "$DATA/gsi/dsu" "$METADATA/gsi/dsu" -type f', 'find "$METADATA/gsi/dsu" -type f'),
    ("room_left_not_cleared", SH, "  if trial_left; then\n    log_cmd gsi_tool wipe\n", "  if trial_left; then\n"),
    ("room_left_unsaid", E, '"1".equals(r.kv("trial_left")) ? Msg.START_FAILED_LEFT : Msg.START_FAILED', "Msg.START_FAILED"),
    ("room_why_of_the_wipe", SH, '  w=$(gsi_word "$1"); why=${2:-$(gsi_why)}\n  log_cmd gsi_tool wipe\n', '  log_cmd gsi_tool wipe\n  w=$(gsi_word "$1"); why=${2:-$(gsi_why)}\n'),
    ("room_why_service_unasked", SH, "  if have logcat; then", "  if false; then"),
    ("room_why_not_on_screen", E, 'r.failCode.startsWith("gsi") ? r.failDetail', 'false ? r.failDetail'),
    ("room_why_not_short", E, "d.length() > START_WHY ?", "false ?"),
]


# copied into the scratch layout (the mutants change them), everything else of the tree is linked
def layout(a):
    """a copy of the repository without what is built and without Git"""
    shutil.copytree(APP, a, ignore=lambda d, names: {".git", ".gradle", "build"} & set(names) if d == APP else set())
    tools = os.path.join(APP, "build", "tools")   # what run.sh has already downloaded
    if os.path.isdir(tools):
        shutil.copytree(tools, os.path.join(a, "build", "tools"))


def run_one(m, apk):
    """name, verdict (KILLED, SURVIVED, ERROR), why. m = None runs the unchanged copy (the baseline)."""
    name, rel, old, new = m or ("baseline", None, None, None)
    base = tempfile.mkdtemp(prefix="li_mut_", dir=os.environ.get("TMPDIR"))
    try:
        a = os.path.join(base, "r")
        layout(a)
        if rel is not None:
            p = os.path.join(a, rel)
            src = open(p, encoding="utf-8").read()
            if src.count(old) != 1:
                return name, "ERROR", "text found %d times" % src.count(old)
            open(p, "w", encoding="utf-8").write(src.replace(old, new))
        env = dict(os.environ, TMPDIR=base)
        limit = int(os.environ.get("MUT_TIMEOUT", "900"))
        try:
            run = subprocess.run(["sh", os.path.join(a, "test", "run.sh"), apk], capture_output=True, text=True, env=env,
                                 timeout=limit)
        except subprocess.TimeoutExpired:   # a busy computer, not a verdict: rerun it with a lower -j or MUT_TIMEOUT
            return name, "ERROR", "run.sh took longer than %d s (MUT_TIMEOUT)" % limit
        out = run.stdout
        mm = re.search(r"^(\d+) passed, (\d+) failed", out, re.M)
        if not mm:
            tail = " / ".join(out.strip().splitlines()[-2:] + run.stderr.strip().splitlines()[-3:])
            if "javac failed" in out:   # the mutant or the layout is wrong: never a kill
                return name, "ERROR", "the copy does not compile: " + tail
            # LiTests started and died on the change (an exception): the suite went red
            return name, "KILLED" if "== tests" in out and "LUMEN INSTALLER TESTS FAILED" in out else "ERROR", tail
        if int(mm.group(2)) > 0:
            first = [l.strip() for l in out.splitlines() if l.startswith("FAIL ")][:2]
            return name, "KILLED", "%s failed: %s" % (mm.group(2), "; ".join(first))
        return name, "SURVIVED", "%s passed" % mm.group(1)
    finally:
        shutil.rmtree(base, ignore_errors=True)


def main(argv):
    jobs = 4
    if "-j" in argv:
        jobs = int(argv[argv.index("-j") + 1])
        del argv[argv.index("-j"):argv.index("-j") + 2]
    names = argv[1:]
    unknown = [n for n in names if n not in {m[0] for m in MUTANTS}]
    if unknown:
        print("unknown mutants: " + " ".join(unknown))
        return 2
    todo = [m for m in MUTANTS if not names or m[0] in names]
    apk = next((p for p in (os.path.join(APP, "build", n) for n in ("LumenInstaller-unsigned.apk", "LumenInstaller.apk"))
                if os.path.isfile(p)), "")
    # the unchanged copy first: a red or uncompilable baseline makes every verdict meaningless
    _, verdict, why = run_one(None, apk)
    print("%-30s %-8s %s" % ("baseline", "GREEN" if verdict == "SURVIVED" else "RED", why[:300]))
    if verdict != "SURVIVED":
        print("baseline not green: no mutant judged")
        return 2
    with ThreadPoolExecutor(jobs) as ex:
        res = list(ex.map(lambda m: run_one(m, apk), todo))
    count = {"KILLED": 0, "SURVIVED": 0, "ERROR": 0}
    for name, verdict, why in res:
        print("%-30s %-8s %s" % (name, verdict, why[:300]))
        count[verdict] += 1
    print("%d mutants, %d killed, %d survived, %d errors" % (len(res), count["KILLED"], count["SURVIVED"], count["ERROR"]))
    return 0 if count["KILLED"] == len(res) else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
