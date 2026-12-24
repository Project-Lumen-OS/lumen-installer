// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
/*
 * The numbers of the calls that this app sends to the projector's own service: one constant for each call, named by the
 * interface and the method of the stock system.
 * Each value is the one of the tables in lumen-os (devices/<model>/hal/codes.tsv, checked there against the stock
 * system by vendors/xgimi/tools/hal/check_codes.py). If a call does not work, look at the row of its method there.
 * No call of this app takes a number that is not here.
 */
package org.lumen.installer;

final class HalCodes {
    private HalCodes() {}

    // DisplayManager
    static final int DM_GET_DLP_IMAGE_VERSION = 37; // getDlpImageVersion  String()
}
