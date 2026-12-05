package com.lifeos.desktop;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Uses libsecret's default collection and arms each synchronous call with a GCancellable. */
final class LinuxSecretService implements NativeSessionStore.Vault {
    private static final String ATTRIBUTE = "lifeos-desktop-origin";
    private static final int MAX_ENCODED = ((NativeSessionStore.MAX_RECORD + 2) / 3) * 4;
    private static final ScheduledThreadPoolExecutor TIMEOUTS = new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().daemon().name("LifeOS credential timeout").factory());
    static {
        TIMEOUTS.setRemoveOnCancelPolicy(true);
    }

    private final String key;
    private final Secret secret = Native.load("libsecret-1.so.0", Secret.class);
    private final GLib glib = GLib.INSTANCE;
    private final NativeLibrary glibFunctions = NativeLibrary.getInstance("libglib-2.0.so.0");
    private final Gio gio = Gio.INSTANCE;
    private final GObject gobject = GObject.INSTANCE;

    LinuxSecretService(String key) {
        this.key = key;
    }

    @Override
    public byte[] read() throws IOException {
        return call((attributes, cancellable, error) -> {
            Pointer result = secret.secret_password_lookupv_sync(null, attributes, cancellable, error);
            if (result == null) return null;
            try {
                int length = 0;
                while (length <= MAX_ENCODED && result.getByte(length) != 0) length++;
                if (length == 0 || length > MAX_ENCODED) throw new NativeSessionStore.InvalidRecord();
                try {
                    byte[] encoded = result.getByteArray(0, length);
                    try {
                        return Base64.getDecoder().decode(encoded);
                    } finally {
                        java.util.Arrays.fill(encoded, (byte) 0);
                    }
                } catch (IllegalArgumentException exception) {
                    throw new NativeSessionStore.InvalidRecord();
                }
            } finally {
                secret.secret_password_free(result);
            }
        });
    }

    @Override
    public void write(byte[] record) throws IOException {
        byte[] encoded = Base64.getEncoder().encode(record);
        try (Memory password = new Memory(encoded.length + 1L)) {
            try {
                password.write(0, encoded, 0, encoded.length);
                password.setByte(encoded.length, (byte) 0);
                if (!call((attributes, cancellable, error) -> secret.secret_password_storev_sync(null, attributes,
                        null, "LifeOS desktop session", password, cancellable, error) != 0)) {
                    throw NativeSessionStore.unavailable();
                }
            } finally {
                java.util.Arrays.fill(encoded, (byte) 0);
                password.clear();
            }
        }
    }

    @Override
    public void delete() throws IOException {
        call((attributes, cancellable, error) -> secret.secret_password_clearv_sync(null, attributes, cancellable, error));
    }

    private <T> T call(StoreOperation<T> operation) throws IOException {
        try (Memory attribute = ascii(ATTRIBUTE); Memory value = ascii(key)) {
            Pointer table = glib.g_hash_table_new(glibFunctions.getFunction("g_str_hash"),
                    glibFunctions.getFunction("g_str_equal"));
            var error = new PointerByReference();
            try (var cancellation = new Cancellation()) {
                glib.g_hash_table_insert(table, attribute, value);
                T result = operation.run(table, cancellation.pointer, error);
                if (error.getValue() != null || gio.g_cancellable_is_cancelled(cancellation.pointer) != 0) {
                    throw NativeSessionStore.unavailable();
                }
                return result;
            } finally {
                glib.g_hash_table_unref(table);
                if (error.getValue() != null) glib.g_error_free(error.getValue());
            }
        }
    }

    private final class Cancellation implements AutoCloseable {
        private final Pointer pointer = gio.g_cancellable_new();
        private final ScheduledFuture<?> deadline = TIMEOUTS.schedule(this::cancel, 4, TimeUnit.SECONDS);
        private boolean closed;

        private synchronized void cancel() {
            if (!closed) gio.g_cancellable_cancel(pointer);
        }

        @Override
        public synchronized void close() {
            closed = true;
            deadline.cancel(false);
            gobject.g_object_unref(pointer);
        }
    }

    private static Memory ascii(String text) {
        Memory buffer = new Memory(text.length() + 1L);
        buffer.setString(0, text, StandardCharsets.US_ASCII.name());
        return buffer;
    }

    private interface StoreOperation<T> {
        T run(Pointer table, Pointer cancellable, PointerByReference error) throws IOException;
    }

    interface Secret extends Library {
        Pointer secret_password_lookupv_sync(Pointer schema, Pointer table, Pointer cancellable, PointerByReference error);
        int secret_password_storev_sync(Pointer schema, Pointer table, String collection, String label,
                Pointer password, Pointer cancellable, PointerByReference error);
        int secret_password_clearv_sync(Pointer schema, Pointer table, Pointer cancellable, PointerByReference error);
        void secret_password_free(Pointer password);
    }

    interface GLib extends Library {
        GLib INSTANCE = Native.load("libglib-2.0.so.0", GLib.class);
        Pointer g_hash_table_new(Pointer hash, Pointer equal);
        int g_hash_table_insert(Pointer table, Pointer key, Pointer value);
        void g_hash_table_unref(Pointer table);
        void g_error_free(Pointer error);
    }

    interface Gio extends Library {
        Gio INSTANCE = Native.load("libgio-2.0.so.0", Gio.class);
        Pointer g_cancellable_new();
        void g_cancellable_cancel(Pointer value);
        int g_cancellable_is_cancelled(Pointer value);
    }

    interface GObject extends Library {
        GObject INSTANCE = Native.load("libgobject-2.0.so.0", GObject.class);
        void g_object_unref(Pointer value);
    }
}
