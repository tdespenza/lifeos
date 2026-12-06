package com.lifeos.desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class LifeOsDesktopApplicationTest {

    @Test
    void applicationHasStableEntryPoint() {
        assertEquals("com.lifeos.desktop.LifeOsDesktopApplication", LifeOsDesktopApplication.class.getName());
    }

}
