// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * The outcome of a scripted inspection, schema {@value #SCHEMA} (render/doc/ESVT_INSPECTION_SCHEMA.md). It holds no
 * clock reading: the same spec on the same build and host gives the same report.
 */
public record InspectionReport(int schema, String verdict, List<Entry> actions) {

    public static final int    SCHEMA = 1;
    public static final String PASS   = "pass";
    public static final String FAIL   = "fail";

    /** One action: what was asked, whether it passed, and its result or why it could not run. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Entry(int index, InspectionAction input, String status, String error, InspectionResult result) {
    }
}
