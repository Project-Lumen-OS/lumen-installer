// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.about;

import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The projector hours and the light source hours of the About page, as the stock About page shows them: the
 * projector's minutes of use and the usage list of its light sources (usage_time of light_id 0, in seconds), each
 * shown as hours with one decimal. The projector app reads both through its family's HAL (AboutHost); a value the
 * family cannot read is -1 and has no row, a counter at zero has none either (see hours). Plain Java.
 */
public final class UsageHours {
    public static final UsageHours NONE = new UsageHours(-1, -1);
    /** the vendor's minutes of use (-1 unknown) and the light source's seconds (-1 unknown) */
    public final long projectorMinutes, lightSeconds;

    public UsageHours(long projectorMinutes, long lightSeconds) {
        this.projectorMinutes = projectorMinutes;
        this.lightSeconds = lightSeconds;
    }

    /** One read of the family's HAL; it throws when the vendor did not answer. */
    public interface Read<T> {
        T get() throws Exception;
    }

    /**
     * The About hours from the family's two HAL reads, the one body every projector app uses: the projector's minutes
     * of use (below 0 or null: that HAL has no such call) and the vendor's light usage JSON (null: none, see
     * lightSeconds). A read that throws leaves only its own row out and is named to problems (the caller's log).
     */
    public static UsageHours read(Read<Integer> minutes, Read<String> lightJson, Consumer<String> problems) {
        long m = -1, s = -1;
        try {
            Integer v = minutes.get();
            if (v != null) m = Math.max(-1, v);
        } catch (Exception e) {
            problems.accept("projector hours: " + e);
        }
        try {
            s = lightSeconds(lightJson.get());
        } catch (Exception e) {
            problems.accept("light source hours: " + e);
        }
        return new UsageHours(m, s);
    }

    private static final Pattern ITEM = Pattern.compile("\\{[^{}]*\\}");
    private static final Pattern ID = Pattern.compile("\"light_id\"\\s*:\\s*(-?\\d+)");
    private static final Pattern TIME = Pattern.compile("\"usage_time\"\\s*:\\s*(\\d+)");
    private static final Pattern ERROR = Pattern.compile("\"error_code\"\\s*:\\s*(-?\\d+)");

    /**
     * The light source's seconds from the vendor's getLightUsageInfo JSON: the usage_time of light_id 0, as stock;
     * -1 for no answer, a vendor error code or no light_id 0 (stock shows "0h" there, Lumen leaves the row out).
     */
    public static long lightSeconds(String json) {
        if (json == null) return -1;
        Matcher e = ERROR.matcher(json);
        if (e.find() && !"0".equals(e.group(1))) return -1;
        int list = json.indexOf("\"light_list\"");
        if (list < 0) return -1;
        Matcher item = ITEM.matcher(json);
        item.region(list, json.length());
        while (item.find()) {
            String it = item.group();
            Matcher id = ID.matcher(it);
            if (!id.find() || !"0".equals(id.group(1))) continue;
            Matcher t = TIME.matcher(it);
            if (!t.find()) return -1;
            try {
                return Long.parseLong(t.group(1));
            } catch (NumberFormatException x) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * Hours with one decimal, as stock ("%.1f", the decimal point of no locale); null for an unknown value and for a
     * counter at zero. Nothing counts on most units: the vendor's minute counter is fed only by a stock usage service
     * that the vendor starts on its commercial models alone, and the projector app has no such service; those units
     * read 0 on stock too, and their stock About pages have no such row (a user's report: both rows stuck at 0).
     */
    static String hours(long amount, long perHour) {
        if (amount <= 0) return null;
        return String.format(Locale.ROOT, "%.1f", amount / (double) perHour);
    }

    String projectorHours() { return hours(projectorMinutes, 60); }

    /**
     * The light source hours; none while the minute counter reads 0: the vendor's light counter caps its seconds to
     * those minutes x 60 every 30 minutes, so between two caps it shows what it will drop again.
     */
    String lightHours() { return projectorMinutes == 0 ? null : hours(lightSeconds, 3600); }
}
