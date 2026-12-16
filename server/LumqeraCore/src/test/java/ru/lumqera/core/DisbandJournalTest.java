package ru.lumqera.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class DisbandJournalTest {
    @TempDir Path folder;

    private static final Logger LOG = Logger.getLogger("LUMQERA disband journal tests");

    private Path data(String name, String content) throws IOException {
        Path file = folder.resolve(name);
        Files.writeString(file, content);
        return file;
    }

    @Test
    void successfulCommitKeepsAllChangesAndRemovesJournal() throws Exception {
        data("clans.yml", "before clans");
        data("economy.yml", "before economy");
        DisbandJournal.execute(folder, () -> {
            assertDoesNotThrow(() -> Files.writeString(folder.resolve("clans.yml"), "after clans"));
            assertDoesNotThrow(() -> Files.writeString(folder.resolve("economy.yml"), "after economy"));
        }, LOG);
        assertEquals("after clans", Files.readString(folder.resolve("clans.yml")));
        assertEquals("after economy", Files.readString(folder.resolve("economy.yml")));
        assertFalse(Files.exists(folder.resolve(DisbandJournal.DIRECTORY)));
    }

    @Test
    void rollbackRestoresExistingAndRemovesNewlyCreatedFiles() throws Exception {
        data("clans.yml", "original clan");
        data("wars.yml", "original war");
        IOException error = assertThrows(IOException.class, () ->
            DisbandJournal.execute(folder, () -> {
                try {
                    Files.writeString(folder.resolve("clans.yml"), "changed");
                    Files.writeString(folder.resolve("economy.yml"), "created during failure");
                    Files.writeString(folder.resolve("wars.yml"), "changed war");
                } catch (IOException exception) { throw new IllegalStateException(exception); }
                throw new IllegalStateException("failure in outpost storage");
            }, LOG));
        assertTrue(error.getMessage().contains("not committed"));
        assertEquals("original clan", Files.readString(folder.resolve("clans.yml")));
        assertEquals("original war", Files.readString(folder.resolve("wars.yml")));
        assertFalse(Files.exists(folder.resolve("economy.yml")));
        assertFalse(Files.exists(folder.resolve(DisbandJournal.DIRECTORY)));
    }

    @Test
    void nextStartupRollsBackInterruptedTransaction() throws Exception {
        data("clans.yml", "precrash clans");
        data("outposts.yml", "precrash points");
        DisbandJournal.prepare(folder);
        Files.writeString(folder.resolve("clans.yml"), "incomplete");
        Files.writeString(folder.resolve("outposts.yml"), "incomplete");
        Files.writeString(folder.resolve("land.yml"), "new file");
        DisbandJournal.recover(folder);
        assertEquals("precrash clans", Files.readString(folder.resolve("clans.yml")));
        assertEquals("precrash points", Files.readString(folder.resolve("outposts.yml")));
        assertFalse(Files.exists(folder.resolve("land.yml")));
        assertFalse(Files.exists(folder.resolve(DisbandJournal.DIRECTORY)));
    }

    @Test
    void committedJournalIsCleanedOnRestartWithoutRollingBack() throws Exception {
        data("clans.yml", "old");
        DisbandJournal.prepare(folder);
        Files.writeString(folder.resolve("clans.yml"), "new");
        DisbandJournal.markCommitted(folder);
        DisbandJournal.recover(folder);
        assertEquals("new", Files.readString(folder.resolve("clans.yml")));
        assertFalse(Files.exists(folder.resolve(DisbandJournal.DIRECTORY)));
    }

    @Test
    void corruptedBackupAbortsRecoveryRatherThanOverwritingGameData() throws Exception {
        data("clans.yml", "old");
        DisbandJournal.prepare(folder);
        Files.writeString(folder.resolve("clans.yml"), "changed");
        Files.delete(folder.resolve(DisbandJournal.DIRECTORY).resolve("clans.yml"));
        assertThrows(IOException.class, () -> DisbandJournal.recover(folder));
        assertEquals("changed", Files.readString(folder.resolve("clans.yml")));
        assertTrue(Files.exists(folder.resolve(DisbandJournal.DIRECTORY)));
    }

    @Test
    void cannotStartSecondDisbandBeforeFirstIsRecovered() throws Exception {
        data("clans.yml", "original");
        DisbandJournal.prepare(folder);
        assertThrows(IOException.class, () -> DisbandJournal.prepare(folder));
        assertEquals("original", Files.readString(folder.resolve("clans.yml")));
        DisbandJournal.recover(folder);
    }

    @Test
    void recoverIncompletePreparationWithoutTouchingLiveFiles() throws Exception {
        data("clans.yml", "original");
        Path journal = folder.resolve(DisbandJournal.DIRECTORY);
        Files.createDirectory(journal);
        Files.writeString(journal.resolve("clans.yml"), "unfinished backup");
        DisbandJournal.recover(folder);
        assertEquals("original", Files.readString(folder.resolve("clans.yml")));
        assertFalse(Files.exists(journal));
    }

    @Test
    void anyFailedStepRestoresEveryStoreToItsOriginalContent() throws Exception {
        for (int failStep = 0; failStep < DisbandJournal.FILES.size(); failStep++) {
            for (String name : DisbandJournal.FILES)
                Files.writeString(folder.resolve(name), "original-" + name);
            final int failure = failStep;
            assertThrows(IOException.class, () -> DisbandJournal.execute(folder, () -> {
                for (int i = 0; i < DisbandJournal.FILES.size(); i++) {
                    try {
                        Files.writeString(folder.resolve(DisbandJournal.FILES.get(i)), "changed-" + i);
                    } catch (IOException exception) {
                        throw new IllegalStateException(exception);
                    }
                    if (i == failure) throw new IllegalStateException("Failed at step " + failure);
                }
            }, LOG));
            for (String name : DisbandJournal.FILES)
                assertEquals("original-" + name, Files.readString(folder.resolve(name)),
                        "Rollback failed for " + name + " at step " + failStep);
            assertFalse(Files.exists(folder.resolve(DisbandJournal.DIRECTORY)));
        }
    }

    @Test
    void damagedBackupContentIsRejectedBeforeRestoringAnything() throws Exception {
        data("clans.yml", "original");
        data("wars.yml", "original wars");
        DisbandJournal.prepare(folder);
        Files.writeString(folder.resolve("clans.yml"), "changed");
        Files.writeString(folder.resolve("wars.yml"), "changed wars");
        Files.writeString(folder.resolve(DisbandJournal.DIRECTORY).resolve("wars.yml"), "tampered backup");
        IOException error = assertThrows(IOException.class, () -> DisbandJournal.recover(folder));
        assertTrue(error.getMessage().contains("corrupted backup"));
        assertEquals("changed", Files.readString(folder.resolve("clans.yml")));
        assertEquals("changed wars", Files.readString(folder.resolve("wars.yml")));
        assertTrue(Files.exists(folder.resolve(DisbandJournal.DIRECTORY)));
    }

    @Test
    void truncatedCommitMarkerCannotBeMistakenForSuccess() throws Exception {
        data("clans.yml", "old");
        DisbandJournal.prepare(folder);
        Files.writeString(folder.resolve("clans.yml"), "new");
        Files.writeString(folder.resolve(DisbandJournal.DIRECTORY).resolve("committed"), "comm");
        assertThrows(IOException.class, () -> DisbandJournal.recover(folder));
        assertEquals("new", Files.readString(folder.resolve("clans.yml")));
        assertTrue(Files.exists(folder.resolve(DisbandJournal.DIRECTORY)));
    }

    @Test
    void missingOrNonregularOriginalStoreIsRejectedBeforeMutation() throws Exception {
        Path blocked = folder.resolve("land.yml");
        Files.createDirectory(blocked);
        Files.writeString(blocked.resolve("keep.txt"), "safe");
        assertThrows(IOException.class, () -> DisbandJournal.prepare(folder));
        assertEquals("safe", Files.readString(blocked.resolve("keep.txt")));
        assertFalse(Files.exists(folder.resolve(DisbandJournal.DIRECTORY)));
    }
}
