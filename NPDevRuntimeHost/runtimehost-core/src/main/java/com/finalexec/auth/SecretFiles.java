package com.finalexec.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Writes a file that holds a secret (a signing key, the first administrator's password): readable by its owner only
 * where the file system supports it. The content goes to a temporary file that already has those rights and is then
 * moved over the target, so there is never a half-written file, nor a moment when others could read it.
 */
public final class SecretFiles {

    private static final Logger LOG = Logger.getLogger(SecretFiles.class.getName());

    private SecretFiles() {
    }

    /** Creates or replaces {@code file}; its folder is created when missing. */
    public static void write(Path file, String content) throws IOException {
        Path target = file.toAbsolutePath();
        Path directory = target.getParent();
        Files.createDirectories(directory);
        Path temporary = ownerOnlyTemporaryFile(directory, target.getFileName() + ".");
        boolean moved = false;
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException notAtomicHere) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                Files.deleteIfExists(temporary);
            }
        }
    }

    private static Path ownerOnlyTemporaryFile(Path directory, String prefix) throws IOException {
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return Files.createTempFile(directory, prefix, ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        }
        Path temporary = Files.createTempFile(directory, prefix, ".tmp");
        restrictAccessList(temporary);
        return temporary;
    }

    /**
     * Windows (NTFS): the access list becomes the file's owner plus the account running the app. The two differ for an
     * elevated process, whose files belong to the Administrators group and would then be unreadable to the person.
     */
    private static void restrictAccessList(Path file) {
        AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class);
        if (view == null) {
            return; // the file system keeps no access lists
        }
        try {
            Set<UserPrincipal> readers = new LinkedHashSet<>();
            readers.add(view.getOwner());
            try {
                readers.add(file.getFileSystem().getUserPrincipalLookupService()
                        .lookupPrincipalByName(System.getProperty("user.name")));
            } catch (IOException accountNameNotResolvable) {
                LOG.log(Level.FINE, "Only the file's owner can be granted", accountNameNotResolvable);
            }
            List<AclEntry> entries = readers.stream()
                    .map(principal -> AclEntry.newBuilder()
                            .setType(AclEntryType.ALLOW)
                            .setPrincipal(principal)
                            .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                            .build())
                    .toList();
            view.setAcl(entries);
        } catch (IOException | RuntimeException failure) {
            LOG.log(Level.WARNING, "Could not restrict who may read " + file.getFileName()
                    + "; it has the rights of its folder", failure);
        }
    }
}
