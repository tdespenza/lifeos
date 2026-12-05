package com.lifeos.desktop;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.WString;
import com.sun.jna.platform.win32.WinBase.FILETIME;
import com.sun.jna.platform.win32.WinError;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;
import java.io.IOException;

final class WindowsCredentialVault implements NativeSessionStore.Vault {
    private static final int GENERIC = 1;
    private static final int PERSIST_LOCAL_MACHINE = 2;
    private final WString target;
    private final CredentialApi api = Native.load("Advapi32", CredentialApi.class);

    WindowsCredentialVault(String key) {
        target = new WString("LifeOS/Desktop/" + key);
    }

    @Override
    public byte[] read() throws IOException {
        var result = new PointerByReference();
        if (!api.CredReadW(target, GENERIC, 0, result)) {
            if (Native.getLastError() == WinError.ERROR_NOT_FOUND) return null;
            throw NativeSessionStore.unavailable();
        }
        try {
            var credential = new Credential(result.getValue());
            if (credential.blobSize <= 0 || credential.blobSize > NativeSessionStore.MAX_RECORD
                    || credential.blob == null) throw new NativeSessionStore.InvalidRecord();
            return credential.blob.getByteArray(0, credential.blobSize);
        } finally {
            api.CredFree(result.getValue());
        }
    }

    @Override
    public void write(byte[] record) throws IOException {
        try (Memory memory = new Memory(record.length)) {
            try {
                memory.write(0, record, 0, record.length);
                var credential = new Credential();
                credential.type = GENERIC;
                credential.targetName = target;
                credential.blobSize = record.length;
                credential.blob = memory;
                credential.persist = PERSIST_LOCAL_MACHINE;
                if (!api.CredWriteW(credential, 0)) throw NativeSessionStore.unavailable();
            } finally {
                memory.clear();
            }
        }
    }

    @Override
    public void delete() throws IOException {
        if (!api.CredDeleteW(target, GENERIC, 0) && Native.getLastError() != WinError.ERROR_NOT_FOUND) {
            throw NativeSessionStore.unavailable();
        }
    }

    interface CredentialApi extends StdCallLibrary {
        boolean CredReadW(WString target, int type, int flags, PointerByReference result);
        boolean CredWriteW(Credential credential, int flags);
        boolean CredDeleteW(WString target, int type, int flags);
        void CredFree(Pointer value);
    }

    @Structure.FieldOrder({"flags", "type", "targetName", "comment", "lastWritten", "blobSize", "blob",
            "persist", "attributeCount", "attributes", "targetAlias", "userName"})
    public static final class Credential extends Structure {
        public int flags;
        public int type;
        public WString targetName;
        public WString comment;
        public FILETIME lastWritten = new FILETIME();
        public int blobSize;
        public Pointer blob;
        public int persist;
        public int attributeCount;
        public Pointer attributes;
        public WString targetAlias;
        public WString userName;

        public Credential() { }

        Credential(Pointer pointer) {
            super(pointer);
            read();
        }
    }
}
