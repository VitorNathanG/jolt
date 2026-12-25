package com.example.visitors.web;

import static jolt.test.Checks.assertEquals;
import static jolt.test.Checks.assertTrue;

import java.nio.charset.StandardCharsets;
import jolt.test.Test;

class DashboardControllerTest {
    private final DashboardController dashboard;

    DashboardControllerTest(DashboardController dashboard) { this.dashboard = dashboard; }

    @Test
    void applicationIsHealthy() { assertEquals("{\"status\":\"up\"}", textOf(dashboard.health().body())); }

    @Test
    void pageHasItsTitle() { assertTrue(textOf(dashboard.dashboard().body()).contains("<title>Jolt Live HTTP</title>")); }

    private static String textOf(byte[] body) { return new String(body, StandardCharsets.UTF_8); }
}
