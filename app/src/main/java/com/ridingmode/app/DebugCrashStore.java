package com.ridingmode.app;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/** Local-only crash capture for debuggable verification APKs. */
final class DebugCrashStore {
    private static final String TAG = "RidingModeCrashStore";
    private static final String FILE_NAME = "debug-last-crash.txt";
    private static final int MAX_BYTES = 16 * 1024;

    private DebugCrashStore() { }

    static boolean isDebuggable(Context context) {
        return context != null
                && (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    static void install(Context context) {
        if (!isDebuggable(context)) return;
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                write(context.getApplicationContext(), thread, throwable);
            } catch (RuntimeException ignored) {
                // Never replace the original crash with crash-reporting failure.
            } finally {
                if (previous != null) {
                    previous.uncaughtException(thread, throwable);
                }
            }
        });
    }

    static String read(Context context) {
        if (!isDebuggable(context)) return null;
        File file = new File(context.getFilesDir(), FILE_NAME);
        if (!file.isFile() || file.length() <= 0L) return null;
        int size = (int) Math.min(file.length(), MAX_BYTES);
        byte[] data = new byte[size];
        try (FileInputStream input = new FileInputStream(file)) {
            int offset = 0;
            while (offset < data.length) {
                int count = input.read(data, offset, data.length - offset);
                if (count < 0) break;
                offset += count;
            }
            return new String(data, 0, offset, StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.w(TAG, "Could not read debug crash report", e);
            return null;
        }
    }

    static void clear(Context context) {
        if (!isDebuggable(context)) return;
        File file = new File(context.getFilesDir(), FILE_NAME);
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Could not clear debug crash report");
        }
    }

    private static void write(Context context, Thread thread, Throwable throwable) {
        File file = new File(context.getFilesDir(), FILE_NAME);
        StringWriter traceBuffer = new StringWriter();
        PrintWriter writer = new PrintWriter(traceBuffer);
        writer.println("RidingMode debug crash report");
        writer.println("time=" + Instant.now());
        writer.println("thread=" + (thread == null ? "unknown" : thread.getName()));
        if (throwable != null) throwable.printStackTrace(writer);
        writer.flush();
        byte[] raw = traceBuffer.toString().getBytes(StandardCharsets.UTF_8);
        int length = Math.min(raw.length, MAX_BYTES);
        try (FileOutputStream output = new FileOutputStream(file, false)) {
            output.write(raw, 0, length);
            output.flush();
        } catch (Exception e) {
            Log.w(TAG, "Could not write debug crash report", e);
        }
    }
}
