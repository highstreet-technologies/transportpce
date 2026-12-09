/*
 * Copyright © 2026 Orange, Inc. and others.  All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v1.0 which accompanies this distribution,
 * and is available at http://www.eclipse.org/legal/epl-v10.html
 */
package org.opendaylight.transportpce.servicehandler.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for the service log retention configuration resolution of
 * {@link ServiceLogStore}: config file values, ${env:VAR:-default} substitution
 * and hard-coded defaults.
 */
public class ServiceLogStoreConfigTest {

    private static final String CFG_MAX_ENTRIES = "service.log.max.entries";
    private static final String CFG_MAX_AGE_HOURS = "service.log.max.age.hours";

    @TempDir
    Path tempDir;

    @Test
    void explicitValuesAreKept() {
        ServiceLogStore store = new ServiceLogStore(null, 10, 5);
        assertEquals(10, store.getMaxEntries());
        assertEquals(5, store.getMaxAgeHours());
    }

    @Test
    void configFileValueIsUsed() throws Exception {
        Path cfg = writeConfig(CFG_MAX_ENTRIES + " = 123\n" + CFG_MAX_AGE_HOURS + " = 7\n");
        assertEquals(123, resolve(cfg, CFG_MAX_ENTRIES, 500));
        assertEquals(7, resolve(cfg, CFG_MAX_AGE_HOURS, 72));
    }

    @Test
    void envSubstitutionInsideConfigFileUsesDefault() throws Exception {
        // ${env:VAR:-default} inside the config file resolves to the default
        // when the variable is unset (env vars cannot be set from within junit)
        Path cfg = writeConfig(CFG_MAX_ENTRIES + " = ${env:TRANSPORTPCE_TEST_UNSET_VAR_12345:-77}\n");
        assertEquals(77, resolve(cfg, CFG_MAX_ENTRIES, 500));
    }

    @Test
    void invalidValueFallsBackToDefault() throws Exception {
        Path cfg = writeConfig(CFG_MAX_ENTRIES + " = not-a-number\n");
        assertEquals(500, resolve(cfg, CFG_MAX_ENTRIES, 500));
    }

    @Test
    void missingKeyFallsBackToDefault() throws Exception {
        Path cfg = writeConfig("some.other.key = 1\n");
        assertEquals(500, resolve(cfg, CFG_MAX_ENTRIES, 500));
        assertEquals(72, resolve(cfg, CFG_MAX_AGE_HOURS, 72));
    }

    @Test
    void missingFileYieldsNullAndDefault() throws Exception {
        Path missing = tempDir.resolve("does-not-exist.cfg");
        assertNull(ServiceLogStore.readConfigFileValue(CFG_MAX_ENTRIES, missing.toString()));
        assertEquals(500, ServiceLogStore.resolveRetention(
                "transportpce.test.unusedSysProp", CFG_MAX_ENTRIES,
                "TRANSPORTPCE_TEST_UNSET_ENV_VAR_12345", 500, missing.toString()));
    }

    @Test
    void resolveEnvVarsSubstitutesDefault() throws Exception {
        Method method = ServiceLogStore.class.getDeclaredMethod("resolveEnvVars", String.class);
        method.setAccessible(true);
        assertEquals("42", method.invoke(null, "${env:TRANSPORTPCE_TEST_UNSET_VAR_12345:-42}"));
        assertEquals("plain", method.invoke(null, "plain"));
    }

    private Path writeConfig(String content) throws Exception {
        Path cfg = tempDir.resolve("org.opendaylight.transportpce.cfg");
        Files.writeString(cfg, content);
        return cfg;
    }

    private int resolve(Path cfg, String key, int defaultValue) {
        return ServiceLogStore.resolveRetention(
                "transportpce.test.unusedSysProp." + key, key,
                "TRANSPORTPCE_TEST_UNSET_ENV_VAR_" + key.replace('.', '_'), defaultValue, cfg.toString());
    }
}
