package com.lifeos.desktop;

import com.sun.jna.Native;
import com.sun.jna.platform.win32.Advapi32;
import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.platform.win32.WinNT;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;

/** Restricts Windows coordination to a user-owned directory on fixed NTFS. */
final class WindowsSessionFiles {
    private final Kernel32 kernel = Kernel32.INSTANCE;
    private final UserPrincipal user;
    private final UserPrincipal system;
    private final UserPrincipal administrators;

    WindowsSessionFiles(Path parent) throws IOException {
        char[] volume = new char[32768];
        if (!kernel.GetVolumePathName(parent.toString(), volume, volume.length)
                || kernel.GetDriveType(Native.toString(volume)) != WinBase.DRIVE_FIXED
                || !"NTFS".equalsIgnoreCase(Files.getFileStore(parent).type())) {
            throw unsafe();
        }
        // Reject junctions and other redirected components, including the profile path.
        for (Path path = parent; path != null; path = path.getParent()) requireOrdinaryPath(path);
        var token = new WinNT.HANDLEByReference();
        if (!Advapi32.INSTANCE.OpenProcessToken(kernel.GetCurrentProcess(), WinNT.TOKEN_QUERY, token)) {
            throw unsafe();
        }
        try {
            var principals = parent.getFileSystem().getUserPrincipalLookupService();
            user = principals.lookupPrincipalByName(Advapi32Util.getTokenAccount(token.getValue()).fqn);
            system = principals.lookupPrincipalByName(Advapi32Util.getAccountBySid("S-1-5-18").fqn);
            administrators = principals.lookupPrincipalByName(Advapi32Util.getAccountBySid("S-1-5-32-544").fqn);
        } finally {
            kernel.CloseHandle(token.getValue());
        }
        validate(parent, true);
    }

    FileAttribute<List<AclEntry>> permissions() {
        AclEntry owner = AclEntry.newBuilder().setPrincipal(user).setType(AclEntryType.ALLOW)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
        return new FileAttribute<>() {
            @Override public String name() { return "acl:acl"; }
            @Override public List<AclEntry> value() { return List.of(owner); }
        };
    }

    void validate(Path path, boolean directory) throws IOException {
        requireOrdinaryPath(path);
        var acl = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (acl == null || !acl.getOwner().equals(user)
                || !(directory ? Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                        : Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))) {
            throw unsafe();
        }
        // NTFS may inherit ACEs for the OS and local administrators.
        for (AclEntry entry : acl.getAcl()) {
            if (entry.type() == AclEntryType.ALLOW && !entry.principal().equals(user)
                    && !entry.principal().equals(system) && !entry.principal().equals(administrators)) {
                throw unsafe();
            }
        }
        if (!directory) requireSingleLink(path);
    }

    private void requireOrdinaryPath(Path path) throws IOException {
        int attributes = kernel.GetFileAttributes(path.toString());
        if (attributes == WinBase.INVALID_FILE_ATTRIBUTES || (attributes & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
            throw unsafe();
        }
    }

    private void requireSingleLink(Path path) throws IOException {
        var handle = kernel.CreateFile(path.toString(), WinNT.FILE_READ_ATTRIBUTES,
                WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE | WinNT.FILE_SHARE_DELETE, null,
                WinNT.OPEN_EXISTING, WinNT.FILE_FLAG_OPEN_REPARSE_POINT, null);
        if (WinBase.INVALID_HANDLE_VALUE.equals(handle)) throw unsafe();
        try {
            var info = new WinBase.FILE_STANDARD_INFO();
            if (!kernel.GetFileInformationByHandleEx(handle, WinBase.FileStandardInfo, info.getPointer(),
                    new DWORD(info.size()))) throw unsafe();
            info.read();
            if (info.NumberOfLinks != 1) throw unsafe();
        } finally {
            kernel.CloseHandle(handle);
        }
    }

    void replace(Path source, Path target) throws IOException {
        // Same directory, without the copy fallback. The caller already forced the file content.
        var flags = new DWORD(WinBase.MOVEFILE_REPLACE_EXISTING | WinBase.MOVEFILE_WRITE_THROUGH);
        if (!kernel.MoveFileEx(source.toString(), target.toString(), flags)) {
            throw new IOException("Could not persist desktop session state.");
        }
    }

    private static IOException unsafe() {
        return new IOException("Secure desktop session files require a private directory on local NTFS.");
    }
}
