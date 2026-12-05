package com.lifeos.desktop;

import javafx.application.Application;

/** Starts JavaFX from the JVM distribution's classpath. */
public final class DesktopLauncher {
    private DesktopLauncher() { }

    public static void main(String[] args) {
        Application.launch(LifeOsDesktopApplication.class, args);
    }
}
