/*
 * Adapted from scrcpy (https://github.com/Genymobile/scrcpy), Copyright (C) Genymobile,
 * licensed under the Apache License, Version 2.0.
 */
package com.alessandro.subcuffie.engine;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.os.Process;

/** Context that identifies itself as com.android.shell (we run as the shell uid via app_process). */
public final class FakeContext extends ContextWrapper {
    public static final String PACKAGE_NAME = "com.android.shell";
    private static FakeContext instance;

    public static synchronized FakeContext get() {
        if (instance == null) instance = new FakeContext();
        return instance;
    }

    private FakeContext() {
        super(Workarounds.getSystemContext());
    }

    @Override public String getPackageName() { return PACKAGE_NAME; }
    @Override public String getOpPackageName() { return PACKAGE_NAME; }

    @Override public AttributionSource getAttributionSource() {
        AttributionSource.Builder b = new AttributionSource.Builder(Process.SHELL_UID);
        b.setPackageName(PACKAGE_NAME);
        return b.build();
    }

    @Override public Context getApplicationContext() { return this; }
}
