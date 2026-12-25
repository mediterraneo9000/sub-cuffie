/*
 * Adapted from scrcpy (https://github.com/Genymobile/scrcpy), Copyright (C) Genymobile,
 * licensed under the Apache License, Version 2.0.
 */
package com.alessandro.subcuffie.engine;

import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.pm.ApplicationInfo;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Makes an app_process (no real app) look enough like an app for AudioRecord / AudioPolicy. */
final class Workarounds {
    private static final Class<?> AT_CLASS;
    private static final Object AT;

    static {
        try {
            AT_CLASS = Class.forName("android.app.ActivityThread");
            Constructor<?> c = AT_CLASS.getDeclaredConstructor();
            c.setAccessible(true);
            AT = c.newInstance();
            Field cur = AT_CLASS.getDeclaredField("sCurrentActivityThread");
            cur.setAccessible(true);
            cur.set(null, AT);
            Field sys = AT_CLASS.getDeclaredField("mSystemThread");
            sys.setAccessible(true);
            sys.setBoolean(AT, true);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private Workarounds() {}

    static void apply() {
        fillConfigurationController();
        fillAppInfo();
        fillAppContext();
    }

    private static void fillAppInfo() {
        try {
            Class<?> abd = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> c = abd.getDeclaredConstructor();
            c.setAccessible(true);
            Object data = c.newInstance();
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = FakeContext.PACKAGE_NAME;
            Field f = abd.getDeclaredField("appInfo");
            f.setAccessible(true);
            f.set(data, ai);
            Field b = AT_CLASS.getDeclaredField("mBoundApplication");
            b.setAccessible(true);
            b.set(AT, data);
        } catch (Throwable t) {
            Engine.log("fillAppInfo: " + t);
        }
    }

    private static void fillAppContext() {
        try {
            Application app = Instrumentation.newApplication(Application.class, FakeContext.get());
            Field f = AT_CLASS.getDeclaredField("mInitialApplication");
            f.setAccessible(true);
            f.set(AT, app);
        } catch (Throwable t) {
            Engine.log("fillAppContext: " + t);
        }
    }

    private static void fillConfigurationController() {
        try {
            Class<?> cc = Class.forName("android.app.ConfigurationController");
            Class<?> ati = Class.forName("android.app.ActivityThreadInternal");
            Constructor<?> c = cc.getDeclaredConstructor(ati);
            c.setAccessible(true);
            Object ctrl = c.newInstance(AT);
            Field f = AT_CLASS.getDeclaredField("mConfigurationController");
            f.setAccessible(true);
            f.set(AT, ctrl);
        } catch (Throwable t) {
            Engine.log("fillConfigurationController: " + t);
        }
    }

    static Context getSystemContext() {
        try {
            Method m = AT_CLASS.getDeclaredMethod("getSystemContext");
            return (Context) m.invoke(AT);
        } catch (Throwable t) {
            Engine.log("getSystemContext: " + t);
            return null;
        }
    }
}
