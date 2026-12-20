// SPDX-License-Identifier: AGPL-3.0-only
package com.hellblazer.luciferase.portal.web.service;

/**
 * Thrown when a session, spatial index, render structure, GPU state or entity that a request names does not exist.
 * Maps to HTTP 404. A {@link java.util.NoSuchElementException} raised inside an index or a builder is a defect, not a
 * missing resource, and is not mapped to 404 (Luciferase-c79fg).
 */
public class NotFoundException extends RuntimeException {

    public NotFoundException(String message) {
        super(message);
    }
}
