/*
 * File: src/main/groovy/canoe/secrets/AtomicFiles.groovy
 * Purpose: Provides crash-safe atomic file writes with Windows transient-lock retries and
 *          OS-level owner-only access control (POSIX 0700/0600 and Windows single-owner DACL).
 */
package canoe.secrets

import canoe.config.PlatformPaths
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.util.UUID

class AtomicFiles {

    /**
     * Restricts a directory or file path to the current operating-system user account only.
     * Inputs: path (java.nio.file.Path to lock down), isDirectory (boolean true for directory, false for file).
     * Output: void (applies POSIX 0700/0600 or Windows owner-only ALLOW ACL when supported by the filesystem).
     */
    static void restrictToOwner(Path path, boolean isDirectory = false) {
        if (path == null || !Files.exists(path)) {
            return
        }
        try {
            // Files.getFileAttributeView inspects the filesystem provider for POSIX permission support
            PosixFileAttributeView posixView = Files.getFileAttributeView(path, PosixFileAttributeView)
            if (posixView != null) {
                String mode = isDirectory ? 'rwx------' : 'rw-------'
                // PosixFilePermissions.fromString parses 9-char rwx symbolic permissions into a Set<PosixFilePermission>
                posixView.setPermissions(PosixFilePermissions.fromString(mode))
                return
            }

            // PlatformPaths.isWindows() returns true on Windows hosts where AclFileAttributeView governs NTFS permissions
            if (PlatformPaths.isWindows()) {
                AclFileAttributeView aclView = Files.getFileAttributeView(path, AclFileAttributeView)
                if (aclView != null) {
                    UserPrincipal owner = aclView.owner
                    AclEntry ownerAllow = AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(owner)
                        .setPermissions(EnumSet.allOf(AclEntryPermission))
                        .build()
                    aclView.acl = [ownerAllow]
                }
            }
        } catch (Exception ignored) {
            // Best-effort ACL tightening on filesystems such as FAT/exFAT that lack POSIX/NTFS ACL views
        }
    }

    /**
     * Atomically writes UTF-8 text to a target file via a sibling temporary file and atomic rename,
     * retrying transient Windows file-scanner locks up to 5 times before surfacing an error.
     * Inputs: target (File destination), utf8Content (String payload), ownerOnly (boolean apply strict owner ACL).
     * Output: void.
     */
    static void writeAtomic(File target, String utf8Content, boolean ownerOnly = false) {
        File parent = target.canonicalFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
            if (ownerOnly) {
                restrictToOwner(parent.toPath(), true)
            }
        }

        // Sibling temp file ensures source and destination reside on the same filesystem volume for atomic rename
        File tempFile = new File(parent, ".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            // Files.writeString writes full UTF-8 content and closes the file descriptor cleanly
            Files.writeString(tempFile.toPath(), utf8Content ?: '', StandardCharsets.UTF_8)
            if (ownerOnly) {
                restrictToOwner(tempFile.toPath(), false)
            }

            int attempt = 0
            while (true) {
                try {
                    moveIntoPlace(tempFile.toPath(), target.canonicalFile.toPath())
                    break
                } catch (AccessDeniedException | FileSystemException transientLock) {
                    // Windows antivirus / indexer can hold a newly written temp file briefly (Strata chat-store.mjs pattern)
                    if (attempt >= 5) {
                        throw transientLock
                    }
                    attempt++
                    Thread.sleep(40L * attempt)
                }
            }

            if (ownerOnly) {
                restrictToOwner(target.canonicalFile.toPath(), false)
            }
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    /**
     * Moves a temporary Path onto a target Path preferring ATOMIC_MOVE and falling back to REPLACE_EXISTING.
     * Inputs: source (Path temporary file), destination (Path final target).
     * Output: void.
     */
    private static void moveIntoPlace(Path source, Path destination) {
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /**
     * Reads UTF-8 text from a file, returning a caller-supplied fallback string if the file is absent or unreadable.
     * Inputs: target (File to read), fallback (String returned when absent or on I/O failure).
     * Output: String file content or fallback.
     */
    static String readText(File target, String fallback = '') {
        if (target == null || !target.isFile()) {
            return fallback
        }
        try {
            return Files.readString(target.toPath(), StandardCharsets.UTF_8)
        } catch (Exception ignored) {
            return fallback
        }
    }
}
