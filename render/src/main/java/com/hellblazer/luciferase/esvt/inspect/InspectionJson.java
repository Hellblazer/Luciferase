// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;

/** The one reader of inspection specs and the one writer of reports. */
public final class InspectionJson {

    private final ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** @throws IOException if the bytes are not a spec: bad JSON, an unknown action or an unknown field */
    public InspectionSpec readSpec(byte[] json) throws IOException {
        return mapper.readValue(json, InspectionSpec.class);
    }

    /** The report as UTF-8 JSON with "\n" line ends on every platform. */
    public byte[] write(InspectionReport report) throws IOException {
        var indenter = new DefaultIndenter("  ", "\n");
        var printer = new DefaultPrettyPrinter().withObjectIndenter(indenter).withArrayIndenter(indenter);
        return mapper.writer(printer).writeValueAsBytes(report);
    }

    /**
     * A report of schema {@value InspectionReport#SCHEMA}. Unlike a spec, it is read leniently, because later versions
     * of the schema may add names: an unknown field is skipped, and an unknown event, action or result type reads as
     * null.
     */
    public InspectionReport readReport(byte[] json) throws IOException {
        return mapper.readerFor(InspectionReport.class)
                     .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                              DeserializationFeature.FAIL_ON_INVALID_SUBTYPE)
                     .with(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
                     .readValue(json);
    }
}
