// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.about;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The DLP controller and the FPGA of the projector (dlp/dlp.ini and dlp/DlpFlashImageInfo.ini of the model's folder,
 * XgimiFacts reads them), read only. The numbers in dlp.ini are XGIMI's enums, and the same file lists them in its
 * comments (EN_DLP_TI8445 = 13, E_FPGA_DEV_TYPE_160T = 3): the FPGA's name comes from the unit itself. The DLP type
 * does not name the chip: it is the vendor's driver, one value for several chips (one enum value runs a single
 * DLPC8455 on one projector and two DLPC8555 on another). It proves a TI controller, so the row names the maker, and
 * the part only where the caller hands in a published fact of the model (the registry's dlp_controller key, which
 * reaches the code as data: the signed catalog row of the model, or the table tools/devices/dlp_parts.py writes into
 * the module's assets); this class knows no model. A value the file does not name, or a firmware without the file,
 * gives "" and the row stays hidden. The chips' own versions come from the light engine line of the projector HAL
 * (DisplayManager getDlpImageVersion, the line the stock factory app reads: "CRISubType:255,ext-fpga version:1.3.5.8
 * flash version:9.4.128"), only when the caller read it: the vendor writes the controller's answer to TI's Read Flash
 * Version (48h) after "flash version:" and the FPGA's after "fpga version:". The part itself has no such source: the
 * vendor never sends TI's Read Controller ID or Read DMD ID, no getter, property or node names it, so the published
 * fact stays the documented last fallback.
 */
public final class LightEngine {
    static final LightEngine NONE = new LightEngine("", "", "", "");
    private static final Pattern DLP_TYPE = Pattern.compile("(?m)^\\s*DlpType\\s*=\\s*([0-9]{1,3})\\s*;?");
    private static final Pattern DLP_ENUM = Pattern.compile("(?m)^\\s*#+\\s*EN_DLP_TI([0-9]{4})[A-Za-z0-9_]*\\s*=\\s*([0-9]{1,3})\\b");
    private static final Pattern FPGA_TYPE = Pattern.compile("(?m)^\\s*extFPGAType\\s*=\\s*([0-9]{1,3})\\s*;?");
    private static final Pattern FPGA_ENUM = Pattern.compile("(?m)^\\s*#+\\s*E_FPGA_DEV_TYPE_([A-Z0-9]{2,12})\\s*=\\s*([0-9]{1,3})\\b");
    private static final Pattern FPGA_FIRMWARE =
            Pattern.compile("(?i)\\bfpga version\\s*:\\s*([0-9]{1,4}(?:\\.[0-9]{1,5}){1,4})(?![0-9A-Za-z.])");
    private static final Pattern CHIP_FLASH =
            Pattern.compile("(?i)\\bflash version\\s*:\\s*([0-9]{1,4}(?:\\.[0-9]{1,5}){1,3})(?![0-9A-Za-z.])");
    private static final Pattern FLASH = Pattern.compile("(?m)^\\s*DlpFlashImageVersion\\s*=\\s*([0-9]{1,4}(?:\\.[0-9]{1,5}){1,3})\\s*(?:;|$)");

    /** the maker every TI type of the vendor's enum stands for, shown when no published fact names the part */
    static final String MAKER = "Texas Instruments";

    /** the controller as TI names it (TI DLPC8455), else its maker (Texas Instruments), "" when unknown */
    public final String controller;
    /** the controller firmware: what the controller itself reports, else what the XGIMI firmware carries for it (its
     *  flash image info file), "" when unknown */
    public final String firmware;
    /** the FPGA as XGIMI names its type (160T, PH1A400), "" when the model has none or it is unknown */
    public final String fpga;
    /** the firmware the FPGA itself reports (1.3.5.8), "" when unknown or the model has no FPGA */
    public final String fpgaFirmware;

    LightEngine(String controller, String firmware, String fpga, String fpgaFirmware) {
        this.controller = controller;
        this.firmware = firmware;
        this.fpga = fpga;
        this.fpgaFirmware = fpgaFirmware;
    }

    /** part: the controller a published fact of the model names (TI DLPC8455), "" or null when none does; dlpIni,
     *  flashIni: the texts of the two files, null when a file cannot be read */
    public static LightEngine parse(String part, String dlpIni, String flashIni) {
        if (dlpIni == null) return NONE;
        // the vendor's driver (EN_DLP_TI8445): a TI controller, not which one
        boolean ti = !named(dlpIni, DLP_TYPE, DLP_ENUM).isEmpty();
        if (part == null) part = "";
        part = part.trim();
        String chip = !ti ? "" : part.isEmpty() ? MAKER : part;
        String fpga = named(dlpIni, FPGA_TYPE, FPGA_ENUM);
        if ("NONE".equals(fpga)) fpga = "";
        String fw = "";
        if (!chip.isEmpty() && flashIni != null) {
            Matcher m = FLASH.matcher(flashIni);
            if (m.find()) fw = m.group(1);
        }
        return new LightEngine(chip, fw, fpga, "");
    }

    /** this engine with the versions the chips report in dlpImage (the HAL's light engine line, null when not read):
     *  the controller's own flash version replaces the file's when the engine names a controller, the FPGA firmware
     *  is set when it names an FPGA; a version the line does not name keeps what the files gave */
    public LightEngine withChipVersions(String dlpImage) {
        if (dlpImage == null) return this;
        String fw = firmware, fpgaFw = fpgaFirmware;
        Matcher c = CHIP_FLASH.matcher(dlpImage);
        if (!controller.isEmpty() && c.find()) fw = c.group(1);
        Matcher f = FPGA_FIRMWARE.matcher(dlpImage);
        if (!fpga.isEmpty() && f.find()) fpgaFw = f.group(1);
        return new LightEngine(controller, fw, fpga, fpgaFw);
    }

    /** the name the file's own comments give the value of key, "" when it has no value or no name for it */
    private static String named(String ini, Pattern key, Pattern names) {
        Matcher v = key.matcher(ini);
        if (!v.find()) return "";
        Matcher n = names.matcher(ini);
        while (n.find()) if (n.group(2).equals(v.group(1))) return n.group(1);
        return "";
    }
}
