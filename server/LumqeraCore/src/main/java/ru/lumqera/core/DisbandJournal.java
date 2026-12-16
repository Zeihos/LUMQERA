package ru.lumqera.core;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.logging.Logger;

/**
 * A write-ahead undo journal for /clan disband, which touches several YAML stores.
 * Bukkit executes the mutation on the main thread; no other code may write these
 * files concurrently. Recovery runs before any module loads or saves its data.
 *
 * Not a database transaction: backups and commit markers give crash recovery on
 * normal file systems, but cannot promise durability through hardware failure.
 */
final class DisbandJournal {
    static final String DIRECTORY = ".disband-transaction";
    static final List<String> FILES = List.of("economy.yml", "economy-audit.log",
            "clans.yml", "wars.yml", "outposts.yml", "land.yml", "travel.yml");
    private static final String MANIFEST = "manifest";
    private static final String READY = "ready";
    private static final String COMMITTED = "committed";
    private static final String READY_TEMP = "ready.tmp";
    private static final String COMMITTED_TEMP = "committed.tmp";

    private DisbandJournal() {}

    private static Path journal(Path folder) { return folder.resolve(DIRECTORY); }

    /** Back up every current store before the first mutation. */
    static void prepare(Path folder) throws IOException {
        Files.createDirectories(folder);
        Path dir = journal(folder);
        // CREATE_DIRECTORY fails if an earlier operation left a journal. Do not overwrite it.
        Files.createDirectory(dir);
        List<String> flags = new ArrayList<>();
        try {
            for (String name : FILES) {
                Path original = folder.resolve(name);
                if (Files.exists(original, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(original, LinkOption.NOFOLLOW_LINKS))
                        throw new IOException("Not a regular data file: " + name);
                    Files.copy(original, dir.resolve(name), StandardCopyOption.COPY_ATTRIBUTES);
                    flags.add("1:" + sha256(dir.resolve(name)));
                } else {
                    flags.add("0");
                }
            }
            Files.write(dir.resolve(MANIFEST), flags, StandardCharsets.US_ASCII,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            // Sync the manifest and copies before allowing the original stores to change.
            syncFile(dir.resolve(MANIFEST));
            for (String name : FILES) {
                Path copy = dir.resolve(name);
                if (Files.isRegularFile(copy, LinkOption.NOFOLLOW_LINKS)) syncFile(copy);
            }
            // Only after READY may any caller modify the original stores.
            installMarker(dir, READY, READY_TEMP);
        } catch (IOException | RuntimeException exception) {
            // No original data was changed by prepare; leave a partial journal
            // for startup cleanup if cleanup itself cannot finish.
            try { clean(dir); } catch (IOException cleanupFailure) {
                exception.addSuppressed(cleanupFailure);
            }
            throw exception;
        }
    }

    /** A committed journal can be discarded on this or a later startup. */
    static void markCommitted(Path folder) throws IOException {
        Path dir = journal(folder);
        if (!Files.isRegularFile(dir.resolve(READY), LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Disband journal not ready");
        installMarker(dir, COMMITTED, COMMITTED_TEMP);
    }

    /**
     * On startup: roll back interrupted writes, or finish cleanup after commit.
     * An unsuccessful restore keeps the journal and prevents plugin startup.
     */
    static void recover(Path folder) throws IOException {
        Path dir = journal(folder);
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Disband journal is not a directory");
        if (Files.exists(dir.resolve(COMMITTED), LinkOption.NOFOLLOW_LINKS)) {
            if (!validMarker(dir.resolve(COMMITTED), COMMITTED))
                throw new IOException("Invalid committed disband marker; manual recovery required");
            clean(dir);
            return;
        }
        if (!Files.exists(dir.resolve(READY), LinkOption.NOFOLLOW_LINKS)) {
            // No mutation could have started before the ready marker.
            clean(dir);
            return;
        }
        if (!validMarker(dir.resolve(READY), READY))
            throw new IOException("Invalid disband journal ready marker");
        List<String> flags = Files.readAllLines(dir.resolve(MANIFEST), StandardCharsets.US_ASCII);
        if (flags.size() != FILES.size())
            throw new IOException("Disband journal has an invalid manifest");
        // Validate every backup before restoring any of them.
        for (int i = 0; i < FILES.size(); i++) {
            String entry = flags.get(i);
            if (!entry.equals("0") && !entry.matches("1:[0-9a-f]{64}"))
                throw new IOException("Invalid journal manifest entry: " + i);
            Path backup = dir.resolve(FILES.get(i));
            if (entry.startsWith("1:")) {
                if (!Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS) ||
                        !sha256(backup).equals(entry.substring(2)))
                    throw new IOException("Missing or corrupted backup: " + FILES.get(i));
            }
        }
        for (int i = 0; i < FILES.size(); i++) {
            Path target = folder.resolve(FILES.get(i));
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Cannot safely restore non-file target: " + target);
            if (flags.get(i).equals("0")) {
                Files.deleteIfExists(target);
            } else {
                Path temporary = Files.createTempFile(folder, ".disband-restore-", ".tmp");
                try {
                    Files.copy(dir.resolve(FILES.get(i)), temporary, StandardCopyOption.REPLACE_EXISTING);
                    try {
                        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException unsupported) {
                        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(temporary);
                }
            }
        }
        clean(dir);
    }

    /** The caller must disable the plugin on any IOException: its RAM may be dirty. */
    static void execute(Path folder, Runnable mutation, Logger logger) throws IOException {
        prepare(folder);
        try {
            mutation.run();
            markCommitted(folder);
        } catch (RuntimeException | IOException failed) {
            IOException error = new IOException("Disband was not committed; restoring stored files", failed);
            try {
                recover(folder);
            } catch (IOException restoreFailure) {
                error.addSuppressed(restoreFailure);
            }
            throw error;
        }
        // If cleanup fails, COMMITTED ensures that restart will NOT undo a successful change.
        try {
            clean(journal(folder));
        } catch (IOException cleanupFailure) {
            logger.warning("Committed disband; journal cleanup deferred: " + cleanupFailure.getMessage());
        }
    }

    /** Streaming SHA-256 also detects backup corruption before any live data is restored. */
    private static String sha256(Path file) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static boolean validMarker(Path file, String expected) throws IOException {
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) &&
                Files.readString(file, StandardCharsets.US_ASCII).equals(expected);
    }

    private static void syncFile(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    /** Install a marker atomically; a truncated marker must never count as a commit. */
    private static void installMarker(Path dir, String name, String temporaryName) throws IOException {
        Path temporary = dir.resolve(temporaryName);
        Path target = dir.resolve(name);
        Files.writeString(temporary, name, StandardCharsets.US_ASCII,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        syncFile(temporary);
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException notSupported) {
            Files.move(temporary, target);
        }
    }

    /** Marker ordering matters: never leave READY with incomplete backups. */
    private static void clean(Path dir) throws IOException {
        Files.deleteIfExists(dir.resolve(READY));
        Files.deleteIfExists(dir.resolve(READY_TEMP));
        Files.deleteIfExists(dir.resolve(MANIFEST));
        for (String name : FILES) Files.deleteIfExists(dir.resolve(name));
        Files.deleteIfExists(dir.resolve(COMMITTED_TEMP));
        Files.deleteIfExists(dir.resolve(COMMITTED));
        Files.delete(dir);
    }
}
