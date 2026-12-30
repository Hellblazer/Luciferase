// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.internal;

import java.lang.reflect.Modifier;
import java.util.Objects;

/**
 * Whether two settings objects are set the same way. The settings classes of an index have no {@code equals}, and each
 * index builds its own default instances, so they are compared field by field, a field added later included. Classes
 * outside this project are compared with {@code equals}.
 */
public final class SettingsComparison {

    private SettingsComparison() {
    }

    public static boolean same(Object a, Object b) {
        if (Objects.equals(a, b)) {
            return true;
        }
        if (a == null || b == null || a.getClass() != b.getClass() || !a.getClass().getName()
                                                                        .startsWith("com.hellblazer.")) {
            return false;
        }
        for (Class<?> type = a.getClass(); type != Object.class; type = type.getSuperclass()) {
            for (var field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                field.setAccessible(true);
                try {
                    if (!same(field.get(a), field.get(b))) {
                        return false;
                    }
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException("Cannot compare " + field, e);
                }
            }
        }
        return true;
    }
}
