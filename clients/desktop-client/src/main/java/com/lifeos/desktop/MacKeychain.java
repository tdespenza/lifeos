package com.lifeos.desktop;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import java.io.IOException;

/** Uses the user's default file-based Keychain, with interaction disabled for this process. */
final class MacKeychain implements NativeSessionStore.Vault {
    private static final int NOT_FOUND = -25300;
    private static final int UNLOCKED = 1;
    private static final int READABLE = 2;
    private static final int WRITABLE = 4;
    private static final String SERVICE = "com.lifeos.desktop.session";
    private final String key;
    private final Pointer testKeychain;

    MacKeychain(String key) throws IOException {
        this(key, null);
    }

    MacKeychain(String key, Pointer testKeychain) throws IOException {
        this.key = key;
        this.testKeychain = testKeychain;
        check(Security.INSTANCE.SecKeychainSetUserInteractionAllowed((byte) 0));
    }

    @Override
    public byte[] read() throws IOException {
        return withKeychain(keychain -> {
            var state = new IntByReference();
            check(Security.INSTANCE.SecKeychainGetStatus(keychain, state));
            int required = UNLOCKED | READABLE | WRITABLE;
            if ((state.getValue() & required) != required) throw NativeSessionStore.unavailable();
            var length = new IntByReference();
            var password = new PointerByReference();
            int status = find(keychain, length, password, null);
            if (status == NOT_FOUND) return null;
            check(status);
            try {
                if (length.getValue() <= 0 || length.getValue() > NativeSessionStore.MAX_RECORD) {
                    throw new NativeSessionStore.InvalidRecord();
                }
                return password.getValue().getByteArray(0, length.getValue());
            } finally {
                Security.INSTANCE.SecKeychainItemFreeContent(null, password.getValue());
            }
        });
    }

    @Override
    public void write(byte[] record) throws IOException {
        withKeychain(keychain -> {
            var item = new PointerByReference();
            int status = find(keychain, null, null, item);
            if (status == NOT_FOUND) {
                check(Security.INSTANCE.SecKeychainAddGenericPassword(keychain, SERVICE.length(), SERVICE,
                        key.length(), key, record.length, record, null));
            } else {
                check(status);
                try {
                    check(Security.INSTANCE.SecKeychainItemModifyAttributesAndData(
                            item.getValue(), null, record.length, record));
                } finally {
                    CoreFoundation.INSTANCE.CFRelease(item.getValue());
                }
            }
            return null;
        });
    }

    @Override
    public void delete() throws IOException {
        withKeychain(keychain -> {
            var item = new PointerByReference();
            int status = find(keychain, null, null, item);
            if (status == NOT_FOUND) return null;
            check(status);
            try {
                check(Security.INSTANCE.SecKeychainItemDelete(item.getValue()));
            } finally {
                CoreFoundation.INSTANCE.CFRelease(item.getValue());
            }
            return null;
        });
    }

    private int find(Pointer keychain, IntByReference length, PointerByReference data, PointerByReference item) {
        return Security.INSTANCE.SecKeychainFindGenericPassword(
                keychain, SERVICE.length(), SERVICE, key.length(), key, length, data, item);
    }

    private <T> T withKeychain(KeychainOperation<T> operation) throws IOException {
        if (testKeychain != null) return operation.run(testKeychain);
        var keychain = new PointerByReference();
        check(Security.INSTANCE.SecKeychainCopyDefault(keychain));
        try {
            return operation.run(keychain.getValue());
        } finally {
            CoreFoundation.INSTANCE.CFRelease(keychain.getValue());
        }
    }

    private static void check(int status) throws IOException {
        if (status != 0) throw NativeSessionStore.unavailable();
    }

    private interface KeychainOperation<T> {
        T run(Pointer keychain) throws IOException;
    }

    interface Security extends Library {
        Security INSTANCE = Native.load("Security", Security.class);

        int SecKeychainSetUserInteractionAllowed(byte allowed);
        int SecKeychainCopyDefault(PointerByReference keychain);
        int SecKeychainGetStatus(Pointer keychain, IntByReference status);
        int SecKeychainFindGenericPassword(Pointer keychain, int serviceLength, String service, int accountLength,
                String account, IntByReference length, PointerByReference password, PointerByReference item);
        int SecKeychainAddGenericPassword(Pointer keychain, int serviceLength, String service, int accountLength,
                String account, int length, byte[] password, PointerByReference item);
        int SecKeychainItemFreeContent(Pointer attributes, Pointer data);
        int SecKeychainItemModifyAttributesAndData(Pointer item, Pointer attributes, int length, byte[] data);
        int SecKeychainItemDelete(Pointer item);
    }

    interface CoreFoundation extends Library {
        CoreFoundation INSTANCE = Native.load("CoreFoundation", CoreFoundation.class);
        void CFRelease(Pointer value);
    }
}
